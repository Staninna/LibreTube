package com.github.libretube.helpers

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.github.libretube.constants.PreferenceKeys
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import java.io.IOException
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Sends the app's traffic through the proxies from the settings, for when YouTube blocks the
 * phone's own IP address, and switches between them when one gets blocked ([ProxyRotation]).
 *
 * It is installed as the default [ProxySelector], so every OkHttp client asks it which way to use
 * for each new connection. The way only changes when a block is found, or when a new video is
 * opened and the own IP is free again: video links only work from the IP that asked for them, so
 * the way must not change while a video plays.
 *
 * Every OkHttp client in the app shares [connectionPool] (see [useAppNetwork]), so that open
 * connections can be dropped when the way changes.
 */
object NetworkProxy {
    private const val TAG = "NetworkProxy"
    private const val STATE_PREFS = "proxy_rotation"
    private const val STATE_CURRENT = "current"
    private const val STATE_BLOCKED_PREFIX = "blocked_"
    private val PROXY_COOLDOWN = TimeUnit.HOURS.toMillis(6)
    private const val DEFAULT_DIRECT_RETRY_MINUTES = "60"
    const val DIRECT_RETRY_NEVER = "never"

    val connectionPool = ConnectionPool()

    private val lock = Any()
    private var state: SharedPreferences? = null
    private var currentKey = ProxyRotation.DIRECT
    private val blockedUntil = mutableMapOf<String, Long>()

    /** The proxy in use, or null for the own IP. Read for every new connection. */
    @Volatile
    private var currentProxy: ProxyEntry? = null

    // settings

    private val enabled get() = PreferenceHelper.getBoolean(PreferenceKeys.PROXY_ENABLED, false)

    fun proxies(): List<ProxyEntry> =
        if (!enabled) emptyList()
        else ProxyEntry.parseList(PreferenceHelper.getString(PreferenceKeys.PROXY_LIST, ""))

    private fun directRetryMillis(): Long? {
        val value = PreferenceHelper.getString(PreferenceKeys.PROXY_DIRECT_RETRY, DEFAULT_DIRECT_RETRY_MINUTES)
        if (value == DIRECT_RETRY_NEVER) return null
        return TimeUnit.MINUTES.toMillis(value.toLongOrNull() ?: DEFAULT_DIRECT_RETRY_MINUTES.toLong())
    }

    private fun rotation(proxies: List<ProxyEntry> = proxies()) =
        ProxyRotation(proxies, directRetryMillis(), PROXY_COOLDOWN)

    // the way in use

    private fun switchTo(key: String, proxies: List<ProxyEntry>) {
        val changed = key != currentKey
        currentKey = key
        currentProxy = proxies.firstOrNull { it.key == key }
        if (changed) {
            Log.i(TAG, "now using ${describe(key)}")
            // drop idle connections of the old way; ones in use finish on it
            connectionPool.evictAll()
        }
        saveState()
    }

    private fun describe(key: String) = if (key == ProxyRotation.DIRECT) "own IP" else "proxy $key"

    /**
     * Picks the way to use again: after a settings change, and before a new video, so that the
     * own IP is tried again once its block has run out.
     */
    fun refresh() = synchronized(lock) {
        val proxies = proxies()
        val now = System.currentTimeMillis()
        blockedUntil.entries.removeAll { it.value <= now }
        switchTo(rotation(proxies).choose(currentKey, blockedUntil, now), proxies)
    }

    /** The way in use right now, to pass to [reportBlocked] if the request turns out blocked. */
    fun currentRoute(): String = currentKey

    /**
     * YouTube refused a request made through [usedKey]. Sets that way aside for a while and takes
     * the next one. Returns true when a request is worth trying again: the way in use is now a
     * different one that isn't known to be blocked.
     */
    fun reportBlocked(usedKey: String): Boolean = synchronized(lock) {
        val proxies = proxies()
        if (proxies.isEmpty()) return false
        val now = System.currentTimeMillis()
        // another request already found this way blocked and moved on
        if (usedKey != currentKey) return (blockedUntil[currentKey] ?: 0L) <= now

        val rotation = rotation(proxies)
        blockedUntil[usedKey] = rotation.blockUntil(usedKey, now)
        Log.w(TAG, "${describe(usedKey)} is blocked")
        val next = rotation.choose(currentKey, blockedUntil, now)
        switchTo(next, proxies)
        return next != usedKey && (blockedUntil[next] ?: 0L) <= now
    }

    /** Forgets every block and starts over with the first choice. */
    fun resetBlocks() = synchronized(lock) {
        blockedUntil.clear()
        refresh()
    }

    /**
     * A new video starts playing: the moment to go back to the own IP if its block has run out.
     * Not while a download runs, since its links only work from the IP that fetched them.
     */
    fun onNewVideo() {
        if (!com.github.libretube.services.DownloadService.IS_DOWNLOAD_RUNNING) refresh()
    }

    /**
     * Runs a request that YouTube may refuse because of the IP, such as fetching a video's
     * streams. When it is refused, the next way is taken and the request is tried again.
     */
    fun <T> withRotation(block: () -> T): T {
        var attempts = 0
        while (true) {
            val used = currentRoute()
            try {
                return block()
            } catch (e: Exception) {
                if (!isIpBlock(e) || attempts++ >= proxies().size || !reportBlocked(used)) throw e
            }
        }
    }

    private fun isIpBlock(e: Throwable): Boolean = when (e) {
        is SignInConfirmNotBotException, is ReCaptchaException -> true
        // YouTube's "This content isn't available, try again later." is a rate limit
        is ContentNotAvailableException -> e.message?.contains("try again later", true) == true
        else -> e.cause?.let(::isIpBlock) == true
    }

    /** What the settings screen shows: the way in use and what is blocked until when. */
    data class Status(val current: String, val proxyCount: Int, val blocked: Map<String, Long>)

    fun status(): Status = synchronized(lock) {
        val now = System.currentTimeMillis()
        Status(currentKey, proxies().size, blockedUntil.filterValues { it > now })
    }

    // state, kept across restarts so a blocked IP isn't tried again at every start

    private fun saveState() {
        state?.edit {
            clear()
            putString(STATE_CURRENT, currentKey)
            blockedUntil.forEach { (key, until) -> putLong(STATE_BLOCKED_PREFIX + key, until) }
        }
    }

    private fun loadState(prefs: SharedPreferences) {
        currentKey = prefs.getString(STATE_CURRENT, null) ?: ProxyRotation.DIRECT
        prefs.all.forEach { (key, value) ->
            if (key.startsWith(STATE_BLOCKED_PREFIX) && value is Long) {
                blockedUntil[key.removePrefix(STATE_BLOCKED_PREFIX)] = value
            }
        }
    }

    /** Moves the single proxy of the first version of this setting into the list. */
    private fun migrateSingleProxy() {
        val settings = PreferenceHelper.settings
        val host = settings.getString("proxy_host", null)?.trim()
        if (host.isNullOrEmpty()) return
        if (PreferenceHelper.getString(PreferenceKeys.PROXY_LIST, "").isBlank()) {
            val scheme = if (settings.getString("proxy_type", null) == "socks") "socks5" else "http"
            val port = settings.getString("proxy_port", null)?.trim().orEmpty()
            val user = settings.getString("proxy_username", null)?.trim().orEmpty()
            val password = settings.getString("proxy_password", null).orEmpty()
            val login = if (user.isEmpty()) "" else "${encode(user)}:${encode(password)}@"
            val bracketed = if (':' in host) "[$host]" else host
            PreferenceHelper.putString(PreferenceKeys.PROXY_LIST, "$scheme://$login$bracketed:$port")
        }
        settings.edit {
            listOf("proxy_type", "proxy_host", "proxy_port", "proxy_username", "proxy_password")
                .forEach(::remove)
        }
    }

    private fun encode(text: String) = java.net.URLEncoder.encode(text, "UTF-8")

    // hooks into the network stack

    private val selector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            val proxy = currentProxy
            return if (proxy == null || isLocalHost(uri.host)) listOf(Proxy.NO_PROXY)
            else listOf(proxy.toProxy())
        }

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    private fun entryFor(host: String?, port: Int): ProxyEntry? =
        proxies().firstOrNull { it.host.equals(host, ignoreCase = true) && it.port == port }

    /** Gives SOCKS connections the login of the proxy they connect to. */
    private val javaAuthenticator = object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            val entry = entryFor(requestingHost, requestingPort)?.takeIf { it.hasCredentials }
                ?: return null
            return PasswordAuthentication(entry.username, entry.password.toCharArray())
        }
    }

    /**
     * Answers an HTTP proxy's request for a login (HTTP 407) with the login of that proxy.
     * OkHttp also calls it before opening a tunnel.
     */
    internal val okHttpAuthenticator = okhttp3.Authenticator { route, response ->
        val address = route?.proxy?.takeIf { it.type() == Proxy.Type.HTTP }?.address()
            as? InetSocketAddress ?: return@Authenticator null
        val entry = entryFor(address.hostString, address.port)?.takeIf { it.hasCredentials }
            ?: return@Authenticator null
        // the login was already sent and refused: don't loop
        if (response.request.header("Proxy-Authorization") != null) return@Authenticator null
        response.request.newBuilder()
            .header("Proxy-Authorization", Credentials.basic(entry.username, entry.password))
            .build()
    }

    private val playerClient by lazy { OkHttpClient.Builder().useAppNetwork().build() }

    /** Data source for the player, on the shared OkHttp connections. */
    @OptIn(UnstableApi::class)
    fun dataSourceFactory(context: Context) =
        DefaultDataSource.Factory(context, OkHttpDataSource.Factory(playerClient))

    /** Called once at app start, after [PreferenceHelper] is ready. */
    fun install(context: Context) {
        migrateSingleProxy()
        synchronized(lock) {
            val prefs = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            loadState(prefs)
            state = prefs
        }
        refresh()
        ProxySelector.setDefault(selector)
        Authenticator.setDefault(javaAuthenticator)
    }

    // the check in the settings

    /**
     * Tries to reach YouTube through [entry] (null: the own IP). Returns null when it works,
     * otherwise the error. Call off the main thread.
     */
    fun test(entry: ProxyEntry?): String? {
        val client = OkHttpClient.Builder()
            .proxy(entry?.toProxy() ?: Proxy.NO_PROXY)
            .proxyAuthenticator(okHttpAuthenticator)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(TEST_URL).build()
        return try {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) null else "HTTP ${response.code}"
            }
        } catch (e: IOException) {
            e.message ?: e.javaClass.simpleName
        } finally {
            client.connectionPool.evictAll()
        }
    }

    private const val TEST_URL = "https://www.youtube.com/generate_204"
}

/** Every OkHttp client in the app goes through this: the proxy login and the shared connections. */
fun OkHttpClient.Builder.useAppNetwork(): OkHttpClient.Builder =
    proxyAuthenticator(NetworkProxy.okHttpAuthenticator).connectionPool(NetworkProxy.connectionPool)

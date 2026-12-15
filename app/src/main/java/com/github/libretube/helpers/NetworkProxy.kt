package com.github.libretube.helpers

import com.github.libretube.constants.PreferenceKeys
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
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
 * Sends the app's traffic through the proxy set in the settings, for when YouTube blocks the
 * phone's own IP address.
 *
 * It is installed as the default [ProxySelector], which every OkHttp client and every
 * [java.net.HttpURLConnection] (the player's HTTP data source) consults for each new connection,
 * so the proxy covers search, feeds, playback and downloads alike. Video links are tied to the IP
 * that asked for them, so the video itself has to go through the proxy too.
 */
object NetworkProxy {
    const val TYPE_HTTP = "http"
    const val TYPE_SOCKS = "socks"

    data class Config(
        val type: Proxy.Type,
        val host: String,
        val port: Int,
        val username: String,
        val password: String
    ) {
        val hasCredentials get() = username.isNotEmpty()

        fun toProxy() = Proxy(type, InetSocketAddress.createUnresolved(host, port))
    }

    /**
     * The proxy to use, or null for a direct connection: when the proxy is off, or its host or
     * port is missing or invalid.
     */
    fun parse(
        enabled: Boolean,
        type: String,
        host: String,
        port: String,
        username: String,
        password: String
    ): Config? {
        if (!enabled) return null
        val cleanHost = host.trim().removeSurrounding("[", "]")
        if (cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() || it == '/' }) return null
        val portNumber = port.trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val proxyType = if (type == TYPE_SOCKS) Proxy.Type.SOCKS else Proxy.Type.HTTP
        return Config(proxyType, cleanHost, portNumber, username.trim(), password)
    }

    fun current(): Config? = parse(
        enabled = PreferenceHelper.getBoolean(PreferenceKeys.PROXY_ENABLED, false),
        type = PreferenceHelper.getString(PreferenceKeys.PROXY_TYPE, TYPE_HTTP),
        host = PreferenceHelper.getString(PreferenceKeys.PROXY_HOST, ""),
        port = PreferenceHelper.getString(PreferenceKeys.PROXY_PORT, ""),
        username = PreferenceHelper.getString(PreferenceKeys.PROXY_USERNAME, ""),
        password = PreferenceHelper.getString(PreferenceKeys.PROXY_PASSWORD, "")
    )

    /** Addresses on the phone itself never go through the proxy. */
    fun isLocal(host: String?): Boolean {
        val h = host?.lowercase()?.removeSurrounding("[", "]") ?: return true
        return h == "localhost" || h.startsWith("127.") || h == "::1" || h == "0:0:0:0:0:0:0:1"
    }

    fun select(config: Config?, uri: URI): List<Proxy> =
        if (config == null || isLocal(uri.host)) listOf(Proxy.NO_PROXY) else listOf(config.toProxy())

    private val selector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = select(current(), uri)

        override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
    }

    /**
     * Gives the proxy's username and password to SOCKS connections and to [java.net.HttpURLConnection],
     * and only when they ask on behalf of the configured proxy.
     */
    private val javaAuthenticator = object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            val config = current()?.takeIf { it.hasCredentials } ?: return null
            if (!requestingHost.equals(config.host, ignoreCase = true)) return null
            if (requestingPort != config.port) return null
            return PasswordAuthentication(config.username, config.password.toCharArray())
        }
    }

    /**
     * Answers an HTTP proxy's request for a login (HTTP 407). Add it to every OkHttp client with
     * [OkHttpClient.Builder.proxyAuthenticator]; OkHttp also calls it before opening a tunnel.
     */
    val okHttpAuthenticator = okhttp3.Authenticator { _, response ->
        val config = current()?.takeIf { it.type == Proxy.Type.HTTP && it.hasCredentials }
            ?: return@Authenticator null
        // the login was already sent and refused: don't loop
        if (response.request.header("Proxy-Authorization") != null) return@Authenticator null
        response.request.newBuilder()
            .header("Proxy-Authorization", Credentials.basic(config.username, config.password))
            .build()
    }

    /** Called once at app start. The setting is read again for every new connection. */
    fun install() {
        ProxySelector.setDefault(selector)
        Authenticator.setDefault(javaAuthenticator)
    }

    /**
     * Checks that YouTube can be reached through the current settings. Returns null when it
     * works, otherwise the error message. Call off the main thread.
     */
    fun test(): String? {
        val client = OkHttpClient.Builder()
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

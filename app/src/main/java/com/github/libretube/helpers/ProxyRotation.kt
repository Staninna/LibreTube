package com.github.libretube.helpers

import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URLDecoder

/** One proxy from the list in the settings. */
data class ProxyEntry(
    val type: Proxy.Type,
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = ""
) {
    /** Identifies the proxy in the rotation state. The login is left out on purpose. */
    val key get() = "$host:$port"

    val hasCredentials get() = username.isNotEmpty()

    fun toProxy() = Proxy(type, InetSocketAddress.createUnresolved(host, port))

    companion object {
        /**
         * Reads one line of the proxy list. Accepted:
         * - `http://user:pass@host:port` (also `socks5://`, `socks5h://`, `socks://`)
         * - `host:port:user:pass`, the list format Webshare and others offer for download
         * - `host:port`
         *
         * Returns null for a line that is none of these.
         */
        fun parse(line: String): ProxyEntry? {
            val text = line.trim()
            if (text.isEmpty()) return null

            val schemeEnd = text.indexOf("://")
            if (schemeEnd < 0) return parseColonList(text)

            val type = when (text.substring(0, schemeEnd).lowercase()) {
                "http" -> Proxy.Type.HTTP
                "socks", "socks5", "socks5h" -> Proxy.Type.SOCKS
                else -> return null
            }
            val uri = runCatching { URI("http" + text.substring(schemeEnd)) }.getOrNull()
                ?: return null
            val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotEmpty() }
                ?: return null
            val port = uri.port.takeIf { it in 1..65535 } ?: return null
            val userInfo = uri.rawUserInfo.orEmpty()
            val username = decode(userInfo.substringBefore(':'))
            val password = if (':' in userInfo) decode(userInfo.substringAfter(':')) else ""
            return ProxyEntry(type, host, port, username, password)
        }

        private fun parseColonList(text: String): ProxyEntry? {
            val parts = text.split(':')
            if (parts.size != 2 && parts.size < 4) return null
            val host = parts[0].trim()
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' }) return null
            val port = parts[1].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val username = parts.getOrNull(2).orEmpty()
            // a password may itself contain colons
            val password = if (parts.size >= 4) parts.drop(3).joinToString(":") else ""
            return ProxyEntry(Proxy.Type.HTTP, host, port, username, password)
        }

        private fun decode(text: String) = URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")

        /** Every valid line, skipping blank lines, comments (`#`) and repeats. */
        fun parseList(text: String): List<ProxyEntry> = text.lines()
            .filterNot { it.isBlank() || it.trim().startsWith("#") }
            .mapNotNull(::parse)
            .distinctBy { it.key }

        fun countInvalid(text: String): Int = text.lines()
            .filterNot { it.isBlank() || it.trim().startsWith("#") }
            .count { parse(it) == null }
    }
}

/**
 * Decides which way out the app uses: the phone's own IP ([DIRECT]) or one of the proxies.
 *
 * - The own IP comes first whenever it is allowed and not blocked.
 * - When the way in use gets blocked, it is set aside for a while and the next one is taken:
 *   the own IP, otherwise the next proxy in the list (round robin).
 * - The own IP is set aside for [directRetryMillis]; null means proxies only.
 *   A blocked proxy is set aside for [proxyCooldownMillis].
 * - When everything is blocked, the one that is free again soonest is used.
 *
 * Pure logic: the caller supplies the time and keeps the state.
 */
class ProxyRotation(
    private val proxies: List<ProxyEntry>,
    private val directRetryMillis: Long?,
    private val proxyCooldownMillis: Long
) {
    private val directAllowed get() = directRetryMillis != null || proxies.isEmpty()

    private fun isFree(key: String, blockedUntil: Map<String, Long>, now: Long) =
        (blockedUntil[key] ?: 0L) <= now

    /**
     * The way out to use from [now], given the one in use ([currentKey], [DIRECT] or a proxy key)
     * and the blocks so far.
     */
    fun choose(currentKey: String, blockedUntil: Map<String, Long>, now: Long): String {
        if (directAllowed && isFree(DIRECT, blockedUntil, now)) return DIRECT
        if (proxies.isEmpty()) return DIRECT

        val keys = proxies.map { it.key }
        val start = keys.indexOf(currentKey)
        // the proxy in use first, then the ones after it, wrapping around
        val order = if (start < 0) keys else keys.drop(start) + keys.take(start)
        order.firstOrNull { isFree(it, blockedUntil, now) }?.let { return it }

        // everything is blocked: take whatever is free again soonest
        val candidates = if (directAllowed) keys + DIRECT else keys
        return candidates.minBy { blockedUntil[it] ?: 0L }
    }

    /** The block to record when [key] was found blocked at [now]. */
    fun blockUntil(key: String, now: Long): Long = now + when (key) {
        DIRECT -> directRetryMillis ?: proxyCooldownMillis
        else -> proxyCooldownMillis
    }

    companion object {
        const val DIRECT = "direct"
    }
}

/** Addresses on the phone itself never go through a proxy. */
fun isLocalHost(host: String?): Boolean {
    val h = host?.lowercase()?.removeSurrounding("[", "]") ?: return true
    return h == "localhost" || h.startsWith("127.") || h == "::1" || h == "0:0:0:0:0:0:0:1"
}

/**
 * Whether YouTube refused a request because of the IP it came from:
 * - "Sign in to confirm you're not a bot" ([SignInConfirmNotBotException])
 * - a rate limit: HTTP 429 ([ReCaptchaException]) or "This content isn't available, try again later"
 * - `LOGIN_REQUIRED` with any other reason, such as "Please sign in". Age-restricted and private
 *   videos also answer `LOGIN_REQUIRED`, but NewPipe turns those into their own exceptions.
 */
fun isIpBlock(e: Throwable): Boolean = when {
    e is SignInConfirmNotBotException || e is ReCaptchaException -> true
    // only the plain class: its subclasses are age limits, private videos, paid videos and such
    e.javaClass == ContentNotAvailableException::class.java -> {
        val message = e.message.orEmpty()
        message.contains("LOGIN_REQUIRED") || message.contains("try again later", ignoreCase = true)
    }
    else -> e.cause?.let(::isIpBlock) == true
}

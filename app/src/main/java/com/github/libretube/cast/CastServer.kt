package com.github.libretube.cast

import android.util.Log
import com.github.libretube.cast.mux.MuxedStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * A small HTTP server on the phone that serves the video being cast to the TV, with range
 * requests for seeking. It answers only under a random path, so other devices on the network
 * can't guess the address.
 */
class CastServer {
    private val socket = ServerSocket(0, 16, null as InetAddress?)
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "cast-http").apply { isDaemon = true } }
    private val clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private val token = ByteArray(12).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Volatile
    private var media: MuxedStream? = null
    @Volatile
    private var mediaPath: String? = null

    val port: Int get() = socket.localPort

    init {
        pool.execute {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    clients.add(client)
                    try {
                        pool.execute { serve(client) }
                    } catch (e: RejectedExecutionException) {
                        // the cast ended while the TV connected
                        client.close()
                    }
                } catch (e: IOException) {
                    if (!socket.isClosed) Log.w(TAG, "accept failed", e)
                }
            }
        }
    }

    /** Serves [stream] from now on; returns its path on this server. */
    fun publish(stream: MuxedStream, videoId: String): String {
        val path = "/$token/${videoId.filter { it.isLetterOrDigit() || it == '-' || it == '_' }}.mp4"
        media = stream
        mediaPath = path
        return path
    }

    fun close() {
        runCatching { socket.close() }
        synchronized(clients) { clients.forEach { runCatching { it.close() } } }
        pool.shutdownNow()
    }

    private fun serve(client: Socket): Unit = client.use {
        try {
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val out = BufferedOutputStream(client.getOutputStream(), 64 * 1024)
            val requestLine = readLine(input) ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')

            val stream = media
            if (method == "OPTIONS") {
                respond(out, "204 No Content", emptyMap())
                return
            }
            if (stream == null || path != mediaPath || (method != "GET" && method != "HEAD")) {
                respond(out, "404 Not Found", mapOf("Content-Length" to "0"))
                return
            }

            val length = stream.length
            val range = parseRange(headers["range"], length)
            if (range == INVALID) {
                respond(out, "416 Range Not Satisfiable", mapOf("Content-Range" to "bytes */$length", "Content-Length" to "0"))
                return
            }
            val (from, to) = range ?: (0L to length - 1)
            val responseHeaders = mutableMapOf(
                "Content-Type" to "video/mp4",
                "Accept-Ranges" to "bytes",
                "Content-Length" to (to - from + 1).toString(),
                "transferMode.dlna.org" to "Streaming",
                "contentFeatures.dlna.org" to DLNA_FEATURES,
            )
            if (range != null) responseHeaders["Content-Range"] = "bytes $from-$to/$length"
            respond(out, if (range != null) "206 Partial Content" else "200 OK", responseHeaders)
            if (method == "GET") stream.write(from, to, out)
            out.flush()
        } catch (e: SocketException) {
            // the TV closed the connection, e.g. to seek
        } catch (e: IOException) {
            Log.w(TAG, "serving failed: ${e.message}")
        } finally {
            clients.remove(client)
        }
    }

    private fun respond(out: BufferedOutputStream, status: String, headers: Map<String, String>) {
        val text = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: *\r\n")
            append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
            append("Connection: close\r\n")
            headers.forEach { (key, value) -> append(key).append(": ").append(value).append("\r\n") }
            append("\r\n")
        }
        out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            if (line.length > 8192) throw IOException("header too long")
            line.append(c.toChar())
        }
    }

    companion object {
        private const val TAG = "CastServer"
        private val INVALID = -1L to -1L

        /** DLNA flags: byte seeking, streaming transfer, background transfer, DLNA 1.5. */
        const val DLNA_FEATURES =
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

        /** The byte range of a `Range` header, null without one, or [INVALID]. */
        internal fun parseRange(header: String?, length: Long): Pair<Long, Long>? {
            if (header == null || !header.startsWith("bytes=")) return null
            val spec = header.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return INVALID
            val start = spec.substring(0, dash).trim()
            val end = spec.substring(dash + 1).trim()
            val range = when {
                start.isEmpty() -> {
                    val suffix = end.toLongOrNull() ?: return INVALID
                    maxOf(0, length - suffix) to length - 1
                }
                else -> {
                    val from = start.toLongOrNull() ?: return INVALID
                    val to = if (end.isEmpty()) length - 1 else (end.toLongOrNull() ?: return INVALID)
                    from to minOf(to, length - 1)
                }
            }
            return if (range.first > range.second || range.first >= length) INVALID else range
        }
    }
}

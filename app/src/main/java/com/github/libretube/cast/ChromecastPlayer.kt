package com.github.libretube.cast

import android.util.Log
import cast_channel.CastMessageOuterClass.CastMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.math.roundToLong

/**
 * Plays media on a Chromecast or Google TV through the Cast protocol (CASTV2) with Google's
 * Default Media Receiver, without Google Play Services.
 */
class ChromecastPlayer(private val device: CastDevice.Chromecast) : RemotePlayer {
    private val socket: SSLSocket
    private val input: DataInputStream
    private val output: DataOutputStream
    private val requestId = AtomicInteger(1)
    private val replies = LinkedBlockingQueue<JsonObject>(64)
    private val senderId = "sender-${SecureRandom().nextInt(1_000_000)}"

    @Volatile private var closed = false
    @Volatile private var transportId: String? = null
    @Volatile private var appSessionId: String? = null
    @Volatile private var mediaSessionId: Int? = null
    @Volatile private var lastStatus = RemoteStatus(RemoteState.LOADING, 0)
    @Volatile private var lastStatusAt = System.nanoTime()
    @Volatile private var lastMessageAt = System.nanoTime()
    @Volatile private var volume: Float? = null

    override val localAddress: String

    init {
        // straight to the TV, never through the user's proxy
        val plain = Socket(Proxy.NO_PROXY)
        plain.connect(InetSocketAddress(device.host, device.port), CONNECT_TIMEOUT_MS)
        localAddress = plain.localAddress.hostAddress!!
        val context = SSLContext.getInstance("TLS").apply {
            // Cast devices use self-signed certificates
            init(null, arrayOf(TrustAll), SecureRandom())
        }
        socket = context.socketFactory.createSocket(plain, device.host, device.port, true) as SSLSocket
        socket.soTimeout = 10_000
        try {
            socket.startHandshake()
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        socket.soTimeout = 0
        input = DataInputStream(socket.inputStream)
        output = DataOutputStream(socket.outputStream)

        Thread(::readLoop, "cast-chromecast").apply { isDaemon = true }.start()
        Thread(::heartbeatLoop, "cast-heartbeat").apply { isDaemon = true }.start()

        try {
            send(RECEIVER, NS_CONNECTION, buildJsonObject { put("type", "CONNECT") })
            launchReceiver()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun launchReceiver() {
        val reply = request(RECEIVER, NS_RECEIVER, buildJsonObject {
            put("type", "LAUNCH")
            put("appId", DEFAULT_MEDIA_RECEIVER)
        }, timeoutMs = 20_000) { reply ->
            reply.str("type") == "RECEIVER_STATUS" && app(reply)?.str("transportId") != null ||
                reply.str("type") == "LAUNCH_ERROR"
        }
        if (reply.str("type") == "LAUNCH_ERROR") throw IOException("launch failed: ${reply.str("reason")}")
        val app = app(reply)!!
        transportId = app.str("transportId")
        appSessionId = app.str("sessionId")
        send(transportId!!, NS_CONNECTION, buildJsonObject { put("type", "CONNECT") })
    }

    private fun app(status: JsonObject): JsonObject? =
        (status["status"] as? JsonObject)?.get("applications")?.let { it as? JsonArray }
            ?.map { it.jsonObject }?.firstOrNull { it.str("appId") == DEFAULT_MEDIA_RECEIVER }

    override fun load(media: RemoteMedia, startMs: Long) {
        val transport = transportId ?: throw IOException("not connected")
        val reply = request(transport, NS_MEDIA, buildJsonObject {
            put("type", "LOAD")
            put("sessionId", appSessionId)
            put("autoplay", true)
            put("currentTime", startMs / 1000.0)
            put("media", buildJsonObject {
                put("contentId", media.url)
                put("contentUrl", media.url)
                put("contentType", "video/mp4")
                put("streamType", "BUFFERED")
                put("duration", media.durationMs / 1000.0)
                put("metadata", buildJsonObject {
                    put("metadataType", 0)
                    put("title", media.title)
                    put("subtitle", media.uploader)
                    media.thumbnailUrl?.let { url ->
                        put("images", buildJsonArray { add(buildJsonObject { put("url", url) }) })
                    }
                })
            })
        }, timeoutMs = 30_000, strict = true) { it.str("type") in setOf("MEDIA_STATUS", "LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST") }
        if (reply.str("type") != "MEDIA_STATUS") throw IOException("the TV refused the video (${reply.str("type")})")
    }

    override fun play() = mediaCommand("PLAY")

    override fun pause() = mediaCommand("PAUSE")

    override fun seek(positionMs: Long) = mediaCommand("SEEK") { put("currentTime", positionMs / 1000.0) }

    override fun setVolume(volume: Float) {
        this.volume = volume
        send(RECEIVER, NS_RECEIVER, buildJsonObject {
            put("type", "SET_VOLUME")
            put("requestId", requestId.getAndIncrement())
            put("volume", buildJsonObject { put("level", volume.coerceIn(0f, 1f).toDouble()) })
        })
    }

    private fun mediaCommand(type: String, extra: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}) {
        val transport = transportId ?: return
        val session = mediaSessionId ?: return
        send(transport, NS_MEDIA, buildJsonObject {
            put("type", type)
            put("requestId", requestId.getAndIncrement())
            put("mediaSessionId", session)
            extra()
        })
    }

    override fun status(): RemoteStatus {
        if (closed) throw IOException("disconnected")
        if (System.nanoTime() - lastMessageAt > TimeUnit.SECONDS.toNanos(20)) {
            close()
            throw IOException("the TV stopped answering")
        }
        transportId?.let { transport ->
            send(transport, NS_MEDIA, buildJsonObject {
                put("type", "GET_STATUS")
                put("requestId", requestId.getAndIncrement())
            })
        }
        // between status messages, the position moves on while playing
        val status = lastStatus
        if (status.state != RemoteState.PLAYING) return status.copy(volume = volume)
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastStatusAt)
        val position = status.positionMs + elapsed
        return status.copy(positionMs = status.durationMs?.let { minOf(position, it) } ?: position, volume = volume)
    }

    override fun stop() {
        runCatching {
            appSessionId?.let { session ->
                send(RECEIVER, NS_RECEIVER, buildJsonObject {
                    put("type", "STOP")
                    put("requestId", requestId.getAndIncrement())
                    put("sessionId", session)
                })
            }
            transportId?.let { send(it, NS_CONNECTION, buildJsonObject { put("type", "CLOSE") }) }
            send(RECEIVER, NS_CONNECTION, buildJsonObject { put("type", "CLOSE") })
        }
        close()
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }

    private fun request(
        destination: String,
        namespace: String,
        payload: JsonObject,
        timeoutMs: Long,
        /** Accept only a reply that names this request, not a status the TV sends to everyone. */
        strict: Boolean = false,
        matches: (JsonObject) -> Boolean,
    ): JsonObject {
        val id = requestId.getAndIncrement()
        replies.clear()
        send(destination, namespace, JsonObject(payload + ("requestId" to JsonPrimitive(id))))
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val left = deadline - System.nanoTime()
            if (left <= 0 || closed) throw IOException("no answer from the TV")
            val reply = replies.poll(left, TimeUnit.NANOSECONDS) ?: continue
            val replyId = (reply["requestId"] as? JsonPrimitive)?.content?.toIntOrNull()
            if ((replyId == id || (!strict && (replyId == null || replyId == 0))) && matches(reply)) return reply
        }
    }

    @Synchronized
    private fun send(destination: String, namespace: String, payload: JsonObject) {
        if (closed) throw IOException("disconnected")
        val message = CastMessage.newBuilder()
            .setProtocolVersion(CastMessage.ProtocolVersion.CASTV2_1_0)
            .setSourceId(senderId)
            .setDestinationId(destination)
            .setNamespace(namespace)
            .setPayloadType(CastMessage.PayloadType.STRING)
            .setPayloadUtf8(payload.toString())
            .build()
            .toByteArray()
        output.writeInt(message.size)
        output.write(message)
        output.flush()
    }

    private fun readLoop() {
        try {
            while (!closed) {
                val size = input.readInt()
                if (size !in 0..MAX_MESSAGE) throw IOException("bad message size $size")
                val bytes = ByteArray(size)
                input.readFully(bytes)
                lastMessageAt = System.nanoTime()
                val message = CastMessage.parseFrom(bytes)
                if (!message.hasPayloadUtf8()) continue
                val payload = runCatching { Json.parseToJsonElement(message.payloadUtf8).jsonObject }
                    .getOrNull() ?: continue
                handle(message.namespace, message.sourceId, payload)
            }
        } catch (e: Exception) {
            if (!closed) Log.w(TAG, "connection lost: ${e.message}")
        } finally {
            closed = true
            runCatching { socket.close() }
        }
    }

    private fun handle(namespace: String, source: String, payload: JsonObject) {
        when (payload.str("type")) {
            "PING" -> send(source, NS_HEARTBEAT, buildJsonObject { put("type", "PONG") })
            "CLOSE" -> if (source == transportId) {
                lastStatus = lastStatus.copy(state = RemoteState.STOPPED)
            }
            "RECEIVER_STATUS" -> {
                val status = payload["status"] as? JsonObject
                (status?.get("volume") as? JsonObject)?.get("level")?.jsonPrimitive?.doubleOrNull
                    ?.let { volume = it.toFloat() }
                // our app was closed on the TV, e.g. by another phone or the remote
                if (transportId != null && status?.get("applications") != null && app(payload) == null) {
                    lastStatus = lastStatus.copy(state = RemoteState.STOPPED)
                }
            }
            "MEDIA_STATUS" -> mediaStatus(payload)
        }
        if (namespace != NS_HEARTBEAT) replies.offer(payload)
    }

    private fun mediaStatus(payload: JsonObject) {
        val status = (payload["status"] as? JsonArray)?.firstOrNull()?.jsonObject ?: return
        (status["mediaSessionId"] as? JsonPrimitive)?.int?.let { id ->
            // a late message about the previous video, which the new one interrupted
            if (id < (mediaSessionId ?: 0)) return
            mediaSessionId = id
        }
        val duration = (status["media"] as? JsonObject)?.get("duration")?.jsonPrimitive?.doubleOrNull
            ?.let { (it * 1000).roundToLong() }
        val position = status["currentTime"]?.jsonPrimitive?.double?.let { (it * 1000).roundToLong() }
            ?: lastStatus.positionMs
        val state = when (status.str("playerState")) {
            "PLAYING" -> RemoteState.PLAYING
            "PAUSED" -> RemoteState.PAUSED
            "BUFFERING" -> RemoteState.BUFFERING
            "IDLE" -> when (status.str("idleReason")) {
                "FINISHED" -> RemoteState.ENDED
                "ERROR" -> RemoteState.ERROR
                "CANCELLED", "INTERRUPTED" -> RemoteState.STOPPED
                else -> RemoteState.LOADING
            }
            else -> lastStatus.state
        }
        lastStatus = RemoteStatus(state, position, duration ?: lastStatus.durationMs)
        lastStatusAt = System.nanoTime()
    }

    private fun heartbeatLoop() {
        while (!closed) {
            Thread.sleep(5_000)
            runCatching { send(RECEIVER, NS_HEARTBEAT, buildJsonObject { put("type", "PING") }) }
        }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.content

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private const val TAG = "ChromecastPlayer"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val MAX_MESSAGE = 64 * 1024
        private const val RECEIVER = "receiver-0"
        const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
        private const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        private const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        private const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
        private const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
    }
}

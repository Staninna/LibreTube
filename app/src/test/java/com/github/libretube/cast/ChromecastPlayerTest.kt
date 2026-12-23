package com.github.libretube.cast

import cast_channel.CastMessageOuterClass.CastMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

/** Runs [ChromecastPlayer] against a small fake Chromecast on this machine. */
class ChromecastPlayerTest {
    private lateinit var tv: FakeChromecast
    private val media = RemoteMedia("http://10.0.0.2:5000/a/b.mp4", "Title", "Uploader", null, 60_000, 1234)

    @Before
    fun setUp() {
        tv = FakeChromecast()
    }

    @After
    fun tearDown() = tv.close()

    private fun connect() = ChromecastPlayer(CastDevice.Chromecast("cast:1", "TV", "127.0.0.1", tv.port, null))

    @Test
    fun loadsAndControlsAVideo() {
        val player = connect()
        assertEquals("127.0.0.1", player.localAddress)
        player.load(media, 5_000)
        assertEquals(RemoteState.PLAYING, player.status().state)
        assertTrue(player.status().positionMs in 5_000..8_000)
        assertEquals(60_000L, player.status().durationMs)

        val load = tv.received("LOAD").single()
        assertEquals(media.url, load["media"]!!.jsonObject["contentId"]!!.jsonPrimitive.content)
        assertEquals("video/mp4", load["media"]!!.jsonObject["contentType"]!!.jsonPrimitive.content)

        player.seek(30_000)
        waitUntil { player.status().positionMs in 30_000..33_000 }
        player.pause()
        waitUntil { player.status().state == RemoteState.PAUSED }
        player.setVolume(0.25f)
        waitUntil { tv.received("SET_VOLUME").isNotEmpty() }
        assertEquals(0.25f, player.status().volume!!, 0.001f)

        player.stop()
        waitUntil { tv.received("STOP").isNotEmpty() }
        assertThrows(IOException::class.java) { player.status() }
    }

    @Test
    fun theInterruptedVideoDoesNotStopTheNextOne() {
        val player = connect()
        player.load(media, 0)
        player.load(media.copy(url = "http://10.0.0.2:5000/a/c.mp4"), 0)
        // a late message about the first video
        tv.sendMediaStatus(0, "IDLE", 0.0, session = 1, idleReason = "INTERRUPTED")
        Thread.sleep(200)
        assertEquals(RemoteState.PLAYING, player.status().state)

        tv.sendMediaStatus(0, "IDLE", 0.0, session = 2, idleReason = "FINISHED")
        waitUntil { player.status().state == RemoteState.ENDED }
        player.stop()
    }

    @Test
    fun reportsARefusedVideo() {
        tv.refuse = true
        val player = connect()
        assertThrows(IOException::class.java) { player.load(media, 0) }
        player.stop()
    }

    @Test
    fun reportsALostConnection() {
        val player = connect()
        player.load(media, 0)
        tv.close()
        waitUntil { runCatching { player.status() }.isFailure }
    }

    private fun waitUntil(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > until) throw AssertionError("timed out")
            Thread.sleep(20)
        }
    }
}

private class FakeChromecast {
    private val certificate = HeldCertificate.Builder().commonName("chromecast").build()
    private val server = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        .sslContext().serverSocketFactory
        .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    private val messages = CopyOnWriteArrayList<JsonObject>()
    private var output: DataOutputStream? = null
    private var sender = ""
    private var session = 0
    private var client: java.net.Socket? = null
    @Volatile var refuse = false

    val port get() = server.localPort

    fun received(type: String) = messages.filter { it["type"]!!.jsonPrimitive.content == type }

    init {
        thread(isDaemon = true) {
            runCatching {
                val socket = server.accept().also { client = it }
                val input = DataInputStream(socket.getInputStream())
                output = DataOutputStream(socket.getOutputStream())
                while (true) {
                    val bytes = ByteArray(input.readInt()).also { input.readFully(it) }
                    val message = CastMessage.parseFrom(bytes)
                    sender = message.sourceId
                    val payload = Json.parseToJsonElement(message.payloadUtf8).jsonObject
                    messages.add(payload)
                    answer(message.destinationId, payload)
                }
            }
        }
    }

    private var state = "PLAYING"
    private var position = 0.0

    private fun answer(destination: String, payload: JsonObject) {
        val id = payload["requestId"]?.jsonPrimitive?.content?.toInt() ?: 0
        when (payload["type"]!!.jsonPrimitive.content) {
            "LAUNCH" -> {
                // the TV first says what runs now, without the new app
                send("receiver-0", RECEIVER, """{"type":"RECEIVER_STATUS","requestId":0,"status":{"volume":{"level":0.5}}}""")
                send("receiver-0", RECEIVER, """{"type":"RECEIVER_STATUS","requestId":$id,"status":{"applications":[{"appId":"CC1AD845","sessionId":"s1","transportId":"t1"}],"volume":{"level":0.5}}}""")
            }
            "LOAD" -> {
                check(destination == "t1")
                if (refuse) return send("t1", MEDIA, """{"type":"LOAD_FAILED","requestId":$id}""")
                if (session > 0) sendMediaStatus(0, "IDLE", 0.0, session, "INTERRUPTED")
                session++
                state = "PLAYING"
                position = payload["currentTime"]!!.jsonPrimitive.content.toDouble()
                sendMediaStatus(id, state, position, session)
            }
            "SEEK" -> {
                position = payload["currentTime"]!!.jsonPrimitive.content.toDouble()
                sendMediaStatus(id, state, position, session)
            }
            "PAUSE" -> {
                state = "PAUSED"
                sendMediaStatus(id, state, position, session)
            }
        }
    }

    fun sendMediaStatus(id: Int, state: String, position: Double, session: Int, idleReason: String? = null) {
        val reason = idleReason?.let { ""","idleReason":"$it"""" }.orEmpty()
        send("t1", MEDIA, """{"type":"MEDIA_STATUS","requestId":$id,"status":[{"mediaSessionId":$session,"playerState":"$state","currentTime":$position,"media":{"duration":60.0}$reason}]}""")
    }

    @Synchronized
    private fun send(source: String, namespace: String, json: String) {
        val bytes = CastMessage.newBuilder()
            .setProtocolVersion(CastMessage.ProtocolVersion.CASTV2_1_0)
            .setSourceId(source).setDestinationId(sender).setNamespace(namespace)
            .setPayloadType(CastMessage.PayloadType.STRING).setPayloadUtf8(json)
            .build().toByteArray()
        output!!.writeInt(bytes.size)
        output!!.write(bytes)
        output!!.flush()
    }

    fun close() {
        runCatching { client?.close() }
        runCatching { server.close() }
    }

    private companion object {
        const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
        const val MEDIA = "urn:x-cast:com.google.cast.media"
    }
}

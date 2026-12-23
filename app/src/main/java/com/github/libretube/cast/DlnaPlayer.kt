package com.github.libretube.cast

import org.w3c.dom.Element
import java.io.IOException
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

/** Plays media on a DLNA (UPnP AV) TV through its AVTransport and RenderingControl services. */
class DlnaPlayer(private val device: CastDevice.Dlna) : RemotePlayer {
    override val localAddress: String = URI(device.avTransportUrl).let { uri ->
        // the address of the phone on the route to the TV; connecting a UDP socket sends nothing
        DatagramSocket().use { socket ->
            socket.connect(InetSocketAddress(uri.host, if (uri.port > 0) uri.port else 80))
            socket.localAddress.hostAddress!!
        }
    }

    @Volatile private var durationMs: Long? = null
    @Volatile private var hasPlayed = false
    @Volatile private var lastPositionMs = 0L
    @Volatile private var pendingSeekMs: Long? = null
    @Volatile private var volume: Float? = null
    private var polls = 0

    override fun load(media: RemoteMedia, startMs: Long) {
        durationMs = media.durationMs
        hasPlayed = false
        lastPositionMs = 0
        // many TVs refuse a new video while one is loaded
        runCatching { transport("Stop") }
        transport(
            "SetAVTransportURI",
            "CurrentURI" to media.url,
            "CurrentURIMetaData" to didl(media),
        )
        transport("Play", "Speed" to "1")
        // most TVs only seek once they play
        pendingSeekMs = startMs.takeIf { it > 1000 }
    }

    override fun play() = transport("Play", "Speed" to "1").let { }

    override fun pause() = transport("Pause").let { }

    override fun seek(positionMs: Long) {
        transport("Seek", "Unit" to "REL_TIME", "Target" to formatTime(positionMs))
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        val url = device.renderingControlUrl ?: return
        val type = device.renderingControlType ?: return
        soap(url, type, "SetVolume", "Channel" to "Master", "DesiredVolume" to (volume * 100).toInt().coerceIn(0, 100).toString())
    }

    override fun status(): RemoteStatus {
        val transportInfo = transport("GetTransportInfo")
        val position = transport("GetPositionInfo")
        val positionMs = parseTime(position["RelTime"]) ?: 0
        val state = when (transportInfo["CurrentTransportState"]) {
            "PLAYING" -> RemoteState.PLAYING.also { hasPlayed = true }
            "PAUSED_PLAYBACK", "PAUSED_RECORDING" -> RemoteState.PAUSED
            "TRANSITIONING" -> RemoteState.BUFFERING
            "STOPPED", "NO_MEDIA_PRESENT" -> when {
                !hasPlayed -> RemoteState.LOADING
                // TVs stop at the end and often report the position as 0 then, so the last position
                // while it played tells the end apart from someone pressing stop on the remote
                durationMs?.let { maxOf(positionMs, lastPositionMs) > it - 5000 } == true -> RemoteState.ENDED
                else -> RemoteState.STOPPED
            }
            else -> RemoteState.LOADING
        }
        if (state == RemoteState.PLAYING) {
            lastPositionMs = positionMs
            pendingSeekMs?.let {
                pendingSeekMs = null
                runCatching { seek(it) }
            }
        }
        // the volume rarely changes: ask every few seconds
        if (polls++ % 5 == 0) {
            runCatching {
                val url = device.renderingControlUrl ?: return@runCatching
                soap(url, device.renderingControlType!!, "GetVolume", "Channel" to "Master")["CurrentVolume"]
                    ?.toFloatOrNull()?.let { volume = it / 100f }
            }
        }
        return RemoteStatus(state, positionMs, durationMs, volume)
    }

    override fun stop() {
        runCatching { transport("Stop") }
    }

    override fun close() = Unit

    private fun transport(action: String, vararg args: Pair<String, String>) =
        soap(device.avTransportUrl, device.avTransportType, action, "InstanceID" to "0", *args)

    companion object {
        private const val TIMEOUT_MS = 5_000

        /** Sends a SOAP action and returns the elements of the answer by name. */
        fun soap(url: String, serviceType: String, action: String, vararg args: Pair<String, String>): Map<String, String> {
            val body = buildString {
                append("""<?xml version="1.0" encoding="utf-8"?>""")
                append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
                append("<s:Body><u:").append(action).append(""" xmlns:u="""").append(serviceType).append("\">")
                args.forEach { (name, value) -> append('<').append(name).append('>').append(escape(value)).append("</").append(name).append('>') }
                append("</u:").append(action).append("></s:Body></s:Envelope>")
            }.toByteArray(Charsets.UTF_8)
            // straight to the TV, never through the user's proxy
            val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                connection.setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                val code = connection.responseCode
                if (code != 200) throw IOException("$action failed: HTTP $code")
                val document = connection.inputStream.use { parse(it.readBytes()) }
                val result = mutableMapOf<String, String>()
                val response = document.getElementsByTagNameNS("*", "${action}Response").item(0) as? Element
                    ?: return result
                val children = response.childNodes
                for (i in 0 until children.length) {
                    val child = children.item(i) as? Element ?: continue
                    result[child.localName ?: child.tagName] = child.textContent.orEmpty()
                }
                return result
            } finally {
                connection.disconnect()
            }
        }

        internal fun parse(xml: ByteArray) = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // no external entities from a device on the network
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }.newDocumentBuilder().parse(xml.inputStream())

        fun escape(text: String) = buildString {
            for (c in text) when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(c)
            }
        }

        fun didl(media: RemoteMedia) = buildString {
            append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""")
            append("""<item id="0" parentID="-1" restricted="1">""")
            append("<dc:title>").append(escape(media.title)).append("</dc:title>")
            append("<dc:creator>").append(escape(media.uploader)).append("</dc:creator>")
            append("<upnp:class>object.item.videoItem</upnp:class>")
            media.thumbnailUrl?.let { append("<upnp:albumArtURI>").append(escape(it)).append("</upnp:albumArtURI>") }
            append("""<res protocolInfo="http-get:*:video/mp4:${CastServer.DLNA_FEATURES}" size="${media.sizeBytes}" duration="${formatTime(media.durationMs)}.000">""")
            append(escape(media.url)).append("</res></item></DIDL-Lite>")
        }

        fun formatTime(ms: Long): String {
            val seconds = ms / 1000
            return "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        }

        /** Parses `H:MM:SS` or `H:MM:SS.fff`; null for "NOT_IMPLEMENTED" and the like. */
        fun parseTime(text: String?): Long? {
            val parts = text?.trim()?.split(':') ?: return null
            if (parts.size != 3) return null
            val hours = parts[0].toLongOrNull() ?: return null
            val minutes = parts[1].toLongOrNull() ?: return null
            val seconds = parts[2].toDoubleOrNull() ?: return null
            return (hours * 3600 + minutes * 60) * 1000 + (seconds * 1000).toLong()
        }
    }
}

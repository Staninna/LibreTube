package com.github.libretube.cast

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.github.libretube.api.obj.PipedStream
import com.github.libretube.api.obj.Streams
import com.github.libretube.cast.mux.SegmentSource
import com.github.libretube.cast.mux.TrackHeader
import com.github.libretube.helpers.useAppNetwork
import com.github.libretube.player.manifest.Representation
import com.github.libretube.player.manifest.SabrManifest
import com.github.libretube.player.parser.PlaybackRequest
import com.github.libretube.player.parser.SabrClient
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException

/** The streams a TV gets: H.264 video and AAC audio, which every Chromecast and DLNA TV plays. */
object CastFormats {
    const val MAX_HEIGHT = 1080

    fun video(streams: Streams, maxHeight: Int = MAX_HEIGHT): PipedStream? = streams.videoStreams
        .filter {
            it.videoOnly != false && it.mimeType == "video/mp4" &&
                it.codec.orEmpty().startsWith("avc1") && it.itag != null
        }
        .filter { (it.height ?: 0) <= maxHeight }
        .maxWithOrNull(compareBy<PipedStream>({ it.height ?: 0 }, { it.fps ?: 0 }, { it.bitrate ?: 0 }))

    fun audio(streams: Streams): PipedStream? = streams.audioStreams
        .filter { it.mimeType == "audio/mp4" && it.codec.orEmpty().startsWith("mp4a") && it.itag != null }
        .sortedWith(
            compareBy<PipedStream>(
                // the original language, not a dub or the description track
                { it.audioTrackType != null && !it.audioTrackType.equals("original", true) },
                { it.isDrc == true },
                { -(it.bitrate ?: 0) },
            )
        )
        .firstOrNull()

    fun isSabr(stream: PipedStream) = stream.url?.startsWith("http") != true
}

/** A stream fetched by segment over SABR, the way the player and downloads fetch it. */
@OptIn(UnstableApi::class)
class SabrSegmentSource(
    private val videoId: String,
    private val streams: Streams,
    stream: PipedStream,
) : SegmentSource {
    private val representation = Representation(stream)
    private var client = newClient()

    private fun newClient() = SabrClient(SabrManifest(videoId, streams)).apply { selectFormat(representation) }

    /** Fetches a segment; after an error the next try starts over with a new client. */
    private fun fetch(request: PlaybackRequest) = try {
        client.getNextSegment(request)
    } catch (e: Exception) {
        client = newClient()
        throw e
    }

    override fun header(): ByteArray {
        val init = fetch(
            PlaybackRequest.initRequest(representation.formatId(), 0, 1f)
        ) ?: throw IOException("no init segment")
        val data = join(init.data)
        val end = TrackHeader.headerEnd(data) ?: throw IOException("init segment without index")
        return data.copyOf(end)
    }

    override fun segment(index: Int, startMs: Long): ByteArray {
        val request = PlaybackRequest(
            format = representation.formatId(),
            playerPosition = startMs,
            playbackSpeed = 1f,
            // SABR counts the init segment as 0
            segment = index + 1L,
            segmentStartTimeMs = startMs,
            bufferedSegments = emptyList(),
        )
        val segment = fetch(request) ?: throw IOException("segment $index missing")
        return join(segment.data)
    }

    private fun join(parts: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(parts.sumOf { it.size })
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }
}

/** A stream with a plain URL, fetched by byte range. */
class HttpSegmentSource(private val url: String) : SegmentSource {
    private var header: TrackHeader? = null

    override fun header(): ByteArray {
        var length = 64 * 1024
        while (true) {
            val prefix = fetch(0, length - 1L)
            TrackHeader.headerEnd(prefix)?.let { end ->
                return prefix.copyOf(end).also { header = TrackHeader(it) }
            }
            if (prefix.size < length || length >= 8 * 1024 * 1024) throw IOException("no index")
            length *= 4
        }
    }

    override fun segment(index: Int, startMs: Long): ByteArray {
        val segments = (header ?: throw IOException("header not read")).index
        val offset = segments.offset(index)
        return fetch(offset, offset + segments.sizes[index] - 1)
    }

    private fun fetch(from: Long, to: Long): ByteArray {
        val request = Request.Builder().url(url).header("Range", "bytes=$from-$to").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body.bytes()
            // a server that ignores the range sends the whole file
            return if (response.code == 200 && body.size > to - from + 1) {
                body.copyOfRange(from.toInt(), minOf(body.size.toLong(), to + 1).toInt())
            } else {
                body
            }
        }
    }

    private companion object {
        val client by lazy { OkHttpClient.Builder().useAppNetwork().build() }
    }
}

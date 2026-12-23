package com.github.libretube.cast

import com.github.libretube.cast.mux.MuxedStream
import com.github.libretube.cast.mux.SegmentSource
import com.github.libretube.cast.mux.TrackHeader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.Collections
import kotlin.concurrent.thread

class CastServerTest {
    private val invalid = -1L to -1L

    @Test
    fun parsesRanges() {
        assertNull(CastServer.parseRange(null, 1000))
        assertEquals(0L to 999L, CastServer.parseRange("bytes=0-", 1000))
        assertEquals(100L to 199L, CastServer.parseRange("bytes=100-199", 1000))
        assertEquals(900L to 999L, CastServer.parseRange("bytes=-100", 1000))
        assertEquals(990L to 999L, CastServer.parseRange("bytes=990-5000", 1000))
        assertEquals(invalid, CastServer.parseRange("bytes=1000-", 1000))
        assertEquals(invalid, CastServer.parseRange("bytes=500-100", 1000))
        assertEquals(invalid, CastServer.parseRange("bytes=abc", 1000))
    }

    private class FileSource(private val file: ByteArray) : SegmentSource {
        private val header = TrackHeader(file.copyOf(TrackHeader.headerEnd(file)!!))
        override fun header() = file.copyOf(TrackHeader.headerEnd(file)!!)
        override fun segment(index: Int, startMs: Long): ByteArray {
            val offset = header.index.offset(index).toInt()
            return file.copyOfRange(offset, offset + header.index.sizes[index].toInt())
        }
    }

    private fun fixture(name: String) = javaClass.getResourceAsStream("/cast/$name")!!.readBytes()

    @Test
    fun servesTheVideoWithRanges() {
        val stream = MuxedStream.open(FileSource(fixture("video.mp4")), FileSource(fixture("audio.mp4")))
        val whole = ByteArrayOutputStream().also { stream.write(0, stream.length - 1, it) }.toByteArray()
        val server = CastServer()
        try {
            val path = server.publish(stream, "abc-123")
            val url = URL("http://127.0.0.1:${server.port}$path")

            val full = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            assertEquals(200, full.responseCode)
            assertEquals("video/mp4", full.contentType)
            assertEquals(whole.size.toLong(), full.contentLengthLong)
            assertArrayEquals(whole, full.inputStream.readBytes())

            val part = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            part.setRequestProperty("Range", "bytes=1000-49999")
            assertEquals(206, part.responseCode)
            assertEquals("bytes 1000-49999/${whole.size}", part.getHeaderField("Content-Range"))
            assertArrayEquals(whole.copyOfRange(1000, 50000), part.inputStream.readBytes())

            val head = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            head.requestMethod = "HEAD"
            assertEquals(200, head.responseCode)
            assertEquals("bytes", head.getHeaderField("Accept-Ranges"))

            val other = URL("http://127.0.0.1:${server.port}/other.mp4").openConnection(Proxy.NO_PROXY) as HttpURLConnection
            assertEquals(404, other.responseCode)
        } finally {
            server.close()
            stream.close()
        }
    }

    /** An exception that leaves a thread of the server would crash the app. */
    @Test
    fun stoppingWhileTheTvConnectsCrashesNothing() {
        val crashes = Collections.synchronizedList(mutableListOf<Throwable>())
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.add(e) }
        try {
            repeat(300) {
                val server = CastServer()
                val port = server.port
                val tv = thread { repeat(4) { runCatching { Socket("127.0.0.1", port).close() } } }
                server.close()
                tv.join()
            }
            Thread.sleep(200)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals(emptyList<Throwable>(), crashes)
    }
}

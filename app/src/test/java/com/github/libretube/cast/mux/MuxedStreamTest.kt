package com.github.libretube.cast.mux

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The fixtures are fragmented MP4 files laid out like YouTube's streams (ftyp, moov, sidx, then
 * moof/mdat pairs), made with:
 *
 *     ffmpeg -f lavfi -i testsrc=duration=12:size=160x120:rate=25 -c:v libx264 -g 50 -an -f mp4 \
 *       -movflags +frag_keyframe+empty_moov+default_base_moof+global_sidx -frag_duration 2000000 video.mp4
 *     ffmpeg -f lavfi -i sine=frequency=440:duration=12 -c:a aac -b:a 32k -f mp4 \
 *       -movflags +frag_keyframe+empty_moov+default_base_moof+global_sidx -frag_duration 3000000 audio.mp4
 */
class MuxedStreamTest {
    private fun fixture(name: String) = javaClass.getResourceAsStream("/cast/$name")!!.readBytes()

    /** Serves a stream from a whole file, the way SABR serves it by segment. */
    private class FileSource(private val file: ByteArray) : SegmentSource {
        val header = TrackHeader(file.copyOf(TrackHeader.headerEnd(file)!!))
        var fetches = 0

        override fun header() = file.copyOf(TrackHeader.headerEnd(file)!!)

        override fun segment(index: Int, startMs: Long): ByteArray {
            fetches++
            val offset = header.index.offset(index).toInt()
            return file.copyOfRange(offset, offset + header.index.sizes[index].toInt())
        }
    }

    private val video = FileSource(fixture("video.mp4"))
    private val audio = FileSource(fixture("audio.mp4"))

    private fun whole(stream: MuxedStream): ByteArray {
        val out = ByteArrayOutputStream()
        stream.write(0, stream.length - 1, out)
        return out.toByteArray()
    }

    @Test
    fun layoutHoldsEverySegmentOfBothStreams() {
        val stream = MuxedStream.open(video, audio)
        val data = whole(stream)
        assertEquals(stream.length, data.size.toLong())

        val top = Mp4.boxes(data).map { it.type }
        assertEquals(listOf("ftyp", "moov", "sidx"), top.take(3))
        val fragments = video.header.index.count + audio.header.index.count
        assertEquals(fragments, top.count { it == "moof" })
        assertEquals(fragments, top.count { it == "mdat" })
        assertEquals(12_000L, stream.durationMs / 100 * 100)
        stream.close()
    }

    @Test
    fun moovHoldsBothTracksWithTheirOwnIds() {
        val data = whole(MuxedStream.open(video, audio))
        val moov = Mp4.boxes(data).first { it.type == "moov" }
        val traks = Mp4.children(data, moov).filter { it.type == "trak" }
        assertEquals(2, traks.size)
        val ids = traks.map { trak ->
            val tkhd = Mp4.child(data, trak, "tkhd")!!
            Mp4.u32(data, tkhd.contentStart + 12)
        }
        assertEquals(listOf(1L, 2L), ids)
        val mvex = Mp4.child(data, moov, "mvex")!!
        assertEquals(listOf("mehd", "trex", "trex"), Mp4.children(data, mvex).map { it.type })
    }

    @Test
    fun fragmentsPointToTheirTrackAndTheIndexCoversTheFile() {
        val data = whole(MuxedStream.open(video, audio))
        val top = Mp4.boxes(data)
        val sidx = top.first { it.type == "sidx" }
        val index = SegmentIndex.parse(data, sidx)
        assertEquals(sidx.end.toLong(), index.firstSegmentOffset)
        assertEquals(data.size.toLong(), index.firstSegmentOffset + index.sizes.sum())

        // every indexed chunk starts with a video fragment
        for (i in 0 until index.count) {
            val moof = top.first { it.start.toLong() == index.offset(i) }
            assertEquals("moof", moof.type)
            assertEquals(1L, trackOf(data, moof))
        }
        val tracks = top.filter { it.type == "moof" }.map { trackOf(data, it) }
        assertEquals(video.header.index.count, tracks.count { it == 1L })
        assertEquals(audio.header.index.count, tracks.count { it == 2L })
    }

    private fun trackOf(data: ByteArray, moof: Box): Long {
        val traf = Mp4.child(data, moof, "traf")!!
        val tfhd = Mp4.child(data, traf, "tfhd")!!
        return Mp4.u32(data, tfhd.contentStart + 4)
    }

    @Test
    fun rangesMatchTheWholeFile() {
        val stream = MuxedStream.open(video, audio)
        val data = whole(stream)
        val ranges = listOf(0L to 10L, 5L to 3000L, 900L to 60_000L, data.size - 100L to data.size - 1L)
        for ((from, to) in ranges) {
            val out = ByteArrayOutputStream()
            stream.write(from, to, out)
            assertArrayEquals(data.copyOfRange(from.toInt(), to.toInt() + 1), out.toByteArray())
        }
        stream.close()
    }

    @Test
    fun seekingFetchesOnlyTheSegmentsNeeded() {
        val stream = MuxedStream.open(video, audio)
        val middle = stream.length / 2
        stream.write(middle, middle + 10, ByteArrayOutputStream())
        Thread.sleep(200)
        // the piece in the middle and a few ahead, not the whole file
        assertTrue(video.fetches + audio.fetches <= 4)
        stream.close()
    }

    /** Writes the muxed file to build/cast-mux for a manual check, e.g. `ffmpeg -i … -f null -`. */
    @Test
    fun closingWhileTheTvReadsEndsTheReadWithAnIOException() {
        val stream = MuxedStream.open(video, audio)
        val closesOnFirstWrite = object : OutputStream() {
            override fun write(b: Int) = stream.close()
            override fun write(b: ByteArray, off: Int, len: Int) = stream.close()
        }
        assertThrows(IOException::class.java) { stream.write(0, stream.length - 1, closesOnFirstWrite) }
    }

    @Test
    fun closingEndsAReadThatWaitsForASegment() {
        val fetching = CountDownLatch(1)
        val stuck = object : SegmentSource {
            override fun header() = video.header()
            override fun segment(index: Int, startMs: Long): ByteArray {
                fetching.countDown()
                Thread.sleep(60_000)
                throw IOException()
            }
        }
        val stream = MuxedStream.open(stuck, audio)
        val reader = thread(isDaemon = true) { runCatching { whole(stream) } }
        assertTrue(fetching.await(5, TimeUnit.SECONDS))
        stream.close()
        reader.join(5_000)
        assertFalse("the read still waits", reader.isAlive)
    }

    @Test
    fun writeForManualCheck() {
        val dir = File("build/cast-mux").apply { mkdirs() }
        File(dir, "muxed.mp4").writeBytes(whole(MuxedStream.open(video, audio)))
    }
}

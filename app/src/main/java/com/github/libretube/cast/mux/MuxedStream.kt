package com.github.libretube.cast.mux

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Gives the bytes of one fragmented MP4 stream, as laid out by its segment index. */
interface SegmentSource {
    /** The start of the stream up to the end of its `sidx`. */
    fun header(): ByteArray

    /** Segment [index] (counted from 0, as in the `sidx`), exactly as in the original stream. */
    fun segment(index: Int, startMs: Long): ByteArray
}

/**
 * Serves byte ranges of a [MuxedMp4] made from a video and an audio [SegmentSource]. Segments are
 * fetched when a range needs them, the next few ahead of time, and the recent ones are kept for
 * TVs that read a range twice.
 */
class MuxedStream private constructor(
    private val mux: MuxedMp4,
    private val sources: List<SegmentSource>,
    private val headers: List<TrackHeader>,
) {
    val length: Long get() = mux.length
    val durationMs: Long get() = mux.durationUs / 1000

    private val cache = object : LinkedHashMap<Int, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>): Boolean {
            if (values.sumOf { it.size.toLong() } <= MAX_CACHE_BYTES) return false
            return size > 2
        }
    }
    private val pending = mutableMapOf<Int, Future<ByteArray>>()

    // one fetch at a time per track: the sources are not thread safe
    private val fetchers = List(sources.size) { Executors.newSingleThreadExecutor { r -> Thread(r, "cast-fetch").apply { isDaemon = true } } }

    @Volatile
    private var closed = false

    /** Writes bytes [from] to [to] (both included) to [out]. */
    fun write(from: Long, to: Long, out: OutputStream) {
        var position = from
        if (position < mux.header.size) {
            val end = minOf(to + 1, mux.header.size.toLong()).toInt()
            out.write(mux.header, position.toInt(), end - position.toInt())
            position = end.toLong()
        }
        var index = mux.pieceAt(position)
        while (position <= to && index in mux.pieces.indices) {
            // this piece first, so a start or a seek doesn't wait for the ones after it
            prefetch(index, 1 + PREFETCH)
            val piece = mux.pieces[index]
            val data = piece(index)
            val start = (position - piece.offset).toInt()
            val end = minOf(to + 1 - piece.offset, piece.size).toInt()
            out.write(data, start, end - start)
            position = piece.offset + end
            index++
        }
    }

    /** Fetches piece [index] now, or waits for the fetch already running. */
    private fun piece(index: Int): ByteArray {
        if (closed) throw IOException("closed")
        val future = synchronized(this) {
            cache[index]?.let { return it }
            pending[index] ?: submit(index)
        }
        val data = try {
            future.get()
        } catch (e: Exception) {
            synchronized(this) { pending.remove(index) }
            throw IOException("segment fetch failed", e.cause ?: e)
        }
        return data
    }

    private fun prefetch(from: Int, count: Int) = synchronized(this) {
        for (index in from until minOf(from + count, mux.pieces.size)) {
            if (!cache.containsKey(index) && !pending.containsKey(index)) submit(index)
        }
    }

    // called while holding the lock
    private fun submit(index: Int): Future<ByteArray> {
        if (closed) throw IOException("closed")
        val piece = mux.pieces[index]
        val header = headers[piece.track]
        val future = fetchers[piece.track].submit<ByteArray> {
            if (closed) throw IOException("closed")
            val startMs = header.segmentStartUs(piece.segment) / 1000
            var data: ByteArray? = null
            var error: Exception? = null
            for (attempt in 1..ATTEMPTS) {
                try {
                    data = mux.patch(index, sources[piece.track].segment(piece.segment, startMs))
                    break
                } catch (e: Exception) {
                    error = e
                    if (closed) break
                    Thread.sleep(300L * attempt)
                }
            }
            val result = data ?: throw error ?: IOException("segment fetch failed")
            synchronized(this) {
                pending.remove(index)
                cache[index] = result
            }
            result
        }
        pending[index] = future
        return future
    }

    fun close() {
        synchronized(this) {
            closed = true
            fetchers.forEach { it.shutdownNow() }
            // a TV may still wait for a fetch that never ran
            pending.values.forEach { it.cancel(true) }
            cache.clear()
            pending.clear()
        }
    }

    companion object {
        private const val MAX_CACHE_BYTES = 48L * 1024 * 1024
        private const val PREFETCH = 3
        private const val ATTEMPTS = 3

        /** Reads both headers and lays out the file. Blocks: call it off the main thread. */
        fun open(video: SegmentSource, audio: SegmentSource): MuxedStream {
            val headers = listOf(TrackHeader(video.header()), TrackHeader(audio.header()))
            return MuxedStream(MuxedMp4(headers[0], headers[1]), listOf(video, audio), headers)
        }
    }
}

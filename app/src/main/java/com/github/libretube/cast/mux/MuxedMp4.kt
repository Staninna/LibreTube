package com.github.libretube.cast.mux

import java.io.IOException

/** Where segment [segment] of [track] lands in the muxed file. */
internal class Piece(
    val track: Int,
    val segment: Int,
    val offset: Long,
    val size: Long,
    val startUs: Long,
)

/**
 * The layout of one fragmented MP4 file that holds a video and an audio stream, both themselves
 * fragmented MP4 files with a segment index, as YouTube serves them.
 *
 * The file is `ftyp`, one `moov` with both tracks, a `sidx` over the whole file and then every
 * segment of both streams unchanged but for its track ID, ordered by time. Since a segment keeps
 * its size, the whole file is laid out before any media is fetched: it has a length, a TV can seek
 * in it with range requests, and every byte range maps to the segments it needs.
 */
internal class MuxedMp4(private val video: TrackHeader, private val audio: TrackHeader) {
    val header: ByteArray
    val pieces: List<Piece>
    val length: Long
    val durationUs: Long = maxOf(video.durationUs, audio.durationUs)

    private val tracks = listOf(video, audio)

    init {
        data class Item(val track: Int, val segment: Int, val startUs: Long, val size: Long)

        val items = tracks.flatMapIndexed { track, header ->
            (0 until header.index.count).map {
                Item(track, it, header.segmentStartUs(it), header.index.sizes[it])
            }
        }.sortedWith(compareBy<Item>({ it.startUs }, { it.track })).toMutableList()
        if (video.index.count == 0) throw IOException("video without segments")
        // the index starts at the first video segment
        val first = items.first { it.track == VIDEO && it.segment == 0 }
        items.remove(first)
        items.add(0, first)

        val ftyp = Mp4.box(
            "ftyp",
            "isom".toByteArray(Charsets.ISO_8859_1),
            byteArrayOf(0, 0, 2, 0),
            "isomiso6avc1mp41".toByteArray(Charsets.ISO_8859_1),
        )
        val moov = buildMoov()
        val sidxSize = 8 + 32 + 12 * video.index.count
        val headerSize = ftyp.size + moov.size + sidxSize

        var offset = headerSize.toLong()
        pieces = items.map { item ->
            Piece(item.track, item.segment, offset, item.size, item.startUs).also { offset += item.size }
        }
        length = offset

        header = ftyp + moov + buildSidx()
        check(header.size == headerSize)
    }

    /** The piece that holds byte [position] of the file, or -1 if it lies in the header. */
    fun pieceAt(position: Long): Int {
        if (position < header.size) return -1
        var low = 0
        var high = pieces.size - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (pieces[mid].offset <= position) low = mid else high = mid - 1
        }
        return low
    }

    /**
     * Turns [data], segment [Piece.segment] of [Piece.track] exactly as in its original stream,
     * into the bytes of [piece] in this file, in place.
     */
    fun patch(pieceIndex: Int, data: ByteArray): ByteArray {
        val piece = pieces[pieceIndex]
        if (data.size.toLong() != piece.size) {
            throw IOException("segment ${piece.segment} has ${data.size} bytes, expected ${piece.size}")
        }
        val originalOffset = tracks[piece.track].index.offset(piece.segment)
        for (box in Mp4.boxes(data)) {
            if (box.type != "moof") continue
            for (child in Mp4.children(data, box)) {
                when (child.type) {
                    "mfhd" -> Mp4.putU32(data, child.contentStart + 4, pieceIndex + 1L)
                    "traf" -> Mp4.child(data, child, "tfhd")?.let { tfhd ->
                        val flags = Mp4.u32(data, tfhd.contentStart) and 0xffffff
                        Mp4.putU32(data, tfhd.contentStart + 4, trackId(piece.track))
                        if (flags and 1L != 0L) {
                            val base = Mp4.u64(data, tfhd.contentStart + 8)
                            Mp4.putU64(data, tfhd.contentStart + 8, base - originalOffset + piece.offset)
                        }
                    }
                }
            }
        }
        return data
    }

    private fun trackId(track: Int) = track + 1L

    private fun buildMoov(): ByteArray {
        val timescale = video.movieTimescale
        val duration = durationUs * timescale / 1_000_000

        val mvhd = Mp4.copy(video.data, video.mvhd)
        val mvhdVersion = mvhd[8].toInt()
        if (mvhdVersion == 1) Mp4.putU64(mvhd, 8 + 4 + 16 + 4, duration)
        else Mp4.putU32(mvhd, 8 + 4 + 8 + 4, duration.coerceAtMost(0xffffffffL))
        Mp4.putU32(mvhd, mvhd.size - 4, 3) // next_track_ID

        val traks = tracks.mapIndexed { track, header ->
            val trak = Mp4.copy(header.data, header.trak)
            patchTrak(trak, trackId(track), duration, header.movieTimescale, timescale)
            trak
        }

        val mehd = Mp4.box("mehd", byteArrayOf(1, 0, 0, 0), ByteArray(8).also { Mp4.putU64(it, 0, duration) })
        val trexes = tracks.mapIndexed { track, header ->
            val trex = Mp4.copy(header.data, header.trex ?: throw IOException("no trex box"))
            Mp4.putU32(trex, 8 + 4, trackId(track))
            trex
        }
        val mvex = Mp4.box("mvex", mehd, *trexes.toTypedArray())

        return Mp4.box("moov", mvhd, *traks.toTypedArray(), mvex)
    }

    /** Gives a copied `trak` its new ID and duration, and moves its edit list to [toTimescale]. */
    private fun patchTrak(trak: ByteArray, id: Long, duration: Long, fromTimescale: Long, toTimescale: Long) {
        val root = Mp4.boxes(trak).single()
        Mp4.child(trak, root, "tkhd")?.let { tkhd ->
            val pos = tkhd.contentStart
            trak[pos + 3] = (trak[pos + 3].toInt() or 0x3).toByte() // enabled, in movie
            if (trak[pos].toInt() == 1) {
                Mp4.putU32(trak, pos + 4 + 16, id)
                Mp4.putU64(trak, pos + 4 + 16 + 8, duration)
            } else {
                Mp4.putU32(trak, pos + 4 + 8, id)
                Mp4.putU32(trak, pos + 4 + 8 + 8, duration.coerceAtMost(0xffffffffL))
            }
        }
        val elst = Mp4.child(trak, root, "edts")?.let { Mp4.child(trak, it, "elst") } ?: return
        if (fromTimescale == toTimescale || fromTimescale == 0L) return
        val version = trak[elst.contentStart].toInt()
        val count = Mp4.u32(trak, elst.contentStart + 4).toInt()
        var pos = elst.contentStart + 8
        repeat(count) {
            if (version == 1) {
                Mp4.putU64(trak, pos, Mp4.u64(trak, pos) * toTimescale / fromTimescale)
                pos += 20
            } else {
                val scaled = Mp4.u32(trak, pos) * toTimescale / fromTimescale
                Mp4.putU32(trak, pos, scaled.coerceAtMost(0xffffffffL))
                pos += 12
            }
        }
    }

    /** One reference per video segment, covering it and the audio segments after it. */
    private fun buildSidx(): ByteArray {
        val index = video.index
        val videoPieces = pieces.filter { it.track == VIDEO }.sortedBy { it.segment }
        val content = ByteArray(32 + 12 * index.count)
        content[0] = 1 // version
        Mp4.putU32(content, 4, trackId(VIDEO))
        Mp4.putU32(content, 8, index.timescale)
        Mp4.putU64(content, 12, index.earliestPresentationTime)
        // first_offset (20..27) stays 0: the first segment follows right after this box
        content[30] = (index.count shr 8).toByte()
        content[31] = index.count.toByte()
        for (i in 0 until index.count) {
            val start = videoPieces[i].offset
            val end = videoPieces.getOrNull(i + 1)?.offset ?: length
            val pos = 32 + 12 * i
            Mp4.putU32(content, pos, end - start)
            Mp4.putU32(content, pos + 4, index.durations[i])
            Mp4.putU32(content, pos + 8, index.sapWords[i])
        }
        return Mp4.box("sidx", content)
    }

    companion object {
        const val VIDEO = 0
        const val AUDIO = 1
    }
}

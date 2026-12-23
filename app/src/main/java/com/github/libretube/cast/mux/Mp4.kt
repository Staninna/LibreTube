package com.github.libretube.cast.mux

import java.io.ByteArrayOutputStream
import java.io.IOException

/** One ISO-BMFF box inside a byte array. */
internal class Box(val type: String, val start: Int, val size: Int, val headerSize: Int) {
    val end get() = start + size
    val contentStart get() = start + headerSize
}

/** The few MP4 reads and writes the cast muxer needs. */
internal object Mp4 {
    /** Boxes directly inside [from] until [to]. */
    fun boxes(data: ByteArray, from: Int = 0, to: Int = data.size): List<Box> {
        val boxes = mutableListOf<Box>()
        var pos = from
        while (pos + 8 <= to) {
            var size = u32(data, pos)
            val type = String(data, pos + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            if (size == 1L) {
                if (pos + 16 > to) break
                size = u64(data, pos + 8)
                header = 16
            } else if (size == 0L) {
                size = (to - pos).toLong()
            }
            if (size < header || pos + size > to) throw IOException("broken $type box")
            boxes.add(Box(type, pos, size.toInt(), header))
            pos += size.toInt()
        }
        return boxes
    }

    fun children(data: ByteArray, parent: Box) = boxes(data, parent.contentStart, parent.end)

    fun child(data: ByteArray, parent: Box, type: String) =
        children(data, parent).firstOrNull { it.type == type }

    fun u32(data: ByteArray, pos: Int): Long =
        ((data[pos].toLong() and 0xff) shl 24) or ((data[pos + 1].toLong() and 0xff) shl 16) or
            ((data[pos + 2].toLong() and 0xff) shl 8) or (data[pos + 3].toLong() and 0xff)

    fun u64(data: ByteArray, pos: Int): Long = (u32(data, pos) shl 32) or u32(data, pos + 4)

    fun putU32(data: ByteArray, pos: Int, value: Long) {
        data[pos] = (value shr 24).toByte()
        data[pos + 1] = (value shr 16).toByte()
        data[pos + 2] = (value shr 8).toByte()
        data[pos + 3] = value.toByte()
    }

    fun putU64(data: ByteArray, pos: Int, value: Long) {
        putU32(data, pos, value ushr 32)
        putU32(data, pos + 4, value and 0xffffffffL)
    }

    fun copy(data: ByteArray, box: Box): ByteArray = data.copyOfRange(box.start, box.end)

    /** A box made of [type] and [content]. */
    fun box(type: String, vararg content: ByteArray): ByteArray {
        val size = 8 + content.sumOf { it.size }
        val out = ByteArrayOutputStream(size)
        val header = ByteArray(8)
        putU32(header, 0, size.toLong())
        type.toByteArray(Charsets.ISO_8859_1).copyInto(header, 4)
        out.write(header)
        content.forEach { out.write(it) }
        return out.toByteArray()
    }
}

/** A segment index (`sidx`): sizes and durations of the media segments after the header. */
internal class SegmentIndex(
    val timescale: Long,
    val earliestPresentationTime: Long,
    /** Offset of the first segment in the original file. */
    val firstSegmentOffset: Long,
    val sizes: List<Long>,
    val durations: List<Long>,
    /** The `starts_with_SAP`, `SAP_type` and `SAP_delta_time` word of every reference. */
    val sapWords: List<Long>,
) {
    val count get() = sizes.size

    fun startTime(index: Int): Long = earliestPresentationTime + durations.subList(0, index).sum()

    fun offset(index: Int): Long = firstSegmentOffset + sizes.subList(0, index).sum()

    companion object {
        fun parse(data: ByteArray, sidx: Box): SegmentIndex {
            var pos = sidx.contentStart
            val version = data[pos].toInt()
            pos += 4
            pos += 4 // reference_ID
            val timescale = Mp4.u32(data, pos)
            pos += 4
            val earliest: Long
            val firstOffset: Long
            if (version == 0) {
                earliest = Mp4.u32(data, pos)
                firstOffset = Mp4.u32(data, pos + 4)
                pos += 8
            } else {
                earliest = Mp4.u64(data, pos)
                firstOffset = Mp4.u64(data, pos + 8)
                pos += 16
            }
            pos += 2 // reserved
            val count = ((data[pos].toInt() and 0xff) shl 8) or (data[pos + 1].toInt() and 0xff)
            pos += 2
            val sizes = ArrayList<Long>(count)
            val durations = ArrayList<Long>(count)
            val saps = ArrayList<Long>(count)
            repeat(count) {
                val word = Mp4.u32(data, pos)
                if (word and 0x80000000L != 0L) throw IOException("nested segment indexes")
                sizes.add(word and 0x7fffffffL)
                durations.add(Mp4.u32(data, pos + 4))
                saps.add(Mp4.u32(data, pos + 8))
                pos += 12
            }
            return SegmentIndex(timescale, earliest, sidx.end + firstOffset, sizes, durations, saps)
        }
    }
}

/** The header of one fragmented MP4 stream: `ftyp`, `moov` and the `sidx` after it. */
internal class TrackHeader(val data: ByteArray) {
    val moov: Box
    val index: SegmentIndex
    /** Where the header ends in the original file, which is where the `sidx` ends. */
    val headerEnd: Int

    init {
        val top = Mp4.boxes(data)
        moov = top.firstOrNull { it.type == "moov" } ?: throw IOException("no moov box")
        val sidx = top.firstOrNull { it.type == "sidx" } ?: throw IOException("no sidx box")
        index = SegmentIndex.parse(data, sidx)
        headerEnd = sidx.end
    }

    val trak: Box get() = Mp4.child(data, moov, "trak") ?: throw IOException("no trak box")

    val mvhd: Box get() = Mp4.child(data, moov, "mvhd") ?: throw IOException("no mvhd box")

    /** The movie timescale, used by `tkhd`, `elst` and `mehd`. */
    val movieTimescale: Long
        get() {
            val pos = mvhd.contentStart
            return if (data[pos].toInt() == 1) Mp4.u32(data, pos + 20) else Mp4.u32(data, pos + 12)
        }

    val trex: Box?
        get() = Mp4.child(data, moov, "mvex")?.let { Mp4.child(data, it, "trex") }

    /** Length of the stream in microseconds, from its segment index. */
    val durationUs: Long get() = index.durations.sum() * 1_000_000 / index.timescale

    fun segmentStartUs(i: Int): Long = index.startTime(i) * 1_000_000 / index.timescale

    fun segmentDurationUs(i: Int): Long = index.durations[i] * 1_000_000 / index.timescale

    companion object {
        /**
         * Where the header (up to the end of the `sidx`) ends in [prefix], the start of a stream,
         * or null when [prefix] doesn't hold all of it yet.
         *
         * @throws IOException when the stream has media before any `sidx`
         */
        fun headerEnd(prefix: ByteArray): Int? {
            var pos = 0
            while (pos + 8 <= prefix.size) {
                val size = Mp4.u32(prefix, pos)
                val type = String(prefix, pos + 4, 4, Charsets.ISO_8859_1)
                val boxSize = when {
                    size == 1L && pos + 16 <= prefix.size -> Mp4.u64(prefix, pos + 8)
                    size == 1L -> return null
                    else -> size
                }
                if (boxSize < 8 || type == "moof" || type == "mdat") throw IOException("no sidx box")
                if (pos + boxSize > prefix.size) return null
                if (type == "sidx") return (pos + boxSize).toInt()
                pos += boxSize.toInt()
            }
            return null
        }
    }
}

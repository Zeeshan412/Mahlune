package io.mahlune.download

import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.FileSystem
import okio.Path
import okio.use

/**
 * Header repair for a raw YouTube audio stream saved as `.m4a`. The stream is a fragmented MP4 whose `moov`
 * already states the whole duration; AVFoundation adds the fragments' own on top and reports twice the
 * length, so the song would end in as much silence. With the `moov` durations zeroed, as the format has
 * it for fragmented files, only the fragments count. No box changes size, so every offset stays valid.
 */
object FragmentedMp4 {
    private const val MAX_MOOV_BYTES = 4L * 1024 * 1024
    private val CONTAINERS = setOf("trak", "mdia", "edts")

    /** Copies [source] to [sink] with the durations cleared; a file that isn't a fragmented MP4 is copied as is. */
    internal fun clearMoovDurations(source: BufferedSource, sink: BufferedSink) {
        while (source.request(8)) {
            val header = source.peek()
            val size = header.readInt().toLong() and 0xFFFFFFFFL
            val type = header.readUtf8(4)
            if (type == "moov" && size in 8..MAX_MOOV_BYTES && source.request(size)) {
                sink.write(cleared(source.readByteArray(size)))
                break
            }
            // Only small boxes come before moov (ftyp, free); anything else is not the layout this repairs.
            if (size !in 8..MAX_MOOV_BYTES || type == "moof" || type == "mdat" || !source.request(size)) break
            sink.write(source, size)
        }
        sink.writeAll(source)
    }

    /** [clearMoovDurations] on a file saved without it, in place. False when there was nothing to repair. */
    fun repair(fileSystem: FileSystem, file: Path): Boolean = fileSystem.openReadWrite(file, mustExist = true).use { handle ->
        var at = 0L
        val end = handle.size()
        while (at + 8 <= end) {
            val header = Buffer()
            if (handle.read(at, header, 8) < 8) break
            val size = header.readInt().toLong() and 0xFFFFFFFFL
            val type = header.readUtf8(4)
            if (size !in 8..MAX_MOOV_BYTES || at + size > end || type == "moof" || type == "mdat") break
            if (type == "moov") {
                val saved = ByteArray(size.toInt())
                var read = 0
                while (read < saved.size) {
                    val n = handle.read(at + read, saved, read, saved.size - read)
                    if (n <= 0) return@use false
                    read += n
                }
                val cleared = cleared(saved.copyOf())
                if (cleared.contentEquals(saved)) return@use false
                handle.write(at, cleared, 0, cleared.size)
                return@use true
            }
            at += size
        }
        false
    }

    private fun cleared(moov: ByteArray): ByteArray {
        val boxes = children(moov, 8, moov.size)
        if (boxes.none { it.type == "mvex" }) return moov
        clearIn(moov, boxes)
        return moov
    }

    private class Box(val type: String, val body: Int, val end: Int)

    private fun children(bytes: ByteArray, from: Int, to: Int): List<Box> = buildList {
        var at = from
        while (at + 8 <= to) {
            val size = Buffer().write(bytes, at, 4).readInt()
            if (size < 8 || at + size > to) return@buildList
            add(Box(bytes.decodeToString(at + 4, at + 8), at + 8, at + size))
            at += size
        }
    }

    private fun clearIn(bytes: ByteArray, boxes: List<Box>) {
        for (box in boxes) {
            // The duration's place after version+flags: past the two times and the timescale (mvhd, mdhd), or
            // the two times, the track id and a reserved word (tkhd). Version 1 has 8-byte times.
            val wide = box.body < box.end && bytes[box.body].toInt() == 1
            val times = if (wide) 16 else 8
            when (box.type) {
                in CONTAINERS -> clearIn(bytes, children(bytes, box.body, box.end))
                "mvhd", "mdhd" -> zero(bytes, box, 4 + times + 4, wide)
                "tkhd" -> zero(bytes, box, 4 + times + 8, wide)
                // One edit covering the whole track: 0 means "to the end of the fragments".
                "elst" -> if (box.end - box.body == (if (wide) 28 else 20)) zero(bytes, box, 8, wide)
            }
        }
    }

    private fun zero(bytes: ByteArray, box: Box, offset: Int, wide: Boolean) {
        val from = box.body + offset
        val to = from + if (wide) 8 else 4
        if (to <= box.end) bytes.fill(0, from, to)
    }
}

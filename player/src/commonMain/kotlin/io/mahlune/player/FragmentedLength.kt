package io.mahlune.player

import okio.BufferedSource

/**
 * The true length of a saved YouTube audio stream, a fragmented MP4, from its segment index (`sidx`), in milliseconds;
 * null for any other file. AVFoundation can report such a file as twice as long, and playback would run on silently.
 */
internal fun fragmentedLengthMs(source: BufferedSource): Long? {
    while (source.request(8)) {
        val size = source.readInt().toLong() and 0xFFFFFFFFL
        val type = source.readUtf8(4)
        // The index comes before the first fragment.
        if (size < 8 || type == "moof" || type == "mdat") return null
        val body = size - 8
        // Cut short, or no such file at all, whose first bytes read as a huge box.
        if (body > MAX_BOX_BYTES || !source.request(body)) return null
        if (type == "sidx") return segmentsMs(source, body)
        source.skip(body)
    }
    return null
}

/** The boxes before the first fragment are a few kilobytes; each is held in memory whole. */
private const val MAX_BOX_BYTES = 4L * 1024 * 1024

private fun segmentsMs(source: BufferedSource, body: Long): Long? {
    val wide = source.readByte().toInt() == 1
    val head = if (wide) 32 else 24
    if (body < head) return null
    source.skip(3L + 4)
    val timescale = source.readInt().toLong() and 0xFFFFFFFFL
    // The first segment's time and place, and a reserved word.
    source.skip((if (wide) 16L else 8L) + 2)
    val count = source.readShort().toInt() and 0xFFFF
    if (timescale == 0L || count == 0 || body < head + count * 12L) return null
    var total = 0L
    repeat(count) {
        source.skip(4)
        total += source.readInt().toLong() and 0xFFFFFFFFL
        source.skip(4)
    }
    return (total * 1000 / timescale).takeIf { it > 0 }
}

package io.mahlune.mediascanner

import okio.BufferedSource
import okio.ByteString

/**
 * The tags of a FLAC file: its Vorbis comments and front cover. Read here, not by the platform, because
 * AVFoundation reports none of them for FLAC.
 */
class FlacTags(
    /** Comment name in lower case → its first value. */
    val comments: Map<String, String>,
    val picture: ByteString?,
) {
    operator fun get(name: String): String? = comments[name]?.takeIf { it.isNotBlank() }

    companion object {
        private const val BLOCK_VORBIS_COMMENT = 4
        private const val BLOCK_PICTURE = 6
        private const val FRONT_COVER = 3L
        private const val MAX_BLOCK_BYTES = 16L * 1024 * 1024

        /** Null when [source] is not a FLAC stream. [withPicture] false skips the cover's bytes. */
        fun read(source: BufferedSource, withPicture: Boolean): FlacTags? {
            if (!source.request(4) || source.readUtf8(4) != "fLaC") return null
            var comments = emptyMap<String, String>()
            var picture: ByteString? = null
            var pictureIsFront = false
            var last = false
            while (!last && source.request(4)) {
                val header = source.readInt()
                last = header < 0
                val type = (header ushr 24) and 0x7F
                val length = (header and 0xFFFFFF).toLong()
                val wanted = type == BLOCK_VORBIS_COMMENT || (type == BLOCK_PICTURE && withPicture && !pictureIsFront)
                if (!wanted || length > MAX_BLOCK_BYTES) {
                    source.skip(length)
                    continue
                }
                val block = okio.Buffer().apply { write(source, length) }
                if (type == BLOCK_VORBIS_COMMENT) {
                    comments = readComments(block)
                } else {
                    val front = block.readInt().toLong() == FRONT_COVER
                    block.skip(block.readInt().toLong()) // mime type
                    block.skip(block.readInt().toLong()) // description
                    block.skip(16) // width, height, depth, colours
                    val bytes = block.readByteString(block.readInt().toLong())
                    if (picture == null || front) picture = bytes
                    pictureIsFront = front
                }
            }
            return FlacTags(comments, picture)
        }

        private fun readComments(block: okio.Buffer): Map<String, String> {
            block.skip(block.readIntLe().toLong()) // vendor
            val count = block.readIntLe()
            return buildMap {
                repeat(count) {
                    val comment = block.readUtf8(block.readIntLe().toLong())
                    val name = comment.substringBefore('=', "").lowercase()
                    if (name.isNotEmpty() && name !in this) put(name, comment.substringAfter('='))
                }
            }
        }
    }
}

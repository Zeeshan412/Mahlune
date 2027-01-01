package io.mahlune.player

import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FragmentedLengthTest {
    private fun box(type: String, body: Buffer = Buffer()) =
        Buffer().writeInt((body.size + 8).toInt()).writeUtf8(type).also { it.writeAll(body) }

    private fun index(wide: Boolean, timescale: Int, vararg segments: Int) = box(
        "sidx",
        Buffer().apply {
            writeInt(if (wide) 0x01000000 else 0).writeInt(1).writeInt(timescale)
            if (wide) writeLong(0).writeLong(0) else writeInt(0).writeInt(0)
            writeShort(0).writeShort(segments.size)
            segments.forEach { writeInt(5000).writeInt(it).writeInt(0) }
        },
    )

    private fun file(vararg boxes: Buffer) = Buffer().apply { boxes.forEach { writeAll(it) } }

    @Test
    fun addsUpTheSegments() {
        for (wide in listOf(false, true)) {
            val length = fragmentedLengthMs(file(box("ftyp"), box("moov", Buffer().writeUtf8("x".repeat(700))), index(wide, 44_100, 441_000, 441_000, 22_050), box("moof")))
            assertEquals(20_500L, length)
        }
    }

    @Test
    fun knowsNothingOfOtherFiles() {
        assertNull(fragmentedLengthMs(file(box("ftyp"), box("moov"), box("mdat"), index(false, 1000, 5000))))
        assertNull(fragmentedLengthMs(file(box("ftyp"), index(false, 0, 5000))))
        assertNull(fragmentedLengthMs(Buffer().writeUtf8("RIFF0000WAVE, not an MP4")))
        assertNull(fragmentedLengthMs(Buffer()))
    }
}

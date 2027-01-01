package io.mahlune.download

import okio.Buffer
import okio.FileSystem
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FragmentedMp4RepairTest {
    private fun box(type: String, vararg bodies: Buffer): Buffer {
        val body = Buffer().apply { bodies.forEach { writeAll(it) } }
        return Buffer().writeInt((body.size + 8).toInt()).writeUtf8(type).also { it.writeAll(body) }
    }

    private fun header(duration: Int) = box("mvhd", Buffer().writeInt(0).writeInt(0).writeInt(0).writeInt(1000).writeInt(duration).writeInt(7))

    private fun song(duration: Int, fragmented: Boolean = true): ByteArray = Buffer().apply {
        writeAll(box("ftyp", Buffer().writeUtf8("dash0000")))
        writeAll(if (fragmented) box("moov", header(duration), box("mvex")) else box("moov", header(duration)))
        writeAll(box("moof", Buffer().write(Random(1).nextBytes(300))))
    }.readByteArray()

    @Test
    fun repairsASavedSongInPlaceOnce() {
        val fs = FileSystem.SYSTEM
        val file = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "mahlune-repair-${Random.nextInt()}.m4a"
        try {
            fs.write(file) { write(song(200_000)) }
            assertTrue(FragmentedMp4.repair(fs, file))
            assertContentEquals(song(0), fs.read(file) { readByteArray() })
            assertFalse(FragmentedMp4.repair(fs, file))
            // An ordinary MP4 states its length only there.
            fs.write(file) { write(song(200_000, fragmented = false)) }
            assertFalse(FragmentedMp4.repair(fs, file))
            fs.write(file) { writeUtf8("short") }
            assertFalse(FragmentedMp4.repair(fs, file))
            assertEquals(5L, fs.metadata(file).size)
        } finally {
            fs.delete(file, mustExist = false)
        }
    }
}

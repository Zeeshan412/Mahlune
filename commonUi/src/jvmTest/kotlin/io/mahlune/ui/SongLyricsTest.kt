package io.mahlune.ui

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SongLyricsTest {
    private val file = """
        version: '1.0'
        metadata:
          title: Harbour
        lines:
        - text: It's a lamp
          start_ms: 6000
          end_ms: 8000
          words:
          - text: 'It''s '
            start_ms: 6000
          - text: 'a '
            start_ms: 6500
          - text: lamp
            start_ms: 7000
        - text: "On: the water"
          start_ms: 8500
          end_ms: 9500
        plain: |
          It's a lamp
    """.trimIndent()

    private fun row(track: String, artist: String, seconds: Double, synced: String? = "[00:01.50]One\n[00:03.00]Two", lyricsFile: String? = null) =
        JsonObject(
            buildMap {
                put("trackName", JsonPrimitive(track))
                put("artistName", JsonPrimitive(artist))
                put("duration", JsonPrimitive(seconds))
                put("syncedLyrics", JsonPrimitive(synced))
                put("plainLyrics", JsonPrimitive("One\nTwo"))
                put("lyricsfile", JsonPrimitive(lyricsFile))
                put("hasWordSync", JsonPrimitive(lyricsFile != null))
            },
        )

    @Test
    fun readsLineTimes() = assertEquals(
        listOf(LyricLine("One", 1_500, 63_020), LyricLine("Two", 63_020, 73_020)),
        parseLrc("[ar:Someone]\n[00:01.50] One\n[01:03.02]Two\n"),
    )

    @Test
    fun readsWordTimes() {
        val lines = parseLyricsFile(file)
        assertEquals(listOf("It's a lamp", "On: the water"), lines.map { it.text })
        assertEquals(listOf(LyricWord(0, 6_000), LyricWord(5, 6_500), LyricWord(7, 7_000)), lines[0].words)
        assertEquals(9f, lines[0].sungChars(7_500))
        assertEquals(0f, lines[0].sungChars(5_000))
        assertEquals(11f, lines[0].sungChars(20_000))
        assertEquals(1, lines.lineAt(9_000))
        assertEquals(-1, lines.lineAt(0))
    }

    @Test
    fun aLongIntroIsALineOfItsOwn() {
        val lyrics = assertNotNull(pickLyrics(listOf(row("Harbour", "Low Orbit", 200.0, lyricsFile = file)), "Harbour", "Low Orbit", 200_000))
        assertEquals(LyricLine("", 0, 6_000), lyrics.lines.first())
        assertEquals(3, lyrics.lines.size)
    }

    @Test
    fun aRecordingOfAnotherLengthGivesWordsWithoutTimes() {
        val lyrics = assertNotNull(pickLyrics(listOf(row("Harbour", "Low Orbit", 200.0)), "Harbour (Official Video)", "LowOrbitVEVO Low Orbit", 260_000))
        assertEquals(false, lyrics.timed)
        assertEquals(listOf("One", "Two"), lyrics.lines.map { it.text })
    }

    @Test
    fun anotherArtistsSongIsRefused() =
        assertNull(pickLyrics(listOf(row("Harbour", "Somebody Else", 120.0)), "Harbour", "Low Orbit", 200_000))

    @Test
    fun aRomanVersionIsPickedOverHindiAndUrduScript() {
        val urdu = row("Harbour", "Nadia", 200.0, "[00:01.00]تم کہاں ہو")
        val hindi = row("Harbour", "Nadia", 200.0, "[00:01.00]तुम कहाँ हो")
        val roman = row("Harbour", "Nadia", 202.0, "[00:01.00]Tum kahaan ho")
        fun shown(vararg rows: JsonObject) = pickLyrics(rows.toList(), "Harbour", "Nadia", 200_000)?.lines?.single()?.text
        assertEquals("Tum kahaan ho", shown(urdu, hindi, roman))
        assertEquals("Tum kahan ho", shown(urdu, hindi))
        assertEquals("تم کہاں ہو", shown(urdu))
    }

    @Test
    fun convertedWordsKeepTheirTimes() {
        val timed = "lines:\n- text: तुम हो\n  start_ms: 1000\n  end_ms: 2000\n  words:\n  - text: 'तुम '\n    start_ms: 1000\n  - text: हो\n    start_ms: 1500"
        val line = assertNotNull(pickLyrics(listOf(row("Harbour", "Nadia", 200.0, "[00:01.00]तुम हो", timed)), "Harbour", "Nadia", 200_000)).lines.single()
        assertEquals("Tum ho", line.text)
        assertEquals(listOf(LyricWord(0, 1_000), LyricWord(4, 1_500)), line.words)
    }

    @Test
    fun videoTitlesAreCleaned() {
        assertEquals("Young Stunners - Afsanay", cleanSongTitle("Young Stunners - Afsanay (Official Music Video) | Prod. By Jokhay"))
        assertEquals("Harbour", cleanSongTitle("Harbour [Lyrics]"))
        assertEquals("Videotape", cleanSongTitle("Videotape"))
    }

    @Test
    fun searchesAgainWithTheTitleAlone() = runBlocking {
        val asked = mutableListOf<String>()
        val source = LrclibLyrics(
            CannedHttp { request, _ ->
                asked += request.url.queryParameter("q").orEmpty()
                val rows = if (asked.size == 1) "[]" else "[${row("Harbour", "Low Orbit", 200.0)}]"
                textResponse(request, rows, "application/json")
            },
        )
        val lyrics = assertNotNull(source.find("Harbour", "Some Label", 200_500))
        assertTrue(lyrics.timed)
        assertEquals(listOf("Harbour Some Label", "Harbour"), asked)
        // Kept: no third request.
        assertNotNull(source.find("Harbour", "Some Label", 200_500))
        assertEquals(2, asked.size)
    }
}

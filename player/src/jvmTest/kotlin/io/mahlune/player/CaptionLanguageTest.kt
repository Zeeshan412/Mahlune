package io.mahlune.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CaptionLanguageTest {
    private fun pick(language: String, vararg tracks: String) = tracks.toList().inLanguage(language) { it }

    @Test
    fun picksTheLanguageHoweverItsCodeIsWritten() {
        assertEquals("eng", pick("en", "spa", "eng"))
        assertEquals("en-GB", pick("en", "hi", "en-GB"))
        assertEquals("en", pick("en-US", "en-GB".take(2), "en-GB"))
        assertEquals("en-US", pick("en-US", "en-GB", "en-US"))
    }

    @Test
    fun picksNothingInAnotherLanguage() {
        assertNull(pick("hi", "en", "tr"))
        assertNull(pick("en"))
        assertNull(pick("en", ""))
    }
}

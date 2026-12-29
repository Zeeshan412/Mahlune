package io.mahlune.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class DefaultSoundTest {
    private val bass = listOf(0f, 1f) + DEFAULT_EQ_PRESET.bands + DEFAULT_EQ_PRESET.preamp
    private val flat = listOf(0f, 1f) + List(11) { 0f }

    @Test
    fun aNewInstallStartsWithTheBassPreset() {
        assertEquals(bass, restoredEq("", defaulted = false))
        assertEquals(DEFAULT_EQ_PRESET.label, eqPresetLabel(restoredEq("", defaulted = false).subList(2, 12)))
    }

    @Test
    fun aFlatOneNobodyChoseBecomesBassOnce() {
        assertEquals(bass, restoredEq(flat.joinToString(","), defaulted = false))
        assertEquals(flat, restoredEq(flat.joinToString(","), defaulted = true))
    }

    @Test
    fun theListenersOwnChoiceStays() {
        val own = listOf(2f, 1f) + List(10) { 1f }
        assertEquals(own + 0f, restoredEq(own.joinToString(","), defaulted = false))
    }
}

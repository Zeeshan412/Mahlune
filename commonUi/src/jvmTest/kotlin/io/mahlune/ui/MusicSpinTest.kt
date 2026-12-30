package io.mahlune.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Player
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MusicSpinTest {
    private fun status(playing: Boolean) = PlaybackStatus(PlaybackState.Prepared(playing, buffering = false, ended = false))

    @Test
    fun turnsWhileMusicPlaysAndStaysWhereItStopped() = runComposeUiTest {
        val now = MutableStateFlow(status(playing = false))
        val player = object : Player by StubPlayer() {
            override val status: StateFlow<PlaybackStatus> = now
        }
        lateinit var spin: MusicSpin
        mainClock.autoAdvance = false
        setContent { spin = rememberMusicSpin(player, visible = true) }
        fun pass(ms: Long) { waitForIdle(); mainClock.advanceTimeBy(ms); waitForIdle() }
        pass(1_000)
        assertEquals(0f, spin.degrees)

        now.value = status(playing = true)
        pass(3_000)
        val turned = spin.degrees
        assertTrue(turned in 60f..95f, "$turned")

        now.value = status(playing = false)
        pass(100)
        val stopped = spin.degrees
        pass(3_000)
        assertEquals(stopped, spin.degrees)

        now.value = status(playing = true)
        pass(500)
        assertTrue(spin.degrees > stopped)
    }
}

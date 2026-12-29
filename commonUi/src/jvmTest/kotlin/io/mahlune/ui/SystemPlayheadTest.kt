package io.mahlune.ui

import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Progress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SystemPlayheadTest {
    private var time = 0L
    private val head = SystemPlayhead { time }
    private val first = PlayableItem.YtMedia("a", "First", "x", null, "3:20", 200_000L)
    private val second = PlayableItem.YtMedia("b", "Second", "x", null, "5:00", 300_000L)

    private fun status(buffering: Boolean = false, play: Boolean = true) =
        PlaybackStatus(state = PlaybackState.Prepared(play, buffering, ended = false), playWhenReady = play)

    @Test
    fun aNewSongNeverShowsTheLastOnesEnd() {
        val end = Progress(199_900, 200_000)
        head.update(first, status(), end, 1f)
        val moved = assertNotNull(head.update(second, status(), end, 1f))
        assertEquals(0L, moved.positionMs)
        assertEquals(300_000L, moved.durationMs)
        assertEquals(0f, moved.rate)
        // The cover arrives after the song has started.
        head.update(second, status(), Progress(0, 300_000), 1f)
        time += 4_000
        assertEquals(4_000L, head.again()?.positionMs)
    }

    @Test
    fun theLineWaitsWhileBuffering() {
        head.update(first, status(), Progress(50_000, 200_000), 1f)
        time += 1_000
        val waiting = assertNotNull(head.update(first, status(buffering = true), Progress(51_000, 200_000), 1f))
        assertEquals(0f, waiting.rate)
        assertEquals(true, waiting.playing)
        time += 60_000
        assertNull(head.update(first, status(buffering = true), Progress(51_000, 200_000), 1f))
        assertEquals(1f, head.update(first, status(), Progress(51_000, 200_000), 1f)?.rate)
    }

    @Test
    fun saysNothingWhileTheLineIsRightAndCorrectsAJump() {
        head.update(first, status(), Progress(0, 200_000), 1f)
        time += 5_000
        assertNull(head.update(first, status(), Progress(5_100, 200_000), 1f))
        assertEquals(7_000L, head.update(first, status(), Progress(7_000, 200_000), 1f)?.positionMs)
    }

    @Test
    fun tellsAgainEveryTenSecondsWhilePlaying() {
        head.update(first, status(), Progress(0, 200_000), 1f)
        time += 10_000
        assertEquals(10_000L, head.update(first, status(), Progress(10_000, 200_000), 1f)?.positionMs)
    }

    @Test
    fun followsTheSpeedAndAPause() {
        head.update(first, status(), Progress(0, 200_000), 1.5f)
        time += 4_000
        assertNull(head.update(first, status(), Progress(6_000, 200_000), 1.5f))
        val paused = assertNotNull(head.update(first, status(play = false), Progress(6_000, 200_000), 1.5f))
        assertEquals(false, paused.playing)
        time += 60_000
        assertEquals(6_000L, head.again()?.positionMs)
    }
}

package io.mahlune.ui

import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Player
import io.mahlune.player.PlayerError
import io.mahlune.player.QueueChange
import io.mahlune.player.QueueState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackRecoveryTest {
    private val playing = PlaybackStatus(PlaybackState.Prepared(true, buffering = false, ended = false), playWhenReady = true)
    private fun failed(code: String = "E60051", canRetry: Boolean = true) =
        PlaybackStatus(PlaybackState.Error(PlayerError(code, canRetry = canRetry, cause = Exception())), playWhenReady = true)

    /** Ten songs; [load] says how song n does, loaded for the k-th time. */
    private inner class Night(private val load: (song: Int, time: Int) -> PlaybackStatus) : Player by StubPlayer() {
        private val statusFlow = MutableStateFlow(playing)
        override val status: StateFlow<PlaybackStatus> = statusFlow
        private val songs = (0..9).map { PlayableItem.YtMedia("song$it", "Song $it", null, null, null, 200_000L) }
        private val queueFlow = MutableStateFlow(QueueState(songs, 0, queueId = "q", entryIds = songs.indices.map { it.toLong() }))
        override val queue: StateFlow<QueueState> = queueFlow
        private val loads = IntArray(10)
        val calls = mutableListOf<String>()
        val at get() = queueFlow.value.currentIndex

        fun up(song: Int, why: QueueChange) {
            queueFlow.value = queueFlow.value.copy(currentIndex = song, lastChange = why)
            loadNow()
        }

        fun set(status: PlaybackStatus) { statusFlow.value = status }

        private fun loadNow() { statusFlow.value = load(at, ++loads[at]) }

        override fun play() { calls += "play$at"; loadNow() }
        override fun skipNext() { calls += "next"; up(at + 1, QueueChange.User) }
    }

    private fun night(load: (Int, Int) -> PlaybackStatus, test: TestScope.(Night, PlaybackRecovery) -> Unit) = runTest {
        val night = Night(load)
        val recovery = PlaybackRecovery(night, null)
        backgroundScope.launch { recovery.run() }
        runCurrent()
        test(night, recovery)
    }

    private fun TestScope.after(ms: Long) { testScheduler.advanceTimeBy(ms); runCurrent() }

    @Test
    fun aSongThatFailsOncePlaysOnByItself() = night({ _, time -> if (time == 1) failed() else playing }) { night, recovery ->
        night.up(1, QueueChange.Auto)
        runCurrent()
        assertEquals(true, recovery.recovering.value)
        after(2_000)
        assertEquals(playing, night.status.value)
        assertEquals(listOf("play1"), night.calls)
        assertEquals(false, recovery.recovering.value)
    }

    @Test
    fun aSongThatKeepsFailingIsPassedOver() = night({ song, _ -> if (song == 1) failed() else playing }) { night, _ ->
        night.up(1, QueueChange.Auto)
        after(60_000)
        assertEquals(listOf("play1", "play1", "play1", "next"), night.calls)
        assertEquals(2, night.at)
        assertEquals(playing, night.status.value)
    }

    @Test
    fun anUnavailableSongIsPassedOverAtOnce() = night({ song, _ -> if (song == 1) failed("gone", canRetry = false) else playing }) { night, _ ->
        night.up(1, QueueChange.Auto)
        after(4_000)
        assertEquals(listOf("next"), night.calls)
    }

    @Test
    fun aPickedSongStaysUp() = night({ _, _ -> failed() }) { night, recovery ->
        night.up(4, QueueChange.User)
        after(10 * 60_000)
        assertEquals(4, night.at)
        assertEquals(3, night.calls.size)
        assertEquals(false, recovery.recovering.value)
    }

    @Test
    fun aPickedSongThatPlayedForAWhileMayBePassedOver() = night({ song, time -> if (song == 4 && time > 1) failed() else playing }) { night, _ ->
        night.up(4, QueueChange.User)
        after(60_000)
        night.set(failed())
        after(60_000)
        assertEquals(5, night.at)
        assertEquals(playing, night.status.value)
    }

    @Test
    fun withoutAConnectionItWaitsOnTheSongAndGoesOnWhenItIsBack() {
        var online = false
        night({ _, _ -> if (online) playing else failed("network") }) { night, recovery ->
            night.up(3, QueueChange.Auto)
            after(10 * 60_000)
            assertEquals(3, night.at)
            assertEquals(true, recovery.recovering.value)
            online = true
            after(60_000)
            assertEquals(playing, night.status.value)
            assertEquals(false, recovery.recovering.value)
        }
    }

    @Test
    fun aLongOutageDoesNotRunThroughTheQueueNorKeepThePhoneAwake() = night({ _, _ -> failed() }) { night, recovery ->
        night.up(1, QueueChange.Auto)
        after(60 * 60_000)
        assertEquals(4, night.at)
        assertEquals(false, recovery.recovering.value)
        val calls = night.calls.size
        after(60 * 60_000)
        assertEquals(calls, night.calls.size)
    }

    @Test
    fun aPauseEndsIt() = night({ _, _ -> failed() }) { night, recovery ->
        night.up(1, QueueChange.Auto)
        after(500)
        night.set(night.status.value.copy(playWhenReady = false))
        after(60_000)
        assertEquals(emptyList(), night.calls)
        assertEquals(false, recovery.recovering.value)
    }

    @Test
    fun aSongThatFailsRightAfterEachStartIsPassedOverToo() = night({ _, _ -> playing }) { night, _ ->
        night.up(1, QueueChange.Auto)
        repeat(40) {
            if (night.at == 1) night.set(failed())
            after(1_000)
        }
        after(20_000)
        assertEquals(2, night.at)
    }
}

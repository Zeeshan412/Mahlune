package io.mahlune.ui

import io.mahlune.settings.AppSettings
import io.mahlune.ui.SoundInterruptions.Cause
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class SoundInterruptionsTest {
    private class Phone(scope: TestScope, mode: String) : SoundInterruptions.Actions {
        val log = mutableListOf<String>()
        var awake = false
        val calls = SoundInterruptions(scope, { mode }, { scope.currentTime }, this)

        override fun pause() { log += "pause"; calls.onPlaying(false) }
        override fun resume() { log += "resume"; calls.onPlaying(true) }
        override fun setQuiet(quiet: Boolean) { log += if (quiet) "quiet" else "loud" }
        override fun stayAwake(on: Boolean) { awake = on }
    }

    private fun phone(mode: String = AppSettings.AUDIO_FOCUS_APPS, playing: Boolean = true, test: suspend TestScope.(Phone) -> Unit) = runTest {
        val phone = Phone(this, mode)
        phone.calls.onPlaying(playing)
        test(phone)
    }

    private fun TestScope.pass(ms: Long) { testScheduler.advanceTimeBy(ms); runCurrent() }

    @Test
    fun aCallPausesAndTheMusicGoesOnAfterIt() = phone {
        it.calls.begin(Cause.Call)
        assertEquals(listOf("pause"), it.log)
        assertEquals(true, it.awake)
        pass(600_000)
        it.calls.end(Cause.Call)
        pass(1_000)
        assertEquals(listOf("pause", "resume"), it.log)
        assertEquals(false, it.awake)
    }

    @Test
    fun aCallThatIosAlsoReportsResumesOnceBothAreOver() = phone {
        it.calls.begin(Cause.Call)
        it.calls.begin(Cause.System)
        it.calls.end(Cause.System, mayResume = false)
        pass(5_000)
        assertEquals(listOf("pause"), it.log)
        it.calls.end(Cause.Call)
        pass(1_000)
        assertEquals(listOf("pause", "resume"), it.log)
    }

    @Test
    fun resumesWhenIosNeverReportsTheEnd() = phone {
        it.calls.begin(Cause.System)
        it.calls.begin(Cause.Call)
        it.calls.end(Cause.Call)
        pass(3_000)
        assertEquals(listOf("pause", "resume"), it.log)
    }

    @Test
    fun anotherAppsSoundIsWaitedOutAsleep() = phone {
        it.calls.begin(Cause.System)
        assertEquals(false, it.awake)
        pass(540_000)
        it.calls.end(Cause.System)
        pass(1_000)
        assertEquals(listOf("pause", "resume"), it.log)
    }

    @Test
    fun aCallReportedAfterIosKeepsTheAppAwake() = phone {
        it.calls.begin(Cause.System)
        it.calls.begin(Cause.Call)
        assertEquals(true, it.awake)
        it.calls.end(Cause.Call)
        pass(3_000)
        assertEquals(false, it.awake)
    }

    @Test
    fun resumesWhenThePlayerStoppedBeforeTheReport() = phone {
        it.calls.onPlaying(false)
        pass(1_000)
        it.calls.begin(Cause.Call)
        pass(60_000)
        it.calls.end(Cause.Call)
        pass(1_000)
        assertEquals(listOf("pause", "resume"), it.log)
    }

    @Test
    fun musicPausedLongBeforeTheCallStaysPaused() = phone {
        it.calls.onPlaying(false)
        pass(60_000)
        it.calls.begin(Cause.Call)
        it.calls.end(Cause.Call)
        pass(10_000)
        assertEquals(emptyList(), it.log)
    }

    @Test
    fun aSecondCallRightAfterTheFirstWaitsToo() = phone {
        it.calls.begin(Cause.Call)
        it.calls.end(Cause.Call)
        pass(300)
        it.calls.begin(Cause.Call)
        pass(60_000)
        assertEquals(listOf("pause"), it.log)
        it.calls.end(Cause.Call)
        pass(1_000)
        assertEquals("resume", it.log.last())
        assertEquals(1, it.log.count { step -> step == "resume" })
    }

    @Test
    fun playPressedDuringTheCallIsTheListenersChoice() = phone {
        it.calls.begin(Cause.Call)
        it.calls.onPlaying(true)
        it.calls.onPlaying(false)
        pass(60_000)
        it.calls.end(Cause.Call)
        pass(5_000)
        assertEquals(listOf("pause"), it.log)
    }

    @Test
    fun anotherPlayerTakingOverForGoodIsNotTalkedOver() = phone {
        it.calls.begin(Cause.System)
        it.calls.end(Cause.System, mayResume = false)
        pass(5_000)
        assertEquals(listOf("pause"), it.log)
    }

    @Test
    fun canStayPaused() = phone(AppSettings.AUDIO_FOCUS_STOP) {
        it.calls.begin(Cause.Call)
        it.calls.end(Cause.Call)
        pass(5_000)
        assertEquals(listOf("pause"), it.log)
    }

    @Test
    fun canPlayOnQuietly() = phone(AppSettings.AUDIO_FOCUS_LOWER) {
        it.calls.begin(Cause.Call)
        it.calls.end(Cause.Call)
        pass(1_000)
        assertEquals(listOf("quiet", "loud"), it.log)
    }

    @Test
    fun pausingAndPlayingDuringAQuietCallStillGetsLoudAgain() = phone(AppSettings.AUDIO_FOCUS_LOWER) {
        it.calls.begin(Cause.Call)
        it.calls.end(Cause.Call)
        it.calls.onPlaying(false)
        it.calls.onPlaying(true)
        pass(1_000)
        assertEquals(listOf("quiet", "loud"), it.log)
    }

    @Test
    fun headphonesPulledOutPause() = phone {
        it.calls.onHeadphonesGone()
        pass(5_000)
        assertEquals(listOf("pause"), it.log)
    }
}

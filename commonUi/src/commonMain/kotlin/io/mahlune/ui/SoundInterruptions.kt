package io.mahlune.ui

import io.mahlune.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What playback does while a call or another app has the sound: pauses and later goes on, stays paused, or plays on
 * quietly ([AppSettings.audioFocus]). The shell reports what it sees; one call may show up in several ways and in any
 * order, so playback goes on only once all of them are over. All on one thread.
 */
class SoundInterruptions(
    private val scope: CoroutineScope,
    private val mode: () -> String,
    private val now: () -> Long,
    private val actions: Actions,
) {
    interface Actions {
        fun pause()

        fun resume()

        fun setQuiet(quiet: Boolean)

        /**
         * While [on] the app has to stay awake to notice the end: iOS suspends a silent one. Not for [Cause.System] alone:
         * iOS wakes the app at that end itself, and holding on to the sound meanwhile costs it the lock screen's player.
         */
        fun stayAwake(on: Boolean)
    }

    /** [System]: iOS stopped the sound. [Call]: a call rings or runs. [OtherSound]: another app holds the sound. */
    enum class Cause { System, Call, OtherSound }

    private val causes = mutableSetOf<Cause>()
    private var playing = false
    private var playedAt: Long? = null

    /** Playback was stopped by this class, so it goes on afterwards. */
    private var owed = false
    private var hadCall = false
    private var quiet = false
    private var pending: Job? = null

    /** Music plays and nothing else is known to hold the sound. */
    val playsAlone: Boolean get() = playing && causes.isEmpty()

    /** No call and no other app's sound is known of. */
    val undisturbed: Boolean get() = causes.isEmpty()

    /** Every change of the player's play state, whoever made it. */
    fun onPlaying(isPlaying: Boolean) {
        if (isPlaying == playing) return
        playing = isPlaying
        if (!isPlaying) {
            playedAt = now()
            return
        }
        // The listener pressed play meanwhile: theirs to decide from here. iOS may never report a system stop's end.
        owed = false
        causes -= Cause.System
        if (causes.isEmpty()) hadCall = false
        actions.stayAwake(false)
    }

    fun begin(cause: Cause) {
        if (!causes.add(cause)) return
        pending?.cancel()
        if (cause == Cause.Call) hadCall = true
        // iOS may have stopped the player before saying so, and one pauses by hand as the phone rings.
        val wasPlaying = playing || playedAt?.let { now() - it < JUST_NOW_MS } == true
        if (mode() == AppSettings.AUDIO_FOCUS_LOWER && cause != Cause.System) {
            if (wasPlaying && !quiet) {
                quiet = true
                actions.setQuiet(true)
            }
            return
        }
        if (owed) {
            // Already paused for this: another report of the same call, whose end iOS may not tell.
            if (cause == Cause.Call) actions.stayAwake(true)
            return
        }
        if (!wasPlaying) return
        owed = mode() != AppSettings.AUDIO_FOCUS_STOP
        actions.pause()
        if (owed && cause != Cause.System) actions.stayAwake(true)
    }

    /** [mayResume] false: iOS says the other app's sound was no passing interruption. */
    fun end(cause: Cause, mayResume: Boolean = true) {
        if (!causes.remove(cause)) return
        if (!mayResume && !hadCall) owed = false
        when {
            causes.isEmpty() -> settle(SETTLE_MS)
            // The call is over but iOS has not given the sound back: it does not always say so.
            cause == Cause.Call && causes == setOf(Cause.System) -> settle(UNREPORTED_MS)
        }
    }

    private fun settle(afterMs: Long) {
        pending?.cancel()
        pending = scope.launch {
            // The other app still lets go of the sound.
            delay(afterMs)
            causes.clear()
            hadCall = false
            if (quiet) {
                quiet = false
                actions.setQuiet(false)
            }
            val resume = owed
            owed = false
            actions.stayAwake(false)
            if (resume && !playing) actions.resume()
        }
    }

    /** Headphones were pulled out: never play on through the speaker. */
    fun onHeadphonesGone() {
        if (causes.isEmpty() && playing) actions.pause()
    }

    private companion object {
        const val JUST_NOW_MS = 3_000L
        const val SETTLE_MS = 800L
        const val UNREPORTED_MS = 2_500L
    }
}

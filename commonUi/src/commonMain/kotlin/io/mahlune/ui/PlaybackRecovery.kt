package io.mahlune.ui

import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Player
import io.mahlune.player.PlayerError
import io.mahlune.player.QueueChange
import io.mahlune.player.QueueState
import kmpcommon.log.Logger
import kmpcommon.log.info
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import projectcommon.error.Playability

/**
 * Keeps a queue playing with nobody at the phone: a song that fails is tried again, and one that keeps failing is passed
 * over. With no connection it waits on the song it is at, so a short outage does not run through the whole queue. A song
 * the listener just picked is never swapped for another. Runs on the main thread, as [player] needs.
 */
internal class PlaybackRecovery(private val player: Player, private val log: Logger?) {
    private val mutableRecovering = MutableStateFlow(false)

    /** True while a failed song is still to be tried again or passed over. */
    val recovering: StateFlow<Boolean> = mutableRecovering.asStateFlow()

    private var tries = 0
    private var passedOver = 0
    private var waited = 0L

    /** The song [tries] counts for. */
    private var song: Any? = null

    /** The song reached by passing over another, and the last one that played: neither is a pick that must stay up. */
    private var passedTo: Any? = null
    private var played: Any? = null

    suspend fun run(): Unit = coroutineScope {
        launch {
            player.status.map { it.sounds() }.distinctUntilChanged().collectLatest { sounds ->
                if (!sounds) return@collectLatest
                // A song that fails again right after it starts has not recovered.
                delay(RECOVERED_AFTER_MS)
                played = player.queue.value.song()
                startAnew()
            }
        }
        while (true) {
            player.status.first { it.failed() }
            mutableRecovering.value = true
            try {
                recover()
            } finally {
                mutableRecovering.value = false
            }
            // Given up: the song says why and offers to try again.
            player.status.first { !it.failed() }
        }
    }

    /** Until the song plays on, the listener steps in, or there is nothing left to try. */
    private suspend fun recover() {
        while (true) {
            val status = player.status.value
            val error = status.error
            if (error == null || !status.playWhenReady) {
                // Loading: it plays, fails again, or is paused.
                val next = player.status.first { it.failed() || it.sounds() || !it.playWhenReady }
                if (!next.failed()) return
                continue
            }
            val queue = player.queue.value
            if (queue.song() != song) {
                song = queue.song()
                tries = 0
            }
            val step = nextStep(error, queue)
            if (step == null || waited >= GIVE_UP_AFTER_MS) {
                log?.info("recovery gives up on ${error.code} tries=$tries passedOver=$passedOver")
                startAnew()
                return
            }
            val changed = withTimeoutOrNull(step.afterMs) {
                combine(player.status, player.queue) { now, songs -> now to songs }.first { (now, songs) -> !now.failed() || songs.song() != song }
            }
            if (changed != null) continue
            waited += step.afterMs
            log?.info("recovery ${if (step.passOver) "passes over" else "tries again"} ${error.code} tries=$tries passedOver=$passedOver")
            if (step.passOver) {
                passedOver++
                player.skipNext()
                passedTo = player.queue.value.song()
            } else {
                tries++
                // A picture this device cannot show would fail again.
                if (error.code == PlayerError.VIDEO_DECODER_FAILED) player.setAudioOnly(true)
                player.play()
            }
            // The failure stays up until the load begins.
            withTimeoutOrNull(LOAD_BEGINS_MS) { player.status.first { it.error !== error } }
        }
    }

    private fun startAnew() {
        tries = 0
        passedOver = 0
        waited = 0
    }

    private class Step(val afterMs: Long, val passOver: Boolean)

    private fun nextStep(error: PlayerError, queue: QueueState): Step? {
        if (error.code == PlayerError.PLAYBACK_UNAVAILABLE) return null
        val mayPassOver = (queue.lastChange == QueueChange.Auto || song == passedTo || song == played) && player.orderLock.value == null &&
            !player.queueLocked.value && (queue.items.size > 1 || queue.more != null)
        // Song after song fails: the connection or YouTube is the trouble, not the songs.
        val outage = error.code == "network" || error.code == CAPTCHA_CODE || passedOver >= PASS_OVER_AT_MOST
        val verdict = error.playability()
        val hopeless = !error.canRetry || verdict == Playability.Unavailable || verdict == Playability.SignInRequired
        return when {
            hopeless -> if (mayPassOver && passedOver < PASS_OVER_AT_MOST) Step(HOPELESS_AFTER_MS, passOver = true) else null
            tries < TRY_AFTER_MS.size -> Step(TRY_AFTER_MS[tries], passOver = false)
            outage -> Step(OUTAGE_TRY_EVERY_MS, passOver = false)
            mayPassOver -> Step(HOPELESS_AFTER_MS, passOver = true)
            else -> null
        }
    }

    private fun PlaybackStatus.failed() = playWhenReady && state is PlaybackState.Error

    private fun PlaybackStatus.sounds(): Boolean {
        val now = state
        return now is PlaybackState.Prepared && now.playWhenReady && !now.buffering && !now.ended
    }

    /** Which place in which queue: one song may be in it twice. */
    private fun QueueState.song(): Any? = Triple(queueId, entryIds.getOrNull(currentIndex) ?: currentIndex, currentItem)

    private companion object {
        val TRY_AFTER_MS = longArrayOf(1_500, 5_000, 15_000)
        const val OUTAGE_TRY_EVERY_MS = 45_000L
        const val HOPELESS_AFTER_MS = 3_000L
        const val PASS_OVER_AT_MOST = 3
        const val RECOVERED_AFTER_MS = 15_000L
        const val LOAD_BEGINS_MS = 2_000L

        /** A router's restart fits in; a phone out of reach all night is not kept awake for it. */
        const val GIVE_UP_AFTER_MS = 30 * 60_000L
    }
}

package io.mahlune.ui

import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Progress
import io.mahlune.player.isEnded
import kotlin.math.abs

/** What the system's own player (iOS lock screen) is told; it moves the line by itself at [rate] from there. */
data class SystemPlayback(
    val item: PlayableItem?,
    /** The button shows Pause. */
    val playing: Boolean,
    /** 0 while nothing sounds, so the line waits for a load or an empty buffer. */
    val rate: Float,
    val positionMs: Long,
    val durationMs: Long?,
)

/** Decides when the system's player has to be told again, so that its line never leaves the song's. */
class SystemPlayhead(private val now: () -> Long) {
    private var told: SystemPlayback? = null
    private var toldAt = 0L
    private var itemProgress: Progress? = null
    private var staleProgress: Progress? = null

    /** The state to tell the system now, or null while its line is right. */
    fun update(item: PlayableItem?, status: PlaybackStatus, progress: Progress, speed: Float): SystemPlayback? {
        val before = told
        // The queue moves on before the engine does: until then the progress is the last song's.
        if (before != null && before.item != item) staleProgress = itemProgress
        val stale = staleProgress != null && progress == staleProgress
        if (!stale) staleProgress = null
        itemProgress = progress

        val state = status.state as? PlaybackState.Prepared
        val sounding = !stale && status.playWhenReady && state != null && !state.buffering && !state.ended
        val duration = progress.durationMs.takeIf { it > 0 && !stale } ?: item?.durationMs?.takeIf { it > 0 && !progress.isLive }
        val position = if (stale) 0L else progress.positionMs.coerceAtLeast(0L)
        val next = SystemPlayback(
            item = item,
            playing = status.playWhenReady && !status.state.isEnded(),
            rate = if (sounding) speed else 0f,
            positionMs = if (duration != null) minOf(position, duration) else position,
            durationMs = duration,
        )
        val right = before != null && before.copy(positionMs = 0) == next.copy(positionMs = 0) &&
            abs(next.positionMs - shownPosition(before)) <= DRIFT_MS &&
            (next.rate == 0f || now() - toldAt < REFRESH_MS)
        return if (right) null else tell(next)
    }

    /** The last told state moved on to this moment, for telling it again with something added (a cover). */
    fun again(): SystemPlayback? = told?.let { tell(it.copy(positionMs = shownPosition(it))) }

    private fun tell(state: SystemPlayback): SystemPlayback {
        told = state
        toldAt = now()
        return state
    }

    private fun shownPosition(state: SystemPlayback): Long {
        val at = state.positionMs + ((now() - toldAt) * state.rate.toDouble()).toLong()
        return if (state.durationMs != null) minOf(at, state.durationMs) else at
    }

    private companion object {
        const val DRIFT_MS = 1_000L
        const val REFRESH_MS = 10_000L
    }
}

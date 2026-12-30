package io.mahlune.ui

import io.mahlune.download.DownloadChange
import io.mahlune.download.DownloadService
import io.mahlune.download.DownloadState
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.isEnded
import io.mahlune.settings.SettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withTimeoutOrNull

/*
 * iOS puts an app in the background to sleep once it is silent, and starts nothing in it until it is opened again.
 * What follows tells its shell when there is still something to wait for.
 */

/**
 * True while music is meant to play but makes no sound: between two songs, while one loads or buffers, and while a failed
 * one is tried again ([PlaybackCoordinator.recovering]). It gives up after a while, so a song that never comes does not keep the phone awake.
 */
@OptIn(ExperimentalCoroutinesApi::class)
fun awaitsSound(status: Flow<PlaybackStatus>, recovering: Flow<Boolean>): Flow<Boolean> = combine(status, recovering) { now, again -> now.silentFor(again) }
    .distinctUntilChanged()
    .transformLatest { patience ->
        emit(patience > 0)
        if (patience > 0) {
            delay(patience)
            emit(false)
        }
    }
    .distinctUntilChanged()

/** How long to wait for sound from here, in milliseconds; 0 where none is to come, or it is there. */
private fun PlaybackStatus.silentFor(recovering: Boolean): Long {
    val now = state
    return when {
        !playWhenReady -> 0
        // The recovery ends by itself; just failed, it is about to begin.
        now is PlaybackState.Error -> if (recovering) RECOVERY_MS else RECOVERY_BEGINS_MS
        now.isEnded() -> NEXT_SONG_MS
        now is PlaybackState.Prepared && now.playWhenReady && !now.buffering -> 0
        else -> LOADING_MS
    }
}

/** The queue may be over, or its next page still on its way. */
private const val NEXT_SONG_MS = 10_000L
private const val LOADING_MS = 180_000L
private const val RECOVERY_BEGINS_MS = 2_000L
private const val RECOVERY_MS = 45 * 60_000L

/** True while a download runs or waits for its turn. */
fun DownloadService.working(): Flow<Boolean> = changes
    .onSubscription { emit(DownloadChange.Removed("")) }
    .filter { it !is DownloadChange.ProgressChanged }
    .conflate()
    .map { snapshot().any { task -> task.state.isActive } }
    .distinctUntilChanged()

/**
 * Downloads the phone cut short by putting the app to sleep. They are paused in good order and go on when the app is
 * back, even after it was closed meanwhile; those the listener paused stay paused.
 */
class InterruptedDownloads(private val downloads: DownloadService, private val settings: SettingsStore) {
    private fun saved(): Set<String> = settings.string(KEY, "").value.split(',').filter { it.isNotEmpty() }.toSet()

    suspend fun stop() {
        val running = downloads.snapshot().filter { it.state.isActive }.map { it.id }
        if (running.isEmpty()) return
        settings.putString(KEY, (saved() + running).joinToString(","))
        running.forEach(downloads::pause)
        settle(running, STOP_MS)
    }

    suspend fun carryOn() {
        val ids = saved()
        if (ids.isEmpty()) return
        // The app may have slept before the pause was through.
        settle(ids, WAKE_MS)
        settings.putString(KEY, "")
        downloads.snapshot().filter { it.id in ids && it.state == DownloadState.PAUSED }.forEach { downloads.resume(it.id) }
    }

    private suspend fun settle(ids: Collection<String>, withinMs: Long) = withTimeoutOrNull(withinMs) {
        while (downloads.snapshot().any { it.id in ids && it.state.isActive }) delay(50)
    }

    private companion object {
        const val KEY = "downloads.interrupted"
        const val STOP_MS = 2_000L
        const val WAKE_MS = 5_000L
    }
}

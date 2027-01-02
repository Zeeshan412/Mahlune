package io.mahlune.ios

import io.mahlune.download.DownloadService
import io.mahlune.player.Player
import io.mahlune.ui.InterruptedDownloads
import io.mahlune.ui.awaitsSound
import io.mahlune.ui.working
import kmpcommon.log.Logger
import kmpcommon.log.debug
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIBackgroundTaskInvalid
import projectcommon.error.runSuspendCatching

/**
 * Keeps the app awake behind a locked screen for what it still has to do. The next song of a queue: [silence] plays under the
 * music and on until it does, as iOS puts a silent app to sleep. And downloads: iOS grants them some seconds;
 * those cut short go on when the app is back. Runs for the life of the app, on the main thread.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosStayAwake(
    private val player: Player,
    private val silence: IosSilentPlayer,
    /** A failed song is still to be tried again. */
    private val recovering: Flow<Boolean>,
    private val downloads: DownloadService,
    private val interrupted: InterruptedDownloads,
    private val scope: CoroutineScope,
    private val log: Logger,
) {
    private var awaitingSound = false
    private var downloading = false
    private var task = UIBackgroundTaskInvalid

    fun start() {
        scope.launch {
            awaitsSound(player.status, recovering).collect { on ->
                awaitingSound = on
                hold()
            }
        }
        scope.launch {
            combine(player.status, awaitsSound(player.status, recovering)) { now, awaiting -> awaiting || now.sounds() }
                .distinctUntilChanged()
                .collectLatest { on ->
                    // A song's end and the wait for the next one are told one after the other.
                    if (!on) delay(SETTLE_MS)
                    silence.set(on)
                }
        }
        scope.launch {
            downloads.working().collect { on ->
                downloading = on
                hold()
            }
        }
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue,
        ) { _ ->
            hold()
            carryOn()
        }
        carryOn()
    }

    private fun carryOn() {
        scope.launch {
            runSuspendCatching { interrupted.carryOn() }.onFailure { log.captureError(it, "interrupted downloads not resumed") }
        }
    }

    private fun hold() {
        val needed = awaitingSound || downloading
        if (needed == (task != UIBackgroundTaskInvalid)) return
        if (!needed) {
            release()
            return
        }
        task = UIApplication.sharedApplication.beginBackgroundTaskWithName("mahlune") {
            log.debug { "iOS ends the background time downloading=$downloading" }
            scope.launch {
                runSuspendCatching { interrupted.stop() }.onFailure { log.captureError(it, "downloads not paused for sleep") }
                release()
            }
        }
    }

    private fun release() {
        val held = task
        if (held == UIBackgroundTaskInvalid) return
        task = UIBackgroundTaskInvalid
        UIApplication.sharedApplication.endBackgroundTask(held)
    }

    private companion object {
        const val SETTLE_MS = 300L
    }
}

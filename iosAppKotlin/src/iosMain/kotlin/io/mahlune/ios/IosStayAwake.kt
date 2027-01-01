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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIBackgroundTaskInvalid
import projectcommon.error.runSuspendCatching

/**
 * Keeps the app awake behind a locked screen for what it still has to do. The next song of a queue: silence plays until
 * it does, in the music's own session, as iOS puts a silent app to sleep. Not in the open app, which needs none: there
 * the first sound iOS hears must be the song, for the app to become the phone's player. And downloads: iOS grants them some seconds;
 * those cut short go on when the app is back. Runs for the life of the app, on the main thread.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosStayAwake(
    private val player: Player,
    /** A failed song is still to be tried again. */
    private val recovering: Flow<Boolean>,
    private val downloads: DownloadService,
    private val interrupted: InterruptedDownloads,
    private val scope: CoroutineScope,
    private val log: Logger,
) {
    private var silence: AVAudioPlayer? = null
    private var awaitingSound = false
    private var downloading = false
    private var task = UIBackgroundTaskInvalid

    fun start() {
        scope.launch {
            awaitsSound(player.status, recovering).collect { on ->
                awaitingSound = on
                hold()
                updateSilence()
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
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue,
        ) { _ -> updateSilence() }
        // On entering the foreground the app still counts as behind.
        NSNotificationCenter.defaultCenter.addObserverForName(
            UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue,
        ) { _ -> updateSilence() }
        carryOn()
    }

    private fun carryOn() {
        scope.launch {
            runSuspendCatching { interrupted.carryOn() }.onFailure { log.captureError(it, "interrupted downloads not resumed") }
        }
    }

    private fun updateSilence() {
        val on = awaitingSound && UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateBackground
        if (on == (silence != null)) return
        log.debug { "silence while waiting for sound on=$on" }
        silence?.stop()
        silence = if (!on) null else AVAudioPlayer(silentWav(), null).apply {
            numberOfLoops = -1
            play()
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
}

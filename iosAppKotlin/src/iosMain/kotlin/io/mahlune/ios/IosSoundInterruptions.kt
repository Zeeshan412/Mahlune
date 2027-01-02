package io.mahlune.ios

import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Player
import io.mahlune.player.isPlaying
import io.mahlune.ui.showsPause
import io.mahlune.settings.AppSettings
import io.mahlune.settings.SettingsStore
import io.mahlune.settings.flow
import io.mahlune.ui.SoundInterruptions
import io.mahlune.ui.SoundInterruptions.Cause
import kmpcommon.log.Logger
import kmpcommon.log.info
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioPlayer
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionInterruptionWasSuspendedKey
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionPortBuiltInSpeaker
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.currentRoute
import platform.AVFAudio.otherAudioPlaying
import platform.AVFAudio.secondaryAudioShouldBeSilencedHint
import platform.AVFAudio.setActive
import platform.CallKit.CXCall
import platform.CallKit.CXCallObserver
import platform.CallKit.CXCallObserverDelegateProtocol
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.create
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.darwin.NSObject

/**
 * Tells [SoundInterruptions] about calls and other apps' sound, and drives [player] for it. Three sources, since no
 * one of them sees everything: iOS's audio interruptions, the calls iOS knows of (the phone's, and those of apps such
 * as Slack or WhatsApp), and a look at whether another app holds the sound, for a call that only turns ours down.
 * Runs for the life of the app, on the main thread.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosSoundInterruptions(
    private val player: Player,
    settings: SettingsStore,
    private val scope: CoroutineScope,
    private val log: Logger,
) : SoundInterruptions.Actions {
    private val session = AVAudioSession.sharedInstance()
    private val mode = settings.flow(AppSettings.audioFocus)
    private val policy = SoundInterruptions(scope, { mode.value }, { (NSDate().timeIntervalSince1970 * 1000).toLong() }, this)
    private val callObserver = CXCallObserver()
    private val callDelegate = object : NSObject(), CXCallObserverDelegateProtocol {
        override fun callObserver(callObserver: CXCallObserver, callChanged: CXCall) {
            val inCall = callObserver.calls.any { (it as? CXCall)?.hasEnded() == false }
            log.info("call inCall=$inCall")
            if (inCall) policy.begin(Cause.Call) else policy.end(Cause.Call)
        }
    }
    private var silence: AVAudioPlayer? = null

    /** Taken every second while iOS refuses it: logged once. */
    private var lastTold = ""

    /** iOS took the sound session away, or would not give it back. */
    private var lost = false

    /** Another app had the sound: iOS made that one its player, and takes ours back only as at the app's start. */
    private var overtaken = false

    /**
     * iOS shows the lock screen's and Dynamic Island's player only for an app whose sound starts in an ordinary music
     * session: one that starts in the mixed session of [stayAwake], or in one iOS has taken away, plays without it.
     * An intact session is left alone, as taking it again could cut off a call that the music plays quietly under.
     */
    fun beforePlay() {
        if (silence == null && hasMusicSession()) return
        silence?.stop()
        silence = null
        takeSound()
    }

    /**
     * Claims the lock screen again for music that sounds: iOS gives it to the app that took the sound last. Taking an
     * intact session once more changes nothing audible. Not beside a call, which it could cut off.
     */
    private fun claim(why: String) {
        if (silence != null || !policy.playsAlone || session.otherAudioPlaying) return
        if (!hasMusicSession()) {
            takeSound()
        } else {
            val claimed = session.setActive(true, error = null)
            log.info("claimed $why ok=$claimed ${describe()}")
        }
        IosMediaCard.renew?.invoke(false)
    }

    /** A song that has just begun in the open app: by now iOS has heard it, so it can take the app for its player. */
    private suspend fun claimOnceSounding() {
        player.status.map { it.sounds() }.distinctUntilChanged().collectLatest { sounds ->
            if (!sounds) return@collectLatest
            delay(CLAIM_AFTER_MS)
            claim("sounding")
        }
    }

    private fun describe() = "card=${IosMediaCard.describe?.invoke()} category=${session.category} options=${session.categoryOptions} lost=$lost silence=${silence != null} " +
        "others=${session.otherAudioPlaying} hint=${session.secondaryAudioShouldBeSilencedHint} playing=${player.status.value.state.isPlaying()}"

    /** What iOS does around the app, for the log; the card is told again each time, as iOS may have dropped it. */
    private fun observeApp(name: String?, what: String, handler: () -> Unit = {}) {
        NSNotificationCenter.defaultCenter.addObserverForName(name, null, NSOperationQueue.mainQueue) { _ ->
            handler()
            log.info("$what ${describe()}")
            IosMediaCard.renew?.invoke(false)
        }
    }

    private fun hasMusicSession() = !lost && session.category == AVAudioSessionCategoryPlayback &&
        session.categoryOptions and AVAudioSessionCategoryOptionMixWithOthers == 0uL

    fun start() {
        // The main queue: null.
        callObserver.setDelegate(callDelegate, queue = null)
        observe(AVAudioSessionInterruptionNotification) { info ->
            if (info.number(AVAudioSessionInterruptionTypeKey) == AVAudioSessionInterruptionTypeBegan.toLong()) {
                lost = true
                overtaken = true
                // Reported late, on waking up: nothing is interrupted now.
                if (info.number(AVAudioSessionInterruptionWasSuspendedKey) == 1L) return@observe
                log.info("interrupted")
                policy.begin(Cause.System)
            } else {
                val mayResume = (info.number(AVAudioSessionInterruptionOptionKey) ?: 0L) and AVAudioSessionInterruptionOptionShouldResume.toLong() != 0L
                log.info("interruption over mayResume=$mayResume")
                policy.end(Cause.System, mayResume)
            }
        }
        observe(AVAudioSessionRouteChangeNotification) { info ->
            log.info("route changed reason=${info.number(AVAudioSessionRouteChangeReasonKey)}")
            val gone = info.number(AVAudioSessionRouteChangeReasonKey) == AVAudioSessionRouteChangeReasonOldDeviceUnavailable.toLong()
            val onSpeaker = session.currentRoute.outputs.any { (it as? AVAudioSessionPortDescription)?.portType == AVAudioSessionPortBuiltInSpeaker }
            if (gone && onSpeaker) policy.onHeadphonesGone()
        }
        observeApp(UIApplicationWillResignActiveNotification, "leaving")
        observeApp(UIApplicationDidEnterBackgroundNotification, "behind") { claim("behind") }
        observeApp(UIApplicationDidBecomeActiveNotification, "back")
        observeApp(AVAudioSessionMediaServicesWereResetNotification, "iOS restarted its sound") {
            takeSound()
            IosMediaCard.renew?.invoke(true)
        }
        scope.launch { player.status.map { it.showsPause() }.distinctUntilChanged().collect { policy.onPlaying(it) } }
        scope.launch { watchOtherSound() }
        scope.launch { claimOnceSounding() }
    }

    /** Reported only after two looks in a row, so a passing sound does not count. */
    private suspend fun watchOtherSound() {
        var seen = 0
        while (true) {
            delay(1_000)
            if (policy.playsAlone && silence == null && !hasMusicSession()) takeSound()
            if (session.secondaryAudioShouldBeSilencedHint) {
                if (++seen == 2) {
                    log.info("another app holds the sound")
                    policy.begin(Cause.OtherSound)
                }
            } else {
                if (seen >= 2) policy.end(Cause.OtherSound)
                seen = 0
            }
        }
    }

    private fun observe(name: String?, handler: (Map<Any?, *>) -> Unit) {
        NSNotificationCenter.defaultCenter.addObserverForName(name, null, NSOperationQueue.mainQueue) { note ->
            note?.userInfo?.let(handler)
        }
    }

    private fun Map<Any?, *>.number(key: String?): Long? = (this[key] as? NSNumber)?.longLongValue ?: (this[key] as? Number)?.toLong()

    override fun pause() {
        log.info("pause")
        player.pause()
    }

    override fun resume() {
        log.info("resume")
        takeSound()
        player.play()
    }

    override fun setQuiet(quiet: Boolean) = player.setDucked(quiet)

    /** iOS keeps an app awake in the background only while it plays: silence, mixed under the call. */
    override fun stayAwake(on: Boolean) {
        if (!on) {
            if (silence == null) return
            silence?.stop()
            silence = null
            takeSound()
            return
        }
        if (silence != null) return
        overtaken = true
        session.setCategory(AVAudioSessionCategoryPlayback, AVAudioSessionCategoryOptionMixWithOthers, null)
        silence = AVAudioPlayer(silentWav(), null).apply {
            numberOfLoops = -1
            val plays = play()
            log.info("silence under the other sound plays=$plays")
        }
    }

    /** Back to an ordinary music session, which also gets the lock screen's controls. */
    private fun takeSound() {
        session.setCategory(AVAudioSessionCategoryPlayback, error = null)
        lost = !session.setActive(true, error = null)
        val again = overtaken && !lost
        if (again) {
            overtaken = false
            IosMediaCard.renew?.invoke(true)
        }
        val told = "took the sound again=$again lost=$lost"
        if (told != lastTold || again) log.info("$told ${describe()}")
        lastTold = told
    }

    companion object {
        private const val CLAIM_AFTER_MS = 1_500L

        /** The app's one instance, made after the player it drives. */
        var current: IosSoundInterruptions? = null
    }
}

/** A song is heard, not loading, paused or over. */
internal fun PlaybackStatus.sounds(): Boolean {
    val now = state
    return now is PlaybackState.Prepared && now.playWhenReady && !now.buffering && !now.ended
}

/** 8 kHz mono silence. */
@OptIn(ExperimentalForeignApi::class)
internal fun silentWav(seconds: Int = 1): NSData {
    val rate = 8_000
    val data = rate * 2 * seconds
    val wav = ByteArray(44 + data)
    fun text(at: Int, value: String) = value.encodeToByteArray().copyInto(wav, at)
    fun number(at: Int, value: Int, bytes: Int) = repeat(bytes) { wav[at + it] = (value shr (8 * it)).toByte() }
    text(0, "RIFF"); number(4, 36 + data, 4); text(8, "WAVEfmt ")
    number(16, 16, 4); number(20, 1, 2); number(22, 1, 2); number(24, rate, 4); number(28, rate * 2, 4); number(32, 2, 2); number(34, 16, 2)
    text(36, "data"); number(40, data, 4)
    return wav.usePinned { NSData.create(bytes = it.addressOf(0), length = wav.size.toULong()) }
}

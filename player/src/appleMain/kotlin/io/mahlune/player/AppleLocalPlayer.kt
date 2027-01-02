package io.mahlune.player

import io.mahlune.mse.LocalAudioFx
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import platform.AVFoundation.AVAssetTrack
import platform.AVFoundation.AVMediaCharacteristicAudible
import platform.AVFoundation.AVMediaCharacteristicLegible
import platform.AVFoundation.AVMediaSelectionGroup
import platform.AVFoundation.AVMediaSelectionOption
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMutableComposition
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusUnknown
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.addMutableTrackWithMediaType
import platform.AVFoundation.asset
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentMediaSelection
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.error
import platform.AVFoundation.extendedLanguageTag
import platform.AVFoundation.mediaSelectionGroupForMediaCharacteristic
import platform.AVFoundation.mediaType
import platform.AVFoundation.naturalSize
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.presentationSize
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.selectMediaOption
import platform.AVFoundation.selectedMediaOptionInMediaSelectionGroup
import platform.AVFoundation.setForwardPlaybackEndTime
import platform.AVFoundation.setRate
import platform.AVFoundation.setVolume
import platform.AVFoundation.status
import platform.AVFoundation.tracks
import platform.AVFoundation.tracksWithMediaType
import platform.AVFoundation.volume
import platform.CoreMedia.CMTime
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMTimeRangeMake
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.darwin.NSObjectProtocol

/**
 * AVFoundation `AVPlayer` backend — one implementation for iOS and macOS.
 *
 * Per the `LocalPlayer` contract the caller drives it on the main thread; `AVPlayer` is itself
 * thread-safe, so the internal readiness poll + position ticker run on a background dispatcher.
 * Readiness is detected by polling `AVPlayerItem.status`. The end is AVFoundation's own notice, as a
 * file can stop short of the length it states; comparing the play-head to the length stands in where
 * the notice never comes (the module must work inside plain test processes too).
 */
@OptIn(ExperimentalForeignApi::class)
internal class AppleLocalPlayer(
    createSurface: (AVPlayer) -> ApplePlayerSurface? = { null },
) : LocalPlayer {
    private val player = AVPlayer()
    private val surface = createSurface(player)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val audioFx = LocalAudioFx()

    private val _status = MutableStateFlow(PlaybackStatus(state = PlaybackState.Idle))
    override val status: StateFlow<PlaybackStatus> = _status.asStateFlow()

    private val _progress = MutableStateFlow(Progress())
    override val progress: StateFlow<Progress> = _progress.asStateFlow()

    private val _videoQuality = MutableStateFlow(VideoQualityState.DEFAULT)
    override val videoQuality: StateFlow<VideoQualityState> = _videoQuality.asStateFlow()

    private val _captions = MutableStateFlow(CaptionState.DEFAULT)
    override val captions: StateFlow<CaptionState> = _captions.asStateFlow()

    private val _audioTracks = MutableStateFlow(AudioTrackState.DEFAULT)
    override val audioTracks: StateFlow<AudioTrackState> = _audioTracks.asStateFlow()

    private var desiredSpeed: Float = 1f
    private var audioOnly = false
    private var videoHidden = false
    private var released = false
    private var preferVideoQuality = VideoQualityState.AUTO

    /** The current item's end and failure notices. */
    private var endObservers: List<NSObjectProtocol> = emptyList()

    /** The current item's true length where AVFoundation overstates it. */
    private var trueLengthMs: Long? = null

    /** Where the play-head stood still without being paused, and for how many ticks. */
    private var stillAtMs = -1L
    private var stillTicks = 0

    /** The last-applied config; [setConfig] diffs against it so only changed fields re-touch AVPlayer. */
    private var appliedConfig = PlaybackConfig()

    // Track id → (group, option) for selectMediaOption, refreshed when a load reaches Ready.
    private val captionOptions = mutableMapOf<String, Pair<AVMediaSelectionGroup, AVMediaSelectionOption>>()
    private val audioOptions = mutableMapOf<String, Pair<AVMediaSelectionGroup, AVMediaSelectionOption>>()

    /** The underlying player, for an iOS/macOS `AVPlayerLayer`-backed surface to bind to. */
    val player0: AVPlayer get() = player

    init {
        ensurePlaybackAudioSession()
        scope.launch { tick() }
    }

    override fun init() {}

    override fun reset() {
        if (released) return
        stop()
    }

    override fun load(source: PlayableItem.LocalMedia, startPositionMs: Long, playWhenReady: Boolean, config: PlaybackConfig) {
        if (released) return
        val uri = source.uri
        val url = uri.toNsUrl()
        if (url == null) {
            fail("E60001", "bad media uri: $uri")
            return
        }
        // Config applies before finalizeLoad (which calls applyAudioOnly on the new item).
        appliedConfig = config
        audioOnly = config.audioOnly
        videoHidden = config.videoHidden
        preferVideoQuality = config.preferVideoQuality.first
        desiredSpeed = config.speed.coerceAtLeast(0.01f)
        player.setVolume(config.volume.coerceIn(0f, 1f))
        applyAudioFx(config)
        val parts = source.parts?.let(::partsItem)
        val item = parts ?: AVPlayerItem(uRL = url)
        trueLengthMs = null
        stillTicks = 0
        observeEnd(item)
        player.replaceCurrentItemWithPlayerItem(item)
        surface?.setVisible(true)
        _status.update {
            it.copy(state = PlaybackState.Prepared(playWhenReady, buffering = true, ended = false))
        }
        _progress.value = Progress(positionMs = startPositionMs)
        scope.launch { finalizeLoad(item, uri, startPositionMs, split = parts != null) }
    }

    override fun setPartsMix(music: Float, vocals: Float) {
        if (!released) audioFx.mix(music, vocals)
    }

    /** Poll the item to readiness (AVPlayer prepares asynchronously) and finalize, or surface an error. */
    private suspend fun finalizeLoad(item: AVPlayerItem, uri: String, startPositionMs: Long, split: Boolean) {
        val deadlineIterations = LOAD_TIMEOUT_MS / POLL_MS
        var i = 0L
        while (item.status == AVPlayerItemStatusUnknown) {
            if (i++ >= deadlineIterations) {
                if (player.currentItem == item) fail("E60002", "timed out preparing $uri")
                return
            }
            delay(POLL_MS)
        }
        // A newer load may have replaced this item while we polled — abandon the stale one.
        if (player.currentItem != item) return
        if (item.status == AVPlayerItemStatusFailed) {
            // NSError.description carries domain/code/underlying error; localizedDescription is
            // usually just "The operation could not be completed".
            fail("E60003", item.error?.description ?: item.error?.localizedDescription ?: "unknown AVPlayerItem failure")
            return
        }

        val realMs = item.fragmentedLength()
        val statedMs = item.duration.toMillisOrUnknown()
        if (player.currentItem != item) return
        if (realMs != null && (statedMs <= 0L || statedMs > realMs + OVERSTATED_MS)) {
            trueLengthMs = realMs
            item.setForwardPlaybackEndTime(cmTime(realMs))
        }
        val durationMs = lengthMs(item)
        if (startPositionMs > 0L) player.seekToTime(cmTime(startPositionMs))
        audioFx.attach(item, split)
        applyAudioOnly()
        _progress.value = Progress(positionMs = startPositionMs, durationMs = durationMs)
        _status.update {
            val play = (it.state as? PlaybackState.Prepared)?.playWhenReady == true
            it.copy(
                state = PlaybackState.Prepared(play, buffering = false, ended = false),
                videoSize = if (audioOnly) null else item.videoSize(),
            )
        }
        populateTracks(item)
        // As it is now: it may have been paused, or started, while it loaded.
        if (_status.value.playWhenReady) play()
    }

    override fun play() {
        if (released) return
        player.setRate(desiredSpeed)
        _status.update { it.copy(state = it.state.withPlayWhenReady(true)) }
    }

    override fun pause() {
        if (released) return
        player.pause()
        _status.update { it.copy(state = it.state.withPlayWhenReady(false)) }
    }

    override fun seekTo(positionMs: Long) {
        if (released) return
        val clamped = positionMs.coerceAtLeast(0L)
        player.seekToTime(cmTime(clamped))
        _progress.update { it.copy(positionMs = clamped) }
        _status.update { it.copy(state = it.state.withPlayWhenReady(it.state.isPlaying())) }
        if (_status.value.playWhenReady) player.setRate(desiredSpeed)
    }

    override fun stop() {
        if (released) return
        player.pause()
        forgetEnd()
        player.replaceCurrentItemWithPlayerItem(null)
        _progress.value = Progress()
        _status.update { it.copy(state = PlaybackState.Idle) }
        surface?.setVisible(false)
    }

    override fun setConfig(config: PlaybackConfig) {
        if (released) return
        val prev = appliedConfig
        appliedConfig = config

        if (config.volume != prev.volume) {
            player.setVolume(config.volume.coerceIn(0f, 1f))
        }
        if (config.eqBands != prev.eqBands ||
            config.bassBoostDb != prev.bassBoostDb ||
            config.virtualizer != prev.virtualizer ||
            config.preampDb != prev.preampDb ||
            config.inAppAudioFx != prev.inAppAudioFx
        ) {
            applyAudioFx(config)
        }
        if (config.speed != prev.speed) {
            desiredSpeed = config.speed.coerceAtLeast(0.01f)
            if (_status.value.playWhenReady && _status.value.state is PlaybackState.Prepared) {
                player.setRate(desiredSpeed)
            }
        }
        if (config.preferVideoQuality.first != prev.preferVideoQuality.first || config.audioOnly != prev.audioOnly) {
            applyVideoQuality(config.preferVideoQuality.first)
        }
        if (config.videoHidden != prev.videoHidden) {
            videoHidden = config.videoHidden
            applyAudioOnly()
        }
        if (config.preferCaptionLanguage.first != prev.preferCaptionLanguage.first ||
            config.captionVisible != prev.captionVisible
        ) {
            applyCaptions(config)
        }
    }

    /** The equalizer, bass, width and preamp, all neutral while the in-app effects are off. */
    private fun applyAudioFx(config: PlaybackConfig) {
        val on = config.inAppAudioFx
        audioFx.set(
            bands = FloatArray(10) { index -> if (on) config.eqBands.getOrElse(index) { 0f } else 0f },
            bassDb = if (on) config.bassBoostDb.coerceIn(-12f, 12f) else 0f,
            width = if (on) config.virtualizer.coerceIn(0f, 2f) else 1f,
            preampDb = if (on) config.preampDb.coerceIn(-12f, 12f) else 0f,
        )
    }

    private fun applyVideoQuality(quality: String) {
        preferVideoQuality = quality
        // AVPlayer has no per-resolution selection for progressive files; audio-only is the honored axis.
        val ao = appliedConfig.audioOnly || quality == VideoQualityState.AUDIO_ONLY
        audioOnly = ao
        applyAudioOnly()
        _status.update { it.copy(videoSize = if (ao) null else it.videoSize ?: player.currentItem?.videoSize()) }
        _videoQuality.update { state ->
            val video = state.options.firstOrNull { VideoQualityState.heightForQuality(it.quality) != null }
            val actual = when {
                ao -> VideoQualityState.AUDIO_ONLY
                video != null -> video.quality
                else -> state.actualQuality
            }
            state.copy(preferredQuality = quality, actualQuality = actual)
        }
    }

    private fun applyCaptions(config: PlaybackConfig) {
        val item = player.currentItem ?: return
        val legible = item.asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible) ?: return
        val lang = config.preferCaptionLanguage.first
        val undetermined = lang == PlaybackConfig.UNDETERMINED_LANGUAGE
        if (!config.captionVisible || undetermined) {
            item.selectMediaOption(null, legible)
            _captions.update { it.copy(selectedLanguage = null) }
        } else {
            captionOptions[lang]?.let { (group, opt) ->
                item.selectMediaOption(opt, group)
                _captions.update { it.copy(selectedLanguage = lang) }
            }
        }
    }

    override fun selectAudioTrack(id: String) {
        if (released) return
        val item = player.currentItem ?: return
        val (group, opt) = audioOptions[id] ?: return
        item.selectMediaOption(opt, group)
        _audioTracks.update { it.copy(selectedId = id) }
    }

    /** Populate the caption/audio/video-quality states from the ready item's selection groups + tracks. */
    private fun populateTracks(item: AVPlayerItem) {
        val asset = item.asset
        audioOptions.clear()
        captionOptions.clear()

        val audible = asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicAudible)
        _audioTracks.value = if (audible == null) {
            AudioTrackState.DEFAULT
        } else {
            val current = item.currentMediaSelection.selectedMediaOptionInMediaSelectionGroup(audible)
            val tracks = mutableListOf<AudioTrack>()
            var selected: String? = null
            (audible.options ?: emptyList<Any?>()).filterIsInstance<AVMediaSelectionOption>().forEachIndexed { i, opt ->
                val id = opt.extendedLanguageTag ?: "audio#$i"
                audioOptions[id] = audible to opt
                tracks.add(AudioTrack(id, opt.displayName ?: id))
                if (opt == current) selected = id
            }
            if (tracks.isEmpty()) AudioTrackState.DEFAULT else AudioTrackState(tracks, selected)
        }

        val legible = asset.mediaSelectionGroupForMediaCharacteristic(AVMediaCharacteristicLegible)
        _captions.value = if (legible == null) {
            CaptionState.DEFAULT
        } else {
            val current = item.currentMediaSelection.selectedMediaOptionInMediaSelectionGroup(legible)
            val tracks = mutableListOf<CaptionTrack>()
            var selected: String? = null
            (legible.options ?: emptyList<Any?>()).filterIsInstance<AVMediaSelectionOption>().forEach { opt ->
                val lang = opt.extendedLanguageTag ?: "und"
                captionOptions[lang] = legible to opt
                tracks.add(CaptionTrack(lang, opt.displayName ?: lang))
                if (opt == current) selected = lang
            }
            if (tracks.isEmpty()) CaptionState.DEFAULT else CaptionState(tracks, selected)
        }

        val heights = (asset.tracksWithMediaType(AVMediaTypeVideo) ?: emptyList<Any?>())
            .filterIsInstance<AVAssetTrack>()
            .map { it.naturalSize.useContents { minOf(width, height).toInt() } }
            .filter { it > 0 }.distinct().sortedDescending()
        _videoQuality.value = if (heights.isEmpty()) {
            VideoQualityState(emptyList(), VideoQualityState.AUDIO_ONLY, preferVideoQuality)
        } else {
            val options = heights.map { VideoQualityState.optionForHeight(it) } + VideoQualityState.LOCAL_BASE_OPTIONS
            val actual = if (audioOnly) VideoQualityState.AUDIO_ONLY else VideoQualityState.optionForHeight(heights.first()).quality
            VideoQualityState(options, actual, preferVideoQuality)
        }
    }

    /** Enable/disable the video item tracks so audio-only (or a hidden picture) truly stops decoding video. */
    private fun applyAudioOnly() {
        val item = player.currentItem ?: return
        item.tracks.forEach { element ->
            val track = element as? AVPlayerItemTrack ?: return@forEach
            if (track.assetTrack?.mediaType == AVMediaTypeVideo) track.setEnabled(!audioOnly && !videoHidden)
        }
    }

    override fun release() {
        if (released) return
        released = true
        player.pause()
        forgetEnd()
        player.replaceCurrentItemWithPlayerItem(null)
        surface?.setVisible(false)
        surface?.release()
        scope.cancel()
        audioFx.release()
        _status.update { it.copy(state = PlaybackState.Uninitialized(isInitializing = false)) }
    }

    private fun ticking(): Boolean {
        if (released) return false
        val st = _status.value.state as? PlaybackState.Prepared ?: return false
        return st.playWhenReady && !st.ended
    }

    private fun tickOnce() {
        val item = player.currentItem ?: return
        val st = _status.value
        if (st.state !is PlaybackState.Prepared) return
        val posMs = player.currentTime().toMillisOrUnknown().coerceAtLeast(0L)
        val durMs = lengthMs(item)
        val halted = player.rate == 0f && st.playWhenReady && durMs > 0L
        stillTicks = if (halted && posMs == stillAtMs) stillTicks + 1 else 0
        stillAtMs = posMs
        val ended = halted && (posMs >= durMs - END_EPSILON_MS || (stillTicks >= STILL_TICKS && posMs >= durMs - END_STILL_MS))
        _progress.update { it.copy(positionMs = if (ended) durMs else posMs, durationMs = durMs) }
        if (ended) finish(item)
        if (!audioOnly) {
            val vs = item.videoSize()
            if (vs != null && vs != st.videoSize) _status.update { it.copy(videoSize = vs) }
        }
    }

    /** The length as AVFoundation has it by now (it can correct a first estimate), unless it overstates it. */
    private fun lengthMs(item: AVPlayerItem): Long {
        trueLengthMs?.let { return it }
        val now = item.duration.toMillisOrUnknown()
        return if (now > 0L) now else _progress.value.durationMs
    }

    private fun observeEnd(item: AVPlayerItem) {
        forgetEnd()
        val center = NSNotificationCenter.defaultCenter
        endObservers = listOf(
            center.addObserverForName(AVPlayerItemDidPlayToEndTimeNotification, item, null) { _ -> finish(item) },
            center.addObserverForName(AVPlayerItemFailedToPlayToEndTimeNotification, item, null) { note ->
                if (!released && player.currentItem == item) {
                    fail("E60003", note?.userInfo?.get(AVPlayerItemFailedToPlayToEndTimeErrorKey)?.toString() ?: "stopped before the end")
                }
            },
        )
    }

    private fun forgetEnd() {
        endObservers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        endObservers = emptyList()
    }

    /** [item] played to its end: starts over, or ends. Told more than once, and maybe late: a newer item is left alone. */
    private fun finish(item: AVPlayerItem) {
        if (released || player.currentItem != item) return
        val now = _status.value.state as? PlaybackState.Prepared ?: return
        if (!now.playWhenReady || now.buffering || now.ended) return
        stillTicks = 0
        if (appliedConfig.loop) {
            player.seekToTime(cmTime(0L))
            player.setRate(desiredSpeed)
            _progress.update { it.copy(positionMs = 0L) }
            return
        }
        _status.update {
            val state = it.state as? PlaybackState.Prepared
            if (state == null || !state.playWhenReady || state.buffering || player.currentItem != item) {
                it
            } else {
                it.copy(state = PlaybackState.Prepared(false, buffering = false, ended = true))
            }
        }
    }

    private suspend fun tick() {
        while (scope.isActive) {
            if (ticking()) {
                tickOnce()
                delay(TICK_MS)
            } else {
                tickOnce()
                _status.first {
                    val st = it.state as? PlaybackState.Prepared
                    st != null && st.playWhenReady && !st.ended
                }
            }
        }
    }

    private fun fail(code: String, message: String) {
        _status.update { it.copy(state = PlaybackState.Error(PlayerError(code, message))) }
    }

    private fun PlaybackState.withPlayWhenReady(playWhenReady: Boolean): PlaybackState =
        if (this is PlaybackState.Prepared) copy(playWhenReady = playWhenReady, ended = false) else this

    private companion object {
        const val POLL_MS = 20L
        const val LOAD_TIMEOUT_MS = 15_000L
        const val TICK_MS = 200L
        const val END_EPSILON_MS = 120L

        /** Halted this near the end for a second: the sound was over sooner than the file says. */
        const val END_STILL_MS = 3_000L
        const val STILL_TICKS = 5
        const val OVERSTATED_MS = 1_000L
    }
}

/** Both parts as one item, in step: the music as track 1, the vocals as track 2. Null when a file is not there to play. */
@OptIn(ExperimentalForeignApi::class)
private fun partsItem(parts: PlayableItem.LocalMedia.SongParts): AVPlayerItem? {
    val both = AVMutableComposition()
    listOf(parts.musicUri, parts.vocalsUri).forEachIndexed { index, uri ->
        val asset = AVURLAsset(uRL = uri.toNsUrl() ?: return null, options = null)
        val sound = asset.tracksWithMediaType(AVMediaTypeAudio).firstOrNull() as? AVAssetTrack ?: return null
        val track = both.addMutableTrackWithMediaType(AVMediaTypeAudio, preferredTrackID = index + 1) ?: return null
        if (!track.insertTimeRange(CMTimeRangeMake(cmTime(0L), asset.duration), ofTrack = sound, atTime = cmTime(0L), error = null)) return null
    }
    return AVPlayerItem(asset = both)
}

@OptIn(ExperimentalForeignApi::class)
private fun cmTime(ms: Long) = CMTimeMakeWithSeconds(ms / 1000.0, preferredTimescale = 1000)

/** [fragmentedLengthMs] of the item's file; null too when it can't be read. */
private fun AVPlayerItem.fragmentedLength(): Long? {
    val path = (asset as? AVURLAsset)?.URL?.takeIf { it.isFileURL() }?.path ?: return null
    return try {
        FileSystem.SYSTEM.source(path.toPath()).buffer().use(::fragmentedLengthMs)
    } catch (_: okio.IOException) {
        null
    }
}

/** Natural video dimensions of the item, or null if it has no visible video (audio-only file). */
@OptIn(ExperimentalForeignApi::class)
private fun AVPlayerItem.videoSize(): VideoSize? =
    presentationSize.useContents {
        if (width > 0.0 && height > 0.0) VideoSize(width.toInt(), height.toInt()) else null
    }

/** `CValue<CMTime>` → milliseconds, or [Progress.DURATION_UNKNOWN] for NaN/indefinite times. */
@OptIn(ExperimentalForeignApi::class)
private fun CValue<CMTime>.toMillisOrUnknown(): Long {
    val seconds = CMTimeGetSeconds(this)
    return if (seconds.isNaN() || seconds.isInfinite() || seconds < 0.0) {
        Progress.DURATION_UNKNOWN
    } else {
        (seconds * 1000.0).toLong()
    }
}

private fun String.toNsUrl(): NSURL? =
    (if (contains("://")) NSURL.URLWithString(this) else NSURL.fileURLWithPath(this))?.inCurrentContainer()

/** An app update can move the app's folder: a saved file uri of the former one is followed to the same file in this one. */
private fun NSURL.inCurrentContainer(): NSURL {
    val saved = path ?: return this
    val files = NSFileManager.defaultManager
    if (!isFileURL() || files.fileExistsAtPath(saved)) return this
    val inside = saved.substringAfter("/Documents/", "")
    val documents = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).firstOrNull() as? String
    if (inside.isEmpty() || documents == null) return this
    val moved = "$documents/$inside"
    return if (files.fileExistsAtPath(moved)) NSURL.fileURLWithPath(moved) else this
}

package io.mahlune.ios

import io.mahlune.imageloader.ImageLoader
import io.mahlune.player.Player
import io.mahlune.ui.PlayerTransport
import io.mahlune.ui.SystemPlayback
import io.mahlune.ui.SystemPlayhead
import io.mahlune.ui.artImageRequest
import kmpcommon.log.Logger
import kmpcommon.log.debug
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGImageCreateWithImageInRect
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSNumber
import platform.Foundation.timeIntervalSince1970
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPNowPlayingPlaybackStatePaused
import platform.MediaPlayer.MPNowPlayingPlaybackStatePlaying
import platform.MediaPlayer.MPNowPlayingPlaybackStateStopped
import platform.MediaPlayer.MPRemoteCommand
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandEvent
import platform.MediaPlayer.MPRemoteCommandHandlerStatusCommandFailed
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIApplication
import platform.UIKit.UIImage
import platform.UIKit.beginReceivingRemoteControlEvents

/** Signs the app up as the phone's player again: see [IosSoundInterruptions]. Main thread. */
internal object IosMediaCard {
    /** Shows the song anew; [fresh] also takes the old card down first. Null until there is a player. */
    var renew: ((fresh: Boolean) -> Unit)? = null
}

/**
 * iOS counterpart of Android MediaSession / desktop [io.mahlune.desktop.media.connectMediaSession]:
 * lock screen, Control Center, headset buttons. Does not touch AVAudioSession — that stays
 * `.playback` so background audio keeps running. Skip and seek go through [transport]; they are disabled
 * while [liveLocked], and one that arrives anyway is refused.
 */
@OptIn(ExperimentalForeignApi::class)
fun connectIosMediaSession(
    player: Player,
    transport: PlayerTransport,
    scope: CoroutineScope,
    liveLocked: StateFlow<Boolean>,
    logger: Logger? = null,
    imageLoader: ImageLoader? = null,
) {
    val commands = MPRemoteCommandCenter.sharedCommandCenter()
    commands.playCommand.setEnabled(true)
    commands.pauseCommand.setEnabled(true)
    commands.togglePlayPauseCommand.setEnabled(true)
    val transportCommands = listOf(
        commands.nextTrackCommand,
        commands.previousTrackCommand,
        commands.changePlaybackPositionCommand,
    )
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        liveLocked.collect { locked -> transportCommands.forEach { it.setEnabled(!locked) } }
    }
    fun MPRemoteCommand.addTransportHandler(action: (MPRemoteCommandEvent?) -> Unit) {
        addTargetWithHandler { event ->
            if (liveLocked.value) {
                MPRemoteCommandHandlerStatusCommandFailed
            } else {
                action(event)
                MPRemoteCommandHandlerStatusSuccess
            }
        }
    }
    commands.playCommand.addTargetWithHandler { _ ->
        scope.launch { player.play() }
        MPRemoteCommandHandlerStatusSuccess
    }
    commands.pauseCommand.addTargetWithHandler { _ ->
        scope.launch { player.pause() }
        MPRemoteCommandHandlerStatusSuccess
    }
    commands.togglePlayPauseCommand.addTargetWithHandler { _ ->
        scope.launch { player.togglePlay() }
        MPRemoteCommandHandlerStatusSuccess
    }
    commands.nextTrackCommand.addTransportHandler { _ ->
        scope.launch { transport.skipNext() }
    }
    commands.previousTrackCommand.addTransportHandler { _ ->
        scope.launch { transport.skipPrev() }
    }
    commands.changePlaybackPositionCommand.addTransportHandler { event ->
        val seconds = (event as? MPChangePlaybackPositionCommandEvent)?.positionTime ?: 0.0
        scope.launch { transport.seekTo((seconds * 1000.0).toLong()) }
    }
    UIApplication.sharedApplication.beginReceivingRemoteControlEvents()
    logger?.log(Logger.Level.INFO, "MPRemoteCommandCenter hooked")

    scope.launch {
        val playhead = SystemPlayhead { (NSDate().timeIntervalSince1970 * 1000.0).toLong() }
        var artUrl: String? = null
        var art: MPMediaItemArtwork? = null
        var shown: SystemPlayback? = null
        fun show(state: SystemPlayback) {
            val before = shown
            if (before == null || before.playing != state.playing || before.item != state.item || (before.rate == 0f) != (state.rate == 0f)) {
                logger?.debug { "card playing=${state.playing} rate=${state.rate} item=${state.item != null} sameSong=${before?.item == state.item}" }
            }
            shown = state
            publish(state, art)
        }
        IosMediaCard.renew = { fresh ->
            playhead.again()?.let { state ->
                if (fresh) MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = null
                UIApplication.sharedApplication.beginReceivingRemoteControlEvents()
                show(state)
            }
        }
        val engineSpeed = combine(player.config, player.rateLocked) { config, locked -> if (locked) 1f else config.speed }
        combine(player.status, player.queue, player.progress, engineSpeed) { status, queue, progress, speed ->
            { playhead.update(queue.currentItem, status, progress, speed) } to queue.currentItem?.displayThumbnailUrl
        }.collect { (update, url) ->
            val urlChanged = url != artUrl
            if (urlChanged) {
                artUrl = url
                art = null
            }
            update()?.let { show(it) }
            if (urlChanged && url != null && imageLoader != null) {
                launch {
                    val loaded = loadArtwork(imageLoader, url, logger)
                    if (artUrl == url && loaded != null) {
                        art = loaded
                        // Where the song is by now, not where it was when the cover was asked for.
                        playhead.again()?.let { show(it) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun loadArtwork(loader: ImageLoader, url: String, logger: Logger?): MPMediaItemArtwork? {
    return try {
        val path = loader.retrying { loadFile(artImageRequest(url, ARTWORK_MAX_PX, ARTWORK_MAX_PX)) }
            ?: return null
        val image = UIImage.imageWithContentsOfFile(path.toString())?.square() ?: return null
        val size = image.size
        MPMediaItemArtwork(boundsSize = size) { _ -> image }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger?.debug { "now-playing artwork failed for $url: $e" }
        null
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun publish(state: SystemPlayback, artwork: MPMediaItemArtwork?) {
    val center = MPNowPlayingInfoCenter.defaultCenter()
    val item = state.item
    if (item == null) {
        center.nowPlayingInfo = null
        center.playbackState = MPNowPlayingPlaybackStateStopped
        return
    }
    val info = mutableMapOf<Any?, Any?>()
    item.displayTitle.let { info[MPMediaItemPropertyTitle] = it }
    item.displaySubtitle?.let { info[MPMediaItemPropertyArtist] = it }
    artwork?.let { info[MPMediaItemPropertyArtwork] = it }
    state.durationMs?.let { info[MPMediaItemPropertyPlaybackDuration] = NSNumber(double = it / 1000.0) }
    info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = NSNumber(double = state.positionMs / 1000.0)
    info[MPNowPlayingInfoPropertyPlaybackRate] =
        NSNumber(double = state.rate.toDouble())
    center.nowPlayingInfo = info
    center.playbackState =
        if (state.playing) MPNowPlayingPlaybackStatePlaying else MPNowPlayingPlaybackStatePaused
}

/** The middle square, as the player shows it: the lock screen fits a wide picture in small. */
@OptIn(ExperimentalForeignApi::class)
private fun UIImage.square(): UIImage {
    val source = CGImage ?: return this
    val width = CGImageGetWidth(source).toDouble()
    val height = CGImageGetHeight(source).toDouble()
    if (width == height) return this
    val side = minOf(width, height)
    val cropped = CGImageCreateWithImageInRect(source, CGRectMake((width - side) / 2, (height - side) / 2, side, side)) ?: return this
    return UIImage.imageWithCGImage(cropped).also { CGImageRelease(cropped) }
}

/** The lock screen can fill the phone's width with it. */
private const val ARTWORK_MAX_PX = 1200

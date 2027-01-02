package io.mahlune.ios

import kmpcommon.log.Logger
import kmpcommon.log.debug
import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerLooper
import platform.AVFoundation.AVQueuePlayer
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.rate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import platform.Foundation.writeToFile

/**
 * An Apple player that plays silence under the music, from a song's start to its pause and across the gaps between songs.
 * Streamed songs come out of a sound queue of our own, a new one for each, which iOS knows nothing else of: this is the
 * one player it can take the phone's player ([connectIosMediaSession]) from, and the sound that keeps the app awake
 * behind a locked screen while the next song loads. Main thread.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosSilentPlayer(private val log: Logger) {
    var player = AVQueuePlayer()
        private set
    private var loop: AVPlayerLooper? = null
    private var wanted = false

    init {
        build()
    }

    fun set(on: Boolean) {
        if (wanted == on) return
        wanted = on
        log.debug { "silence under the music on=$on" }
        if (on) player.play() else player.pause()
    }

    /** iOS stops every player for an interruption, and does not start this one again. */
    fun keep() {
        if (wanted && player.rate == 0f) player.play()
    }

    /** After iOS restarted its sound, which leaves every player made before it dead. */
    fun rebuild() {
        player = AVQueuePlayer()
        build()
        if (wanted) player.play()
    }

    private fun build() {
        val path = NSTemporaryDirectory() + "silence.wav"
        if (!silentWav(SECONDS).writeToFile(path, atomically = true)) log.log(Logger.Level.WARN, "silence not written")
        loop = AVPlayerLooper.playerLooperWithPlayer(player, templateItem = AVPlayerItem(uRL = NSURL.fileURLWithPath(path)))
    }

    private companion object {
        const val SECONDS = 30
    }
}

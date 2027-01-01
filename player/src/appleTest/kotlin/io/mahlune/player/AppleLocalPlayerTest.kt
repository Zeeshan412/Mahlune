package io.mahlune.player

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSDate
import platform.Foundation.NSDefaultRunLoopMode
import platform.Foundation.NSRunLoop
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.dateByAddingTimeInterval
import platform.Foundation.runMode
import platform.Foundation.timeIntervalSinceDate
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite
import kotlin.io.encoding.Base64
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end AVPlayer backend test — runs on macOS (the host) against a generated PCM WAV. Uses
 * [runBlocking] (real time, unlike `runTest`'s virtual clock) because it exercises actual playback:
 * the play-head must advance in wall-clock time.
 */
class AppleLocalPlayerTest {
    private var player: LocalPlayer? = null

    @AfterTest
    fun tearDown() {
        player?.release()
    }

    @Test
    fun loads_plays_pauses_and_seeks() = pumpingMainLoop {
        if (!canPlayRealMedia) return@pumpingMainLoop
        val path = NSTemporaryDirectory() + "localplayer_test_3s.wav"
        writeFile(path, sineWavPcm16(seconds = 3.0))
        val p = createLocalPlayer(LocalPlayerContext()).also { player = it }

        p.load(PlayableItem.LocalMedia(path), playWhenReady = true)
        awaitState(p) { it is PlaybackState.Prepared && !it.buffering }
        assertTrue(p.status.value.state is PlaybackState.Prepared, "load failed: ${p.status.value.error}")
        val duration = p.progress.value.durationMs
        assertTrue(duration in 2500L..3500L, "duration should be ~3000ms, was $duration")

        // Playing: the head advances in real time.
        delay(1200)
        val playing = p.progress.value.positionMs
        assertTrue(playing > 400L, "position should advance while playing, was $playing")

        // Paused: the head holds.
        p.pause()
        delay(300)
        val atPause = p.progress.value.positionMs
        delay(500)
        val stillPaused = p.progress.value.positionMs
        assertTrue(stillPaused - atPause < 150L, "should not advance while paused ($atPause -> $stillPaused)")
        assertEquals(false, p.status.value.playWhenReady)

        // Seek moves the head.
        p.seekTo(2000)
        delay(300)
        assertTrue(p.progress.value.positionMs >= 1800L, "seek should land near 2000ms, was ${p.progress.value.positionMs}")

        // Resume to the natural end.
        p.play()
        var waited = 0
        while (!p.status.value.state.isEnded() && waited < 4000) {
            delay(200); waited += 200
        }
        assertTrue(p.status.value.state.isEnded(), "should reach the end of the file")
    }

    /** A song saved by an early version: two seconds of sound in a file that states four. */
    @Test
    fun a_song_stating_twice_its_length_ends_with_its_sound_and_the_next_one_plays() = pumpingMainLoop {
        if (!canPlayRealMedia) return@pumpingMainLoop
        val path = NSTemporaryDirectory() + "localplayer_test_overstated.m4a"
        writeFile(path, Base64.decode(OVERSTATED_SONG))
        val p = createLocalPlayer(LocalPlayerContext()).also { player = it }
        repeat(2) { round ->
            p.load(PlayableItem.LocalMedia(path), playWhenReady = true)
            awaitState(p) { it is PlaybackState.Prepared && !it.buffering }
            val duration = p.progress.value.durationMs
            assertTrue(duration in 1700L..2500L, "song $round: duration should be ~2000ms, was $duration")
            var waited = 0
            while (!p.status.value.state.isEnded() && waited < 3500) {
                delay(100); waited += 100
            }
            assertTrue(p.status.value.state.isEnded(), "song $round should end, at ${p.progress.value.positionMs}ms")
            assertTrue(waited >= 1000, "song $round ended too soon, after ${waited}ms")
        }
    }

    @Test
    fun bad_uri_fails_typed() = pumpingMainLoop {
        val p = createLocalPlayer(LocalPlayerContext()).also { player = it }
        p.load(PlayableItem.LocalMedia(NSTemporaryDirectory() + "does_not_exist.wav"), playWhenReady = false)
        awaitState(p) { it is PlaybackState.Error }
        assertTrue(p.status.value.state is PlaybackState.Error, "loading a missing file must fail")
        assertTrue(p.status.value.error?.code?.startsWith("E600") == true)
    }

    @Test
    fun owns_surface_visibility_for_active_source() {
        val surface = RecordingApplePlayerSurface()
        val p = AppleLocalPlayer { surface }.also { player = it }

        p.load(PlayableItem.LocalMedia(NSTemporaryDirectory() + "surface-test.wav"), playWhenReady = false)
        assertEquals(listOf(true), surface.visibility)

        p.stop()
        assertEquals(listOf(true, false), surface.visibility)

        p.release()
        assertEquals(listOf(true, false, false), surface.visibility)
        assertTrue(surface.released)
    }

    /**
     * Real multi-track validation of the capability interfaces on AVFoundation — a generated MP4 with
     * a video track, two audio languages, and two subtitle languages. Skipped when ffmpeg is absent.
     */
    @Test
    fun multitrack_capabilities() = pumpingMainLoop {
        val path = NSTemporaryDirectory() + "localplayer_multitrack.mp4"
        if (!generateMultiTrack(path)) return@pumpingMainLoop // ffmpeg not installed → skip
        val p = createLocalPlayer(LocalPlayerContext()).also { player = it }

        p.load(PlayableItem.LocalMedia(path), playWhenReady = false)
        awaitState(p) { it is PlaybackState.Prepared && !it.buffering }
        assertTrue(p.status.value.state is PlaybackState.Prepared)

        val audio = p.audioTracks.value
        assertTrue(audio.tracks.size >= 2, "expected ≥2 audio tracks, got ${audio.tracks}")
        val captions = p.captions.value
        assertTrue(captions.tracks.isNotEmpty(), "expected caption tracks, got ${captions.tracks}")
        assertTrue(p.videoQuality.value.options.isNotEmpty(), "expected video-quality options")

        // Selecting the second audio track updates the state.
        p.selectAudioTrack(audio.tracks[1].id)
        delay(200)
        assertEquals(audio.tracks[1].id, p.audioTracks.value.selectedId, "audio selection should stick")

        // Enabling a caption track (via config) updates the state.
        p.setConfig(PlaybackConfig(preferCaptionLanguage = captions.tracks.first().languageCode to 1L, captionVisible = true))
        delay(200)
        assertEquals(
            captions.tracks.first().languageCode, p.captions.value.selectedLanguage,
            "caption selection should stick",
        )
    }
}

private class RecordingApplePlayerSurface : ApplePlayerSurface {
    val visibility = mutableListOf<Boolean>()
    var released = false

    override fun setVisible(visible: Boolean) {
        visibility += visible
    }

    override fun release() {
        released = true
    }
}

/** Generate a video + 2-audio + 2-subtitle MP4 via ffmpeg; false if ffmpeg is not installed. */
private fun generateMultiTrack(path: String): Boolean {
    if (runShell("command -v ffmpeg >/dev/null 2>&1") != 0) return false
    val en = NSTemporaryDirectory() + "cap_en.srt"
    val es = NSTemporaryDirectory() + "cap_es.srt"
    writeFile(en, "1\n00:00:00,000 --> 00:00:02,000\nHello\n".encodeToByteArray())
    writeFile(es, "1\n00:00:00,000 --> 00:00:02,000\nHola\n".encodeToByteArray())
    val cmd = "ffmpeg -y -hide_banner -loglevel error " +
        "-f lavfi -i testsrc=duration=2:size=320x240:rate=15 " +
        "-f lavfi -i sine=frequency=440:duration=2 " +
        "-f lavfi -i sine=frequency=880:duration=2 " +
        "-i $en -i $es " +
        "-map 0:v -map 1:a -map 2:a -map 3:s -map 4:s " +
        "-c:v libx264 -c:a aac -c:s mov_text " +
        "-metadata:s:a:0 language=eng -metadata:s:a:1 language=spa " +
        "-metadata:s:s:0 language=eng -metadata:s:s:1 language=spa " +
        path
    return runShell(cmd) == 0
}

/** Poll [player]'s status until it reaches [target] (or a competing terminal state), with a timeout. */
private suspend fun awaitState(
    player: LocalPlayer,
    timeoutMs: Int = 16_000,
    predicate: (PlaybackState) -> Boolean,
) {
    var waited = 0
    while (!predicate(player.status.value.state) && player.status.value.state !is PlaybackState.Error && waited < timeoutMs) {
        delay(50)
        waited += 50
    }
}

/**
 * Runs [block] on a background dispatcher while the calling (test-main) thread drives the main run
 * loop. AVFoundation advances `AVPlayerItem` readiness on the main dispatch queue; a plain
 * `runBlocking` on the test's main thread would starve it and every load would time out. In a real
 * app the host's main run loop provides this pumping.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private fun pumpingMainLoop(timeoutMs: Long = 30_000, block: suspend () -> Unit) {
    val done = CompletableDeferred<Unit>()
    CoroutineScope(Dispatchers.Default).launch {
        try {
            block()
            done.complete(Unit)
        } catch (t: Throwable) {
            done.completeExceptionally(t)
        }
    }
    val start = NSDate()
    while (!done.isCompleted) {
        NSRunLoop.mainRunLoop().runMode(NSDefaultRunLoopMode, beforeDate = NSDate().dateByAddingTimeInterval(0.02))
        if (NSDate().timeIntervalSinceDate(start) > timeoutMs / 1000.0) error("test timed out")
    }
    done.getCompleted() // rethrows a failure from the background block
}

/** Minimal 16-bit mono PCM WAV holding a sine tone — a valid container AVPlayer decodes. */
private fun sineWavPcm16(seconds: Double, sampleRate: Int = 44100, freqHz: Double = 440.0): ByteArray {
    val numSamples = (seconds * sampleRate).toInt()
    val dataSize = numSamples * 2
    val bytes = ByteArray(44 + dataSize)
    var p = 0
    fun str(s: String) { for (c in s) bytes[p++] = c.code.toByte() }
    fun u32(v: Int) {
        bytes[p++] = (v and 0xff).toByte(); bytes[p++] = ((v shr 8) and 0xff).toByte()
        bytes[p++] = ((v shr 16) and 0xff).toByte(); bytes[p++] = ((v shr 24) and 0xff).toByte()
    }
    fun u16(v: Int) { bytes[p++] = (v and 0xff).toByte(); bytes[p++] = ((v shr 8) and 0xff).toByte() }

    str("RIFF"); u32(36 + dataSize); str("WAVE")
    str("fmt "); u32(16); u16(1); u16(1); u32(sampleRate); u32(sampleRate * 2); u16(2); u16(16)
    str("data"); u32(dataSize)
    for (i in 0 until numSamples) {
        val sample = (sin(2 * PI * freqHz * i / sampleRate) * 0.3 * Short.MAX_VALUE).toInt()
        bytes[p++] = (sample and 0xff).toByte(); bytes[p++] = ((sample shr 8) and 0xff).toByte()
    }
    return bytes
}

@OptIn(ExperimentalForeignApi::class)
private fun writeFile(path: String, data: ByteArray) {
    val f = fopen(path, "wb") ?: error("cannot open $path for writing")
    try {
        data.usePinned { pinned ->
            fwrite(pinned.addressOf(0), 1.convert(), data.size.convert(), f)
        }
    } finally {
        fclose(f)
    }
}

/** A fragmented AAC tone of 2 s whose `moov` states 4 s, as YouTube's streams do. */
private const val OVERSTATED_SONG =
    "AAAAIGZ0eXBNNEEgAAACAE00QSBpc282aXNvNWRhc2gAAAKpbW9vdgAAAGxtdmhkAAAAAAAAAAAAAAAAAAAD6AAAD6AAAQAAAQAAAAAAAAAAAA" +
    "AAAAEAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAat0cmFrAAAAXHRraGQA" +
    "AAADAAAAAAAAAAAAAAABAAAAAAAAD6AAAAAAAAAAAAAAAAEBAAAAAAEAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAA" +
    "AAAAFHbWRpYQAAACBtZGhkAAAAAAAAAAAAAAAAAABWIgABWIhVxAAAAAAALWhkbHIAAAAAAAAAAHNvdW4AAAAAAAAAAAAAAABTb3VuZEhhbmRs" +
    "ZXIAAAAA8m1pbmYAAAAQc21oZAAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAAAtnN0YmwAAABqc3RzZAAAAA" +
    "AAAAABAAAAWm1wNGEAAAAAAAAAAQAAAAAAAAAAAAEAEAAAAABWIgAAAAAANmVzZHMAAAAAA4CAgCUAAQAEgICAF0AVAAAAAAA+gAAAPoAFgICA" +
    "BROIVuUABoCAgAECAAAAEHN0dHMAAAAAAAAAAAAAABBzdHNjAAAAAAAAAAAAAAAUc3RzegAAAAAAAAAAAAAAAAAAABBzdGNvAAAAAAAAAAAAAA" +
    "AobXZleAAAACB0cmV4AAAAAAAAAAEAAAABAAAAAAAAAAAAAAAAAAAAYnVkdGEAAABabWV0YQAAAAAAAAAhaGRscgAAAAAAAAAAbWRpcmFwcGwA" +
    "AAAAAAAAAAAAAAAtaWxzdAAAACWpdG9vAAAAHWRhdGEAAAABAAAAAExhdmY2MC4xNi4xMDAAAABMc2lkeAEAAAAAAAABAABWIgAAAAAAAAAAAA" +
    "AAAAAAAAAAAAADAAAJVAAAWACAAAAAAAAI/QAAWACAAAAAAAAAcQAAAESAAAAAAAAAvG1vb2YAAAAQbWZoZAAAAAAAAAABAAAApHRyYWYAAAAc" +
    "dGZoZAACADgAAAABAAAEAAAAAJ0CAAAAAAAAFHRmZHQBAAAAAAAAAAAAAAAAAABsdHJ1bgAAAgEAAAAWAAAAxAAAAJ0AAACEAAAAZQAAAHkAAA" +
    "BSAAAAXQAAAF0AAABWAAAAWwAAAIAAAABSAAAAXQAAAF4AAABVAAAAWgAAAF0AAABdAAAAegAAAFMAAABbAAAAWwAAAFsAAAiYbWRhdN4CAExh" +
    "dmM2MC4zMS4xMDIAAlSiVRHLqfpxbOfn955kqK581kkRK1QxWJ6t1Xj3GexeimjLaRrWRx3A5Vx3Ovgexw3qPdrbeqGrMVWJsVZnrjPVmSrMdG" +
    "xzVUZVKVSk0pNKTRJRJQMDfJvk3ybQwMDAwMDAwMDAwMbNgwMiRSyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyyy8ABEpLaynNkubJc2S5f" +
    "/0//v8dXL17//1v/f664u9fn/+r/8/frjV9f0//q//j7da1fAdvaTDIMDAwMDKBlT1+pivYTi2BGRjEaiKjXFR9IqPpFR9NcRUG+mvjFQs5uNT" +
    "8kb0pgJtRGZFGyKN6KN6JT0UQDz3KLoDz0BroTFTzzzzz/Lm4BGvEZpVZc/bJ4z88/49reVzSaq5bSVqA8ccfDFK3d3cQZqW1+8v57cJO3Bxf+" +
    "PgJ9/chk+DD394Rk+Mwz+8If+Gxn94Rk+Gw77wjJ8fAz++gH+PgO++gHyWge+gH+Gwn30AfGbgE+MQAsayolVoJ//J7ftab//t+P/X+dbklXhx" +
    "zcM6oAApbd4kt2ffELDsCTwF/RkgFbkzDSDg2L+hgYHkRAwMjdtI3QOPEXN0Gpte5qCSxCENVK0EQJ/vwamMpgEQDpuLmLyym+net3P/fBWgMc" +
    "+aCdiOqZYri+jcAA6jERLkQgxYend+//9vn/3/8pJN3xtTVPXtHr2ClWpBiwwZ88145H5t+xkgBh48kPYTTLW2ezZbfG292WXUW2G9YNm2K5aE" +
    "W4kiKkKEiMiynAAO4xCPJicZ109ZXOv/7v2/+3+buXUvJV1V86q98YEZcf3FFFG3gebdz9effoJEUUUXdFyii5ECcQEXRHSUhdlzwTLEiQkYjy" +
    "efBs6YQdgZuG9j6yLD1WCkl0y7suAOwxJYTzOk34q+5//Z+3/l/5VES6SVdd8R35wJpWEwiY26O3R67zMflP75l6hIS6KKDUUUGoNRRRQt0LCs" +
    "DWr66OgV/87Lwd0eRlVUngxuAtGFjzRjvbHMWxrU3nAO4xCQ5SUK01v1W+a//s+//l/7Xdlu9aypnfteevjAhNWVHy+Xyx6p8b9++3Ej5RfL5V" +
    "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" +
    "AAAGk="

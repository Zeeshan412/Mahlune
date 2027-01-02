package io.mahlune.ui.vocals

import io.mahlune.player.PlayableItem
import kotlin.test.assertNull
import java.lang.reflect.Proxy
import io.mahlune.player.PlaybackConfig
import io.mahlune.player.LocalPlayer
import kmpcommon.log.Crumb
import kmpcommon.log.CrumbLogger
import kmpcommon.log.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class Sound(val values: FloatArray) : SongReader {
    private var at = 0
    override val frames get() = values.size / 2L
    override fun read(out: FloatArray, count: Int): Int {
        // As a decoder gives it: a little at a time.
        val n = minOf(count, 1024, (values.size - at) / 2)
        values.copyInto(out, 0, at, at + 2 * n)
        at += 2 * n
        return n
    }
    override fun close() {}
}

private class NoLog(crumbs: List<Crumb>) : CrumbLogger(crumbs) {
    override fun fork(crumbs: List<Crumb>) = NoLog(crumbs)
    override fun log(level: Logger.Level, message: String, error: Throwable?) = Unit
}

private class Written : SongWriter {
    val values = ArrayList<Float>()
    override fun write(sound: FloatArray, count: Int) { for (i in 0 until 2 * count) values.add(sound[i]) }
    override fun close() {}
}

class VocalsTest {
    private val random = Random(7)
    private fun noise(frames: Int) = FloatArray(2 * frames) { random.nextFloat() - 0.5f }

    @Test
    fun transformIsTheTextbookOne() {
        val n = Fft.N
        val re = FloatArray(n) { random.nextFloat() - 0.5f }
        val im = FloatArray(n) { random.nextFloat() - 0.5f }
        val r = re.copyOf()
        val i = im.copyOf()
        Fft().forward(r, i)
        for (k in listOf(0, 1, 2, 3, 1023, 2047, 2048, 2049, 3072, 4096, 5000, 6143)) {
            var wr = 0.0
            var wi = 0.0
            for (t in 0 until n) {
                val a = -2 * PI * (k.toLong() * t % n) / n
                wr += re[t] * cos(a) - im[t] * sin(a)
                wi += re[t] * sin(a) + im[t] * cos(a)
            }
            assertTrue(abs(wr - r[k]) < 0.02 && abs(wi - i[k]) < 0.02, "bin $k: $wr $wi, got ${r[k]} ${i[k]}")
        }
    }

    @Test
    fun aVoiceThatIsTheWholeSongLeavesNoMusic() {
        for (frames in listOf(1, 5000, 254_976, 254_977, 600_000)) {
            val song = noise(frames)
            val music = Written()
            val vocals = Written()
            assertTrue(VocalSplitter { s, v -> s.copyInto(v) }.split(Sound(song), music, vocals, {}) { true })
            assertEquals(song.size, vocals.values.size)
            assertEquals(song.size, music.values.size)
            // The topmost bin is not the model's, as in the one it was made with: noise loses a trace there.
            val lost = vocals.values.indices.maxOf { abs(vocals.values[it] - song[it]) }
            assertTrue(lost < 0.03, "frames $frames lost $lost")
            for (i in song.indices) assertEquals(song[i], vocals.values[i] + music.values[i], 1e-5f)
        }
    }

    @Test
    fun leftAndRightStayApart() {
        val song = FloatArray(2 * 300_000) { if (it % 2 == 0) 0.5f * sin(2 * PI * 440 * (it / 2) / 44_100).toFloat() else 0f }
        val vocals = Written()
        VocalSplitter { s, v ->
            // Keeps the left side only.
            v.fill(0f)
            s.copyInto(v, 0, 0, 2 * VocalSplitter.BINS * VocalSplitter.FRAMES)
        }.split(Sound(song), Written(), vocals, {}) { true }
        for (i in song.indices) assertEquals(song[i], vocals.values[i], 1e-3f)
    }

    /** Against the values the numpy version of the test samples makes, when S points to them. */
    @Test
    fun theModelSeesWhatItWasMadeWith() {
        val folder = System.getenv("VOCALS_REFERENCE") ?: return
        fun floats(name: String) = ByteBuffer.wrap(File(folder, name).readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also(b::get) }
        val seen = floats("seen.f32")
        val said = floats("said.f32")
        val expected = floats("vocals.f32")
        val vocals = Written()
        var piece = 0
        VocalSplitter { s, v ->
            val size = s.size
            var worst = 0f
            for (i in 0 until size) worst = maxOf(worst, abs(s[i] - seen[piece * size + i]))
            assertTrue(worst < 0.01f, "piece $piece differs by $worst")
            said.copyInto(v, 0, piece * size, (piece + 1) * size)
            piece++
        }.split(Sound(floats("song.f32")), Written(), vocals, {}) { true }
        assertEquals(expected.size, vocals.values.size)
        val worst = expected.indices.maxOf { abs(expected[it].coerceIn(-1f, 1f) - vocals.values[it]) }
        println("reference: $piece pieces, sound differs by at most $worst")
        assertTrue(worst < 1e-3f, "sound differs by $worst")
    }

    private class FakeEngine(val files: FileSystem) : VocalEngine {
        override val fileType = "m4a"
        var fails = false
        var hold: CompletableDeferred<Unit>? = null
        override suspend fun prepare(onProgress: (Float) -> Unit) = onProgress(1f)
        override suspend fun split(uri: String, music: Path, vocals: Path, onProgress: (Float) -> Unit) {
            files.write(music) { writeUtf8("m") }
            onProgress(0.5f)
            hold?.await()
            if (fails) error("no")
            files.write(vocals) { writeUtf8("v") }
        }
    }

    private val song = PlayableItem.LocalMedia("file:///Documents/Downloads/Song-abcdefghijk.m4a", videoId = "abcdefghijk")

    private fun splitting(test: suspend (Path, FakeEngine, () -> VocalSplits) -> Unit) = runBlocking {
        val files = FileSystem.SYSTEM
        val folder = kotlin.io.path.createTempDirectory("vocals").toOkioPath()
        val engine = FakeEngine(files)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(20_000) { test(folder, engine) { VocalSplits(engine, folder, files, scope, NoLog(emptyList())) } }
        } finally {
            scope.cancel()
            files.deleteRecursively(folder)
        }
    }

    private suspend fun VocalSplits.until(state: SplitState?) = states.first { it[key(song)] == state }

    private class Deck : LocalPlayer by (Proxy.newProxyInstance(LocalPlayer::class.java.classLoader, arrayOf(LocalPlayer::class.java)) { _, _, _ -> null } as LocalPlayer) {
        val loads = mutableListOf<PlayableItem.LocalMedia>()
        var mix: Pair<Float, Float>? = null
        override fun load(source: PlayableItem.LocalMedia, startPositionMs: Long, playWhenReady: Boolean, config: PlaybackConfig) {
            loads += source
        }
        override fun setPartsMix(music: Float, vocals: Float) {
            mix = music to vocals
        }
    }

    @Test
    fun theSliderTurnsOnePartDown() {
        assertEquals(1f to 1f, loudness(0f))
        assertEquals(1f to 0f, loudness(-1f))
        assertEquals(0f to 1f, loudness(1f))
        assertEquals(1f to 0.25f, loudness(-0.5f))
        assertEquals(listOf(-1f, 0f, 0f, 1f), listOf(0.01f, 0.47f, 0.53f, 0.99f).map(::mixAt))
        assertEquals(-0.5f, mixAt(0.25f))
    }

    @Test
    fun bothPartsPlayOnceOneIsTurnedDown() = splitting { root, _, make ->
        val splits = make()
        val deck = Deck()
        val player = PartsPlayer(deck, splits)
        fun load() = player.load(song, 0, true, PlaybackConfig())
        // Not split yet: the song's own file, whatever the slider says.
        assertFalse(splits.mix(song, -1f))
        load()
        assertNull(deck.loads.last().parts)
        splits.split(song)
        splits.until(SplitState.Ready)
        // Split, and nothing turned down: its own file still.
        splits.mix(song, 0f)
        load()
        assertEquals(song, deck.loads.last())
        assertFalse(splits.mix(song, -0.5f))
        load()
        val parts = deck.loads.last().parts!!
        assertTrue(parts.musicUri.endsWith("music.m4a") && parts.vocalsUri.endsWith("vocals.m4a"))
        assertEquals(1f to 0.25f, deck.mix)
        // From here on the slider is heard without another load, back to the middle too.
        assertTrue(splits.mix(song, 1f))
        assertEquals(0f to 1f, deck.mix)
        assertTrue(splits.mix(song, 0f))
        assertEquals(1f to 1f, deck.mix)
        // Another song's slider does not touch what plays.
        val other = song.copy(videoId = "other")
        assertFalse(splits.mix(other, -1f))
        assertEquals(1f to 1f, deck.mix)
        // The app starts again: the split is still known, and the whole song plays.
        val again = make().also { it.start() }
        again.until(SplitState.Ready)
        assertNull(again.parts(song))
        // A renamed download is the same song.
        assertEquals(again.key(song), again.key(song.copy(uri = "file:///Documents/Downloads/Other.m4a")))
        again.remove(song)
        again.until(null)
        while (FileSystem.SYSTEM.exists(root / again.key(song))) delay(5)
    }

    @Test
    fun aFailedOrStoppedSplitLeavesNothing() = splitting { root, engine, make ->
        val splits = make()
        val folder = root / splits.key(song)
        engine.fails = true
        splits.split(song)
        splits.until(SplitState.Failed)
        assertFalse(FileSystem.SYSTEM.exists(folder))
        engine.fails = false
        engine.hold = CompletableDeferred()
        splits.split(song)
        splits.until(SplitState.Splitting(0.5f))
        splits.remove(song)
        splits.until(null)
        assertFalse(FileSystem.SYSTEM.exists(folder))
        engine.hold = null
        splits.split(song)
        splits.until(SplitState.Ready)
    }
}

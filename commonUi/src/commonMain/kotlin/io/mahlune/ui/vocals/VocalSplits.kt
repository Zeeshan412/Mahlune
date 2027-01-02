package io.mahlune.ui.vocals

import io.mahlune.player.LocalPlayer
import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackConfig
import kmpcommon.log.Logger
import kmpcommon.log.info
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import kotlin.time.TimeSource

/**
 * How loud the music and the vocals are for a slider's place: 0 is the whole song, towards -1 the vocals fade out, towards
 * 1 the music does.
 */
internal fun loudness(mix: Float): Pair<Float, Float> {
    // Squared: the ear hears an even fade.
    fun left(away: Float) = (1f - away.coerceIn(0f, 1f)).let { it * it }
    return left(mix) to left(-mix)
}

/** How far a song's split is; a song nobody asked to split has none. */
sealed interface SplitState {
    /** Another song is being split first. */
    data object Waiting : SplitState

    /** The model comes over the network, once. */
    data class GettingModel(val progress: Float) : SplitState
    data class Splitting(val progress: Float) : SplitState
    data object Ready : SplitState
    data object Failed : SplitState
}

/** Splits songs on this device. */
interface VocalEngine {
    /** The ending of the files it writes, e.g. "m4a". */
    val fileType: String

    /** Brings the model here when it is not yet. */
    suspend fun prepare(onProgress: (Float) -> Unit)

    /** Writes the two parts of the song at [uri]; stops soon after its coroutine is canceled. */
    suspend fun split(uri: String, music: Path, vocals: Path, onProgress: (Float) -> Unit)
}

/** The saved songs that were split into music and vocals, and how much of each is heard. Its functions are called on the main thread. */
class VocalSplits(
    private val engine: VocalEngine,
    private val directory: Path,
    private val fileSystem: FileSystem,
    private val scope: CoroutineScope,
    private val log: Logger,
) {
    private val _states = MutableStateFlow<Map<String, SplitState>>(emptyMap())
    val states: StateFlow<Map<String, SplitState>> = _states.asStateFlow()

    private val _mixes = MutableStateFlow<Map<String, Float>>(emptyMap())

    /** Where each song's slider stands, as [loudness] takes it; 0 for a song that is not here. */
    val mixes: StateFlow<Map<String, Float>> = _mixes.asStateFlow()

    /** Plays the songs; told of a mix that changes under the one it plays. */
    internal var player: PartsPlayer? = null

    private val jobs = mutableMapOf<String, Job>()
    private val oneAtATime = Mutex()

    /** Finds the songs split before; what a split cut short left behind goes. */
    fun start() {
        scope.launch(Dispatchers.IO) {
            val ready = fileSystem.listOrNull(directory).orEmpty().filter { folder ->
                val whole = PARTS.all { fileSystem.exists(folder / fileName(it)) }
                if (!whole && folder.name !in _states.value) fileSystem.deleteRecursively(folder)
                whole
            }
            _states.update { now -> ready.associate { it.name to SplitState.Ready } + now }
        }
    }

    /** The same for every copy of a song from YouTube, whatever its file is called. */
    fun key(item: PlayableItem.LocalMedia): String =
        (item.videoId?.let { "video:$it" } ?: "file:${item.uri.substringAfterLast('/')}").encodeUtf8().sha256().hex().take(32)

    fun split(item: PlayableItem.LocalMedia) {
        val key = key(item)
        if (jobs[key]?.isActive == true || _states.value[key] == SplitState.Ready) return
        set(key, SplitState.Waiting)
        jobs[key] = scope.launch(Dispatchers.Default) {
            val folder = directory / key
            try {
                oneAtATime.withLock {
                    set(key, SplitState.GettingModel(0f))
                    engine.prepare { set(key, SplitState.GettingModel(it)) }
                    set(key, SplitState.Splitting(0f))
                    val started = TimeSource.Monotonic.markNow()
                    fileSystem.createDirectories(folder)
                    val music = folder / "music.part.${engine.fileType}"
                    val vocals = folder / "vocals.part.${engine.fileType}"
                    engine.split(item.uri, music, vocals) { set(key, SplitState.Splitting(it)) }
                    fileSystem.atomicMove(music, folder / fileName(MUSIC))
                    fileSystem.atomicMove(vocals, folder / fileName(VOCALS))
                    log.info("split a song of ${item.durationMs?.div(1000)} s in ${started.elapsedNow().inWholeSeconds} s")
                }
                set(key, SplitState.Ready)
            } catch (canceled: CancellationException) {
                fileSystem.deleteRecursively(folder)
                _states.update { it - key }
                throw canceled
            } catch (failure: Throwable) {
                log.captureError(failure, "song not split")
                fileSystem.deleteRecursively(folder)
                set(key, SplitState.Failed)
            }
        }
    }

    /** Stops the split of [item], or deletes its parts. The whole song is not touched. */
    fun remove(item: PlayableItem.LocalMedia) {
        val key = key(item)
        _mixes.update { it - key }
        val job = jobs.remove(key)
        if (job?.isActive == true) {
            job.cancel()
            return
        }
        _states.update { it - key }
        scope.launch(Dispatchers.IO) { fileSystem.deleteRecursively(directory / key) }
    }

    /** Sets what is heard of [item]. False when it has to be loaded anew for that: its own file plays, not its parts. */
    fun mix(item: PlayableItem.LocalMedia, mix: Float): Boolean {
        val key = key(item)
        _mixes.update { if (mix == 0f) it - key else it + (key to mix) }
        return player?.mix(key, mix) ?: false
    }

    /** The parts to play for [item]; null while its own file does, which sounds best, as long as nothing is turned down. */
    internal fun parts(item: PlayableItem.LocalMedia): PlayableItem.LocalMedia.SongParts? {
        val key = key(item)
        if (key !in _mixes.value || _states.value[key] != SplitState.Ready) return null
        val (music, vocals) = PARTS.map { directory / key / fileName(it) }
        if (!fileSystem.exists(music) || !fileSystem.exists(vocals)) return null
        return PlayableItem.LocalMedia.SongParts(music.toString(), vocals.toString())
    }

    private fun set(key: String, state: SplitState) = _states.update { it + (key to state) }

    private fun fileName(part: String) = "$part.${engine.fileType}"

    private companion object {
        const val MUSIC = "music"
        const val VOCALS = "vocals"
        val PARTS = listOf(MUSIC, VOCALS)
    }
}

/** Plays a split song's two parts together once one of them is turned down; everything else is [player]'s. */
class PartsPlayer(private val player: LocalPlayer, private val splits: VocalSplits) : LocalPlayer by player {
    /** The split song loaded as its two parts. */
    private var loaded: String? = null

    init {
        splits.player = this
    }

    override fun load(source: PlayableItem.LocalMedia, startPositionMs: Long, playWhenReady: Boolean, config: PlaybackConfig) {
        val parts = splits.parts(source)
        val key = splits.key(source)
        loaded = key.takeIf { parts != null }
        if (parts != null) mix(key, splits.mixes.value[key] ?: 0f)
        player.load(source.copy(parts = parts), startPositionMs, playWhenReady, config)
    }

    override fun preload(source: PlayableItem.LocalMedia?) = player.preload(source?.let { it.copy(parts = splits.parts(it)) })

    internal fun mix(key: String, mix: Float): Boolean {
        if (key != loaded) return false
        val (music, vocals) = loudness(mix)
        player.setPartsMix(music, vocals)
        return true
    }
}

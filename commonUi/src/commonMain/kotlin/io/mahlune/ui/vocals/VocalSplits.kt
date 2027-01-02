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

/** What of a split song plays. */
enum class SongPart { Full, Music, Vocals }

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

/** The saved songs that were split into music and vocals, and which part of each plays. Its functions are called on the main thread. */
class VocalSplits(
    private val engine: VocalEngine,
    private val directory: Path,
    private val fileSystem: FileSystem,
    private val scope: CoroutineScope,
    private val log: Logger,
) {
    private val _states = MutableStateFlow<Map<String, SplitState>>(emptyMap())
    val states: StateFlow<Map<String, SplitState>> = _states.asStateFlow()

    private val _parts = MutableStateFlow<Map<String, SongPart>>(emptyMap())
    val parts: StateFlow<Map<String, SongPart>> = _parts.asStateFlow()

    private val jobs = mutableMapOf<String, Job>()
    private val oneAtATime = Mutex()

    /** Finds the songs split before; what a split cut short left behind goes. */
    fun start() {
        scope.launch(Dispatchers.IO) {
            val ready = fileSystem.listOrNull(directory).orEmpty().filter { folder ->
                val whole = SongPart.entries.all { it == SongPart.Full || fileSystem.exists(folder / it.fileName()) }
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
                    fileSystem.atomicMove(music, folder / SongPart.Music.fileName())
                    fileSystem.atomicMove(vocals, folder / SongPart.Vocals.fileName())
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
        _parts.update { it - key }
        val job = jobs.remove(key)
        if (job?.isActive == true) {
            job.cancel()
            return
        }
        _states.update { it - key }
        scope.launch(Dispatchers.IO) { fileSystem.deleteRecursively(directory / key) }
    }

    /** What plays of [item] from its next load on. */
    fun choose(item: PlayableItem.LocalMedia, part: SongPart) = _parts.update { it + (key(item) to part) }

    /** The file to play for [item]: the chosen part's, or its own. */
    internal fun uri(item: PlayableItem.LocalMedia): String {
        val key = key(item)
        val part = _parts.value[key] ?: SongPart.Full
        if (part == SongPart.Full || _states.value[key] != SplitState.Ready) return item.uri
        val file = directory / key / part.fileName()
        return if (fileSystem.exists(file)) file.toString() else item.uri
    }

    private fun set(key: String, state: SplitState) = _states.update { it + (key to state) }

    private fun SongPart.fileName() = "${name.lowercase()}.${engine.fileType}"
}

/** Plays the chosen part of a split song in place of the song's own file; everything else is [player]'s. */
class PartsPlayer(private val player: LocalPlayer, private val splits: VocalSplits) : LocalPlayer by player {
    override fun load(source: PlayableItem.LocalMedia, startPositionMs: Long, playWhenReady: Boolean, config: PlaybackConfig) =
        player.load(source.copy(uri = splits.uri(source)), startPositionMs, playWhenReady, config)

    override fun preload(source: PlayableItem.LocalMedia?) = player.preload(source?.let { it.copy(uri = splits.uri(it)) })
}

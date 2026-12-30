package io.mahlune.ui

import io.mahlune.download.DownloadFormat
import io.mahlune.download.DownloadScratch
import io.mahlune.download.DownloadService
import io.mahlune.download.DownloadState
import io.mahlune.download.DownloadStorage
import io.mahlune.download.DownloadStore
import io.mahlune.download.DownloadTask
import io.mahlune.download.SabrSpecResolver
import io.mahlune.download.downloadDatabaseJdbcDriver
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.PlayerError
import io.mahlune.settings.InMemorySettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundWorkTest {
    private fun prepared(playing: Boolean = true, buffering: Boolean = false, ended: Boolean = false) =
        PlaybackStatus(PlaybackState.Prepared(playing, buffering, ended), playWhenReady = true)

    private fun awake(first: PlaybackStatus, recovering: MutableStateFlow<Boolean> = MutableStateFlow(false), test: TestScope.(MutableStateFlow<PlaybackStatus>, () -> Boolean) -> Unit) = runTest {
        val status = MutableStateFlow(first)
        var on = false
        backgroundScope.launch { awaitsSound(status, recovering).collect { on = it } }
        runCurrent()
        test(status) { runCurrent(); on }
    }

    @Test
    fun staysAwakeFromTheEndOfASongUntilTheNextOneSounds() = awake(prepared()) { status, on ->
        assertEquals(false, on())
        status.value = prepared(playing = false, ended = true)
        assertEquals(true, on())
        status.value = PlaybackStatus(PlaybackState.Idle, playWhenReady = true)
        assertEquals(true, on())
        testScheduler.advanceTimeBy(60_000) // A slow connection.
        assertEquals(true, on())
        status.value = prepared(buffering = true)
        assertEquals(true, on())
        status.value = prepared()
        assertEquals(false, on())
    }

    @Test
    fun sleepsWhenNothingIsToCome() = awake(prepared(playing = false, ended = true)) { status, on ->
        testScheduler.advanceTimeBy(11_000) // The queue is over.
        assertEquals(false, on())
        status.value = PlaybackStatus(PlaybackState.Idle, playWhenReady = true)
        assertEquals(true, on())
        testScheduler.advanceTimeBy(181_000) // It never loads.
        assertEquals(false, on())
        status.value = PlaybackStatus(PlaybackState.Error(PlayerError("E", "failed")), playWhenReady = true)
        testScheduler.advanceTimeBy(2_001) // Nobody tries it again.
        assertEquals(false, on())
        status.value = PlaybackStatus(PlaybackState.Idle, playWhenReady = false) // Paused.
        assertEquals(false, on())
    }

    @Test
    fun staysAwakeWhileAFailedSongIsTriedAgain() {
        val recovering = MutableStateFlow(true)
        awake(PlaybackStatus(PlaybackState.Error(PlayerError("E", "failed")), playWhenReady = true), recovering) { _, on ->
            testScheduler.advanceTimeBy(20 * 60_000)
            assertEquals(true, on())
            recovering.value = false
            on()
            testScheduler.advanceTimeBy(2_001)
            assertEquals(false, on())
        }
    }

    private object NoScratch : DownloadScratch {
        override val path: String get() = throw UnsupportedOperationException()
        override fun length(): Long = 0
        override fun appendSink(): okio.BufferedSink = throw UnsupportedOperationException()
        override fun source(): okio.Source = throw UnsupportedOperationException()
        override fun delete() = Unit
        override fun close() = Unit
    }

    private object NoStorage : DownloadStorage {
        override fun scratch(taskId: String, name: String): DownloadScratch = NoScratch
        override fun deleteScratch(taskId: String) = Unit
        override suspend fun publish(scratch: DownloadScratch, fileName: String, destinationFolder: String): String =
            throw UnsupportedOperationException()
    }

    private fun service(store: DownloadStore, scope: CoroutineScope) = DownloadService(
        store = store, scope = scope, now = { 0L },
        resolver = SabrSpecResolver { awaitCancellation() },
        client = CannedHttp { _, _ -> throw UnsupportedOperationException() },
        userAgent = "test", ffmpeg = null, storage = NoStorage, downloadFolder = { "file:///tmp/dl" },
    )

    private fun task(id: String, state: DownloadState) = DownloadTask(
        id = id, videoId = "v$id", title = id, artist = null, thumbnailUrl = null, format = DownloadFormat.M4A,
        requestedHeight = null, state = state, downloadedBytes = 0, totalBytes = 0, fileUri = null,
        errorMessage = null, createdAt = 0, updatedAt = 0,
    )

    @Test
    fun downloadsCutShortGoOnButThoseTheListenerPausedDoNot() = runBlocking {
        val store = DownloadStore(downloadDatabaseJdbcDriver())
        store.upsert(task("cut", DownloadState.PAUSED))
        store.upsert(task("paused", DownloadState.PAUSED))
        val settings = InMemorySettingsStore()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val later = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val service = service(store, scope)
            assertEquals(false, service.working().first())
            service.resume("cut")
            withTimeout(5_000) { service.working().first { it } }
            InterruptedDownloads(service, settings).stop()
            assertEquals(setOf(DownloadState.PAUSED), store.all().map { it.state }.toSet())
            scope.cancel()

            // The app was closed meanwhile.
            val reopened = service(store, later)
            InterruptedDownloads(reopened, settings).carryOn()
            withTimeout(5_000) { while (store.get("cut")?.state != DownloadState.PREPARING) delay(20) }
            assertEquals(DownloadState.PAUSED, store.get("paused")?.state)

            // Only once.
            reopened.pause("cut")
            withTimeout(5_000) { while (store.get("cut")?.state != DownloadState.PAUSED) delay(20) }
            InterruptedDownloads(reopened, settings).carryOn()
            delay(200)
            assertEquals(DownloadState.PAUSED, store.get("cut")?.state)
        } finally {
            scope.cancel()
            later.cancel()
        }
    }
}

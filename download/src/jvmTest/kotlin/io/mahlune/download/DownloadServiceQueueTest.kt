package io.mahlune.download

import kmphttp.KmpHttpClient
import kmphttp.create
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadServiceQueueTest {

    // Every scratch reads as empty (no ready output from an earlier run); anything else is unexpected.
    private object EmptyScratch : DownloadScratch {
        override val path: String get() = throw UnsupportedOperationException()
        override fun length(): Long = 0
        override fun appendSink(): okio.BufferedSink = throw UnsupportedOperationException()
        override fun source(): okio.Source = throw UnsupportedOperationException()
        override fun delete() = Unit
        override fun close() = Unit
    }

    private object ThrowingStorage : DownloadStorage {
        override fun scratch(taskId: String, name: String): DownloadScratch = EmptyScratch
        override fun deleteScratch(taskId: String) = Unit
        override suspend fun publish(scratch: DownloadScratch, fileName: String, destinationFolder: String): String = throw UnsupportedOperationException()
    }

    private fun task(id: String, state: DownloadState) = DownloadTask(
        id = id, videoId = "v$id", title = id, artist = null, thumbnailUrl = null,
        format = DownloadFormat.M4A, requestedHeight = null, state = state,
        downloadedBytes = 0, totalBytes = 0, fileUri = null, errorMessage = null,
        createdAt = 0, updatedAt = 0,
    )

    // A resolver that never returns — a started task parks in PREPARING, holding its slot.
    private fun service(store: DownloadStore, scope: CoroutineScope, maxConcurrent: Int) = DownloadService(
        store = store, scope = scope, now = { 0L },
        resolver = SabrSpecResolver { awaitCancellation() },
        client = KmpHttpClient.create {}, userAgent = "test", ffmpeg = null,
        storage = ThrowingStorage, downloadFolder = { "file:///tmp/dl" }, maxConcurrent = maxConcurrent,
    )

    @Test
    fun runs_at_most_max_concurrent() = runBlocking {
        val store = DownloadStore(downloadDatabaseJdbcDriver())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(store, scope, maxConcurrent = 2)
        try {
            repeat(5) { service.enqueue(DownloadRequest(videoId = "v$it", title = "t$it", format = DownloadFormat.M4A)) }
            withTimeout(5_000) {
                while (store.all().count { it.state == DownloadState.PREPARING } < 2) delay(20)
            }
            delay(200) // give any over-fill a chance to (wrongly) start
            val counts = store.all().groupingBy { it.state }.eachCount()
            assertEquals(2, counts[DownloadState.PREPARING] ?: 0) // exactly the slot limit runs
            assertEquals(3, counts[DownloadState.QUEUED] ?: 0) // the rest wait
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pause_all_holds_every_queued_task() = runBlocking {
        val store = DownloadStore(downloadDatabaseJdbcDriver())
        listOf("a", "b", "c").forEach { store.upsert(task(it, DownloadState.QUEUED)) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(store, scope, maxConcurrent = 3)
        try {
            service.pauseAll()
            withTimeout(5_000) { while (store.all().any { it.state == DownloadState.QUEUED }) delay(20) }
            assertTrue(store.all().all { it.state == DownloadState.PAUSED })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun a_song_already_on_its_way_is_not_added_twice() = runBlocking {
        val store = DownloadStore(downloadDatabaseJdbcDriver())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(store, scope, maxConcurrent = 1)
        fun request(format: DownloadFormat, height: Int? = null) =
            DownloadRequest(videoId = "v", title = "t", format = format, requestedHeight = height)
        try {
            // Two taps at once: one download.
            val taps = List(2) { async(Dispatchers.Default) { service.enqueueOnce(request(DownloadFormat.M4A)) } }.awaitAll()
            assertEquals(1, taps.count { it })
            assertEquals(1, store.all().size)
            // Another format, or another picture size, is another file.
            assertTrue(service.enqueueOnce(request(DownloadFormat.MP3)))
            assertTrue(service.enqueueOnce(request(DownloadFormat.VIDEO_MP4, 720)))
            assertTrue(service.enqueueOnce(request(DownloadFormat.VIDEO_MP4, 1080)))
            assertFalse(service.enqueueOnce(request(DownloadFormat.VIDEO_MP4, 720)))
            assertEquals(4, store.all().size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun asking_again_for_a_paused_song_carries_it_on_but_a_finished_or_failed_one_starts_anew() = runBlocking {
        val store = DownloadStore(downloadDatabaseJdbcDriver())
        store.upsert(task("paused", DownloadState.PAUSED))
        store.upsert(task("failed", DownloadState.FAILED))
        store.upsert(task("done", DownloadState.COMPLETED))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val service = service(store, scope, maxConcurrent = 1)
        fun request(id: String) = DownloadRequest(videoId = "v$id", title = id, format = DownloadFormat.M4A)
        try {
            assertFalse(service.enqueueOnce(request("paused")))
            withTimeout(5_000) { while (store.get("paused")?.state != DownloadState.PREPARING) delay(20) }
            assertEquals(3, store.all().size)
            assertTrue(service.enqueueOnce(request("failed")))
            assertTrue(service.enqueueOnce(request("done")))
            assertEquals(5, store.all().size)
        } finally {
            scope.cancel()
        }
    }
}

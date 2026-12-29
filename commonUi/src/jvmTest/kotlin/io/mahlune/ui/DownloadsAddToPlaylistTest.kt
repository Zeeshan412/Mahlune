package io.mahlune.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import io.mahlune.download.DownloadFormat
import io.mahlune.download.DownloadScratch
import io.mahlune.download.DownloadService
import io.mahlune.download.DownloadState
import io.mahlune.download.DownloadStorage
import io.mahlune.download.DownloadStore
import io.mahlune.download.DownloadTask
import io.mahlune.download.SabrSpecResolver
import io.mahlune.download.downloadDatabaseJdbcDriver
import io.mahlune.dynamicengine.DynamicEngineManager
import io.mahlune.dynamicengine.embeddedEngineJsSource
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.mediaStoreJdbcDriver
import io.mahlune.mediastore.model.BucketDraft
import io.mahlune.mediastore.model.MediaItemDraft
import io.mahlune.settings.InMemorySettingsStore
import kmpcommon.uri.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A completed download's "Reveal in Library" opens the file's actual folder — not the Library root. The
 * download location is a *nested* folder (Music > Downloads), so landing on root would show the "Music"
 * folder row, not the song; seeing the song proves we walked into the right folder.
 */
@OptIn(ExperimentalTestApi::class)
class DownloadsAddToPlaylistTest {

    private object NoopStorage : DownloadStorage {
        override fun scratch(taskId: String, name: String): DownloadScratch = throw UnsupportedOperationException()
        override fun deleteScratch(taskId: String) = Unit
        override suspend fun publish(scratch: DownloadScratch, fileName: String, destinationFolder: String): String =
            throw UnsupportedOperationException()
    }

    @Test
    fun select_all_adds_every_finished_song_to_a_playlist() {
        Locale.setDefault(Locale.ENGLISH)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engines = DynamicEngineManager(CannedHttp { _, _ -> throw UnsupportedOperationException() }, appVersion = 1, jsSource = embeddedEngineJsSource())
        runBlocking { engines.start() }

        val store = BetterMediaStore.create(mediaStoreJdbcDriver(":memory:"))
        runBlocking {
            val music = store.upsertBucket(BucketDraft(Uri.parse("file:///Music"), "Music"))
            val downloads = store.upsertBucket(
                BucketDraft(Uri.parse("file:///Music/Downloads"), "Downloads", parentId = music.id),
            )
            for (n in 1..2) {
                store.upsertItem(
                    downloads.id,
                    MediaItemDraft(
                        uri = Uri.parse("file:///Music/Downloads/song$n.m4a"), title = "Song$n", mimeType = "audio/mp4",
                        fileSize = 10, lastModified = 1L, youtubeVid = "vid$n",
                    ),
                )
            }
            store.createPlaylist("Gym")
        }

        // Deliberately no download location set: reveal must resolve the folder from the task's persisted
        // fileUri, not any current setting.
        val settings = InMemorySettingsStore()

        val downloadStore = DownloadStore(downloadDatabaseJdbcDriver())
        runBlocking {
            for (n in 1..2) {
                downloadStore.upsert(
                    DownloadTask(
                        id = "t$n", videoId = "vid$n", title = "Song$n", artist = null, thumbnailUrl = null,
                        format = DownloadFormat.M4A, requestedHeight = null, state = DownloadState.COMPLETED,
                        downloadedBytes = 10, totalBytes = 10, fileUri = "file:///Music/Downloads/song$n.m4a", errorMessage = null,
                        createdAt = 1L, updatedAt = 1L,
                    ),
                )
            }
        }
        val downloads = DownloadService(
            store = downloadStore,
            scope = scope,
            now = { 0L },
            resolver = SabrSpecResolver { throw UnsupportedOperationException() },
            client = CannedHttp { _, _ -> throw UnsupportedOperationException() },
            userAgent = "test",
            ffmpeg = null,
            storage = NoopStorage,
            downloadFolder = { "file:///tmp/dl" },
        )

        val graph = AppGraph(
            engines = engines,
            player = StubPlayer(),
            playerSurface = {},
            mediaStore = store,
            settings = settings,
            downloads = downloads,
        )
        try {
            runComposeUiTest {
                setContent { App(graph, mutableStateOf(AppSection.Downloads)) }

                waitUntilAtLeastOneExists(hasText("Song1"), 20_000)
                onNodeWithText("Song1").performTouchInput { longClick() }
                waitUntilAtLeastOneExists(hasText("1 selected"), 5_000)
                onNodeWithActionLabel("Select all").performClick()
                waitUntilAtLeastOneExists(hasText("2 selected"), 5_000)
                waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithActionLabel("Add to playlist").assertExists() }.isSuccess }
                onNodeWithActionLabel("Add to playlist").performClick()
                waitUntilAtLeastOneExists(hasText("Gym"), 5_000)
                onNodeWithText("Gym").performClick()
                waitUntilAtLeastOneExists(hasText("Added to Gym"), 5_000)
                // The selection is over.
                onNodeWithText("2 selected").assertDoesNotExist()
            }
            val gym = runBlocking { store.playlists().single { it.name == "Gym" } }
            assertEquals(setOf("vid1", "vid2"), runBlocking { store.playlistItems(gym.id) }.map { it.code }.toSet())
        } finally {
            runBlocking { engines.close() }
            scope.cancel()
        }
    }
}

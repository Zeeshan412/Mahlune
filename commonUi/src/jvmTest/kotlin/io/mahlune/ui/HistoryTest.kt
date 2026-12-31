package io.mahlune.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.mahlune.dynamicengine.DynamicEngineManager
import io.mahlune.dynamicengine.embeddedEngineJsSource
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.mediaStoreJdbcDriver
import io.mahlune.mediastore.model.MediaItemDraft
import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.QueueState
import io.mahlune.settings.InMemorySettingsStore
import io.mahlune.ui.playhistory.PlayHistorySchema
import io.mahlune.ui.playhistory.PlayHistoryStore
import io.mahlune.ui.playhistory.PlayLogStore
import io.mahlune.ui.playhistory.PlayedSong
import io.mahlune.ui.playhistory.playHistoryJdbcDriver
import kmpcommon.uri.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Home page's History tab. */
@OptIn(ExperimentalTestApi::class)
class HistoryTest {
    private fun video(id: String, title: String = id) =
        PlayableItem.YtMedia(id, title, artist = "Artist $id", durationMs = 200_000L)

    private fun noon(daysAgo: Long) =
        LocalDate.now().minusDays(daysAgo).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun <T> withFile(block: suspend (File) -> T): T = runBlocking {
        val file = File.createTempFile("history", ".db").apply { delete() }
        try {
            block(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun a_song_shows_once_a_day_newest_first() = withFile { file ->
        var now = noon(1)
        val log = PlayLogStore(playHistoryJdbcDriver(file.absolutePath), keep = 3) { now }
        log.add(video("a"))
        now = noon(0)
        log.add(video("a"))
        log.add(video("b").also { now += 1_000 })
        now += 1_000
        log.add(video("a"))
        val songs = log.songs()
        assertEquals(listOf("a", "b", "a"), songs.map { it.item.videoId })
        assertEquals("Artist a", (songs.first().item as PlayableItem.YtMedia).artist)

        now += 1_000
        log.add(video("c"))
        assertEquals(listOf("c", "a", "b"), log.songs().map { it.item.videoId }, "only the newest are kept")
        log.remove(log.songs().first().id)
        assertEquals(listOf("a", "b"), log.songs().map { it.item.videoId })
        log.clear()
        assertTrue(log.songs().isEmpty())
    }

    @Test
    fun an_update_starts_with_what_was_already_played() = withFile { file ->
        val driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
        PlayHistorySchema.create(driver)
        driver.execute(null, "DROP TABLE play_log", 0)
        driver.execute(null, "INSERT INTO yt_play_history(video_id, watch_time, tracked_at) VALUES ('v', 60000, 5000)", 0)
        driver.execute(null, "INSERT INTO yt_video_metadata(video_id, title, artist, last_updated) VALUES ('v', 'Old song', 'Someone', 5000)", 0)
        PlayHistorySchema.migrate(driver, 6, 7)
        val song = PlayLogStore(driver).songs().single()
        assertEquals("Old song", song.item.displayTitle)
        assertEquals(5_000L, song.playedAt)
        driver.close()
    }

    @Test
    fun a_download_plays_its_file_and_streams_once_deleted() = runBlocking {
        fun played(id: Long, uri: String, mediaId: Long?, videoId: String?, title: String) =
            PlayedSong(id, PlayableItem.LocalMedia(uri = uri, mediaId = mediaId, title = title, videoId = videoId), 0L)
        val library = BetterMediaStore.create(mediaStoreJdbcDriver(":memory:")).upsertItem(
            null,
            MediaItemDraft(
                uri = Uri.parse("file:///new/one.m4a"), title = "One", mimeType = "audio/mp4",
                fileSize = 10, lastModified = 1L, youtubeVid = "vid1",
            ),
        )
        val rows = historyRows(
            listOf(
                played(1, "file:///old/one.m4a", library.id, "vid1", "One"),
                played(2, "file:///gone.m4a", library.id, "vid2", "Gone"),
                played(3, "file:///own.mp3", 9, null, "Own"),
                PlayedSong(4, video("s"), 0L),
            ),
            listOf(library),
        )
        assertEquals("file:///new/one.m4a", assertIs<PlayableItem.LocalMedia>(rows[0].play).uri)
        assertEquals("vid2", assertIs<PlayableItem.YtMedia>(rows[1].play).videoId, "a reused library id is another song")
        assertNull(rows[2].local)
        assertEquals("s", rows[3].feedItem?.id)
    }

    @Test
    fun a_song_counts_after_a_few_seconds_and_not_when_skipped() = withFile { file ->
        val store = PlayHistoryStore(playHistoryJdbcDriver(file.absolutePath))
        val engines = engines()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val player = StubPlayer()
            val graph = AppGraph(settings = InMemorySettingsStore(), engines = engines, player = player, playerSurface = {}, playHistory = store)
            PlaybackCoordinator(graph, scope)
            (player.status as MutableStateFlow<PlaybackStatus>).value = PlaybackStatus(PlaybackState.Prepared(true, buffering = false, ended = false))
            player.queueState.value = QueueState(listOf(video("skipped"), video("heard")), 0)
            delay(1_500)
            player.queueState.value = player.queueState.value.copy(currentIndex = 1)
            delay(3_000)
            assertTrue(store.playLog.songs().isEmpty())
            delay(3_000)
            assertEquals(listOf("heard"), store.playLog.songs().map { it.item.videoId })
        } finally {
            scope.cancel()
            engines.close()
        }
    }

    @Test
    fun the_home_page_has_a_history_tab_that_plays_and_clears() = withFile { file ->
        Locale.setDefault(Locale.ENGLISH)
        val store = PlayHistoryStore(playHistoryJdbcDriver(file.absolutePath))
        store.playLog.add(video("a", "First song"))
        store.playLog.add(video("b", "Second song"))
        val engines = engines()
        try {
            runComposeUiTest {
                val player = StubPlayer()
                val graph = AppGraph(settings = InMemorySettingsStore(), engines = engines, player = player, playerSurface = {}, playHistory = store)
                setContent { App(graph, mutableStateOf(AppSection.YtMusic)) }
                waitUntilAtLeastOneExists(hasText("History"), 10_000)
                onAllNodesWithText("History").onFirst().performClick()
                waitUntilAtLeastOneExists(hasText("Today"), 10_000)
                onNodeWithText("First song", substring = true).performClick()
                waitUntil(timeoutMillis = 5_000) { player.lastQueue != null }
                assertEquals(listOf("b", "a"), player.lastQueue!!.map { it.videoId })
                assertEquals(1, player.lastPlayIndex)

                onNodeWithText("Clear history").performClick()
                waitUntilAtLeastOneExists(hasText("Clear history?"), 5_000)
                onNodeWithText("Clear").performClick()
                waitUntilAtLeastOneExists(hasText("The songs you play will show up here."), 5_000)
            }
        } finally {
            engines.close()
        }
    }

    private suspend fun engines(): DynamicEngineManager {
        val client = CannedHttp { request, _ ->
            val url = request.url.toString()
            if (request.method == "GET" && url.contains("www.youtube.com") && !url.contains("youtubei")) {
                textResponse(request, HOMEPAGE_FIXTURE, "text/html")
            } else {
                textResponse(request, "{}", "application/json")
            }
        }
        return DynamicEngineManager(client, appVersion = 1, jsSource = embeddedEngineJsSource()).also { it.start() }
    }
}

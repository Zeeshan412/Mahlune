package io.mahlune.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.mediaStoreJdbcDriver
import io.mahlune.mediastore.model.BucketDraft
import io.mahlune.mediastore.model.MediaItemDraft
import io.mahlune.mediastore.model.Playlist
import kmpcommon.uri.Uri
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class DownloadPlaylistPickerTest {
    private val store = BetterMediaStore.create(mediaStoreJdbcDriver(":memory:"))
    private var target by mutableStateOf<Playlist?>(null)

    @Test
    fun picks_an_offline_playlist_or_none_or_makes_one() {
        Locale.setDefault(Locale.ENGLISH)
        runBlocking { store.createPlaylist("Gym") }
        runComposeUiTest {
            setContent {
                Column {
                    Text("chosen: ${target?.name}")
                    ChoiceMenuItems(downloadPlaylistChoices(store, target, newName = "") { target = it }) {}
                }
            }
            waitUntilAtLeastOneExists(hasText("Gym"), 5_000)
            onNodeWithText("Gym").performClick()
            waitUntilAtLeastOneExists(hasText("chosen: Gym"), 5_000)
            onNodeWithText("None").performClick()
            waitUntilAtLeastOneExists(hasText("chosen: null"), 5_000)
            onNodeWithText("+ Create").performClick()
            waitUntilAtLeastOneExists(hasSetTextAction(), 5_000)
            onNode(hasSetTextAction()).performTextInput("Road trip")
            onNodeWithText("Create").performClick()
            waitUntilAtLeastOneExists(hasText("chosen: Road trip"), 5_000)
        }
        assertEquals(setOf("Gym", "Road trip"), runBlocking { store.playlists() }.map { it.name }.toSet())
    }

    @Test
    fun adding_a_song_again_says_so_and_adds_nothing() = runBlocking {
        Locale.setDefault(Locale.ENGLISH)
        val gym = store.createPlaylist("Gym")
        assertEquals("Added to Gym", store.addTelling(gym, listOf("a")))
        assertEquals("Already in Gym", store.addTelling(gym, listOf("a")))
        assertEquals("Added to Gym", store.addTelling(gym, listOf("a", "b")))
        assertEquals(listOf("a", "b"), store.playlistItems(gym.id).map { it.code })
    }

    @Test
    fun a_song_shows_up_in_its_playlist_once_its_file_has_landed() = runBlocking {
        val playlist = store.createPlaylist("Gym")
        store.addCodesToPlaylist(playlist.id, listOf("dQw4w9WgXcQ"))
        assertEquals(emptyList<String?>(), store.playlistItemDetails(playlist.id).map { it.mediaItem.title })
        val folder = store.upsertBucket(BucketDraft(Uri.parse("file:///Downloads"), "Downloads"))
        store.upsertItem(
            folder.id,
            MediaItemDraft(
                uri = Uri.parse("file:///Downloads/song.m4a"), title = "Song", mimeType = "audio/mp4",
                fileSize = 10, lastModified = 1L, youtubeVid = "dQw4w9WgXcQ",
            ),
        )
        assertEquals(listOf("Song"), store.playlistItemDetails(playlist.id).map { it.mediaItem.title })
    }
}

package io.mahlune.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import io.mahlune.download.DownloadFormat
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.mediaStoreJdbcDriver
import io.mahlune.mediastore.model.MediaItemDraft
import kmpcommon.uri.Uri
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class RedownloadDialogTest {
    private val store = BetterMediaStore.create(mediaStoreJdbcDriver(":memory:"))
    private var played: String? = null
    private var confirmed = 0

    private fun hold(uri: String, mimeType: String) = runBlocking {
        store.upsertItem(
            null,
            MediaItemDraft(
                uri = Uri.parse(uri), title = "Song", mimeType = mimeType,
                fileSize = 10, lastModified = 1L, youtubeVid = "vid",
            ),
        )
    }

    private fun ask(format: DownloadFormat, check: ComposeUiTest.() -> Unit) {
        Locale.setDefault(Locale.ENGLISH)
        runComposeUiTest {
            setContent {
                RedownloadDialog(store, "vid", "Song", format, { played = it.uri.toString() }, { confirmed++ }, {})
            }
            check()
        }
    }

    @Test
    fun the_same_format_offers_to_play_it() {
        hold("file:///Downloads/Song.m4a", "audio/mp4")
        ask(DownloadFormat.M4A) {
            waitUntilAtLeastOneExists(hasText("You already have “Song” in M4A."), 5_000)
            onNodeWithText("Play").performClick()
            onNodeWithText("Download again").performClick()
        }
        assertEquals("file:///Downloads/Song.m4a", played)
        assertEquals(1, confirmed)
    }

    @Test
    fun another_format_offers_to_add_it() {
        hold("file:///Downloads/Song.m4a", "audio/mp4")
        // A content uri without a file name: the MIME type tells.
        hold("content://media/external/audio/7", "audio/ogg")
        ask(DownloadFormat.MP3) {
            waitUntilAtLeastOneExists(hasText("You have “Song” in M4A, Opus. Download it in MP3 too?"), 5_000)
            onNodeWithText("Play").assertDoesNotExist()
            onNodeWithText("Download MP3").performClick()
        }
        assertEquals(1, confirmed)
    }

    @Test
    fun a_file_of_an_unknown_kind_is_still_asked_about() {
        hold("file:///Downloads/Song.flac", "audio/flac")
        ask(DownloadFormat.M4A) {
            waitUntilAtLeastOneExists(hasText("“Song” is already in your Library. Download it again as a new file?"), 5_000)
            onNodeWithText("Download again").performClick()
        }
        assertEquals(1, confirmed)
    }
}

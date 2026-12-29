package io.mahlune.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.test.waitUntilDoesNotExist
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class AppMessagesTest {
    @Test
    fun a_download_message_opens_downloads_and_goes_away() = runComposeUiTest {
        val state = SnackbarHostState()
        var opened = 0
        lateinit var scope: CoroutineScope
        setContent {
            scope = androidx.compose.runtime.rememberCoroutineScope()
            Box(Modifier.fillMaxSize()) { AppMessageHost(state, Modifier.align(Alignment.TopCenter)) }
        }
        scope.launch { state.showSnackbar(AppMessage("Added to downloads", onTap = { opened++ })) }
        waitUntilAtLeastOneExists(hasText("Added to downloads"), 5_000)
        onNodeWithText("Added to downloads").performClick()
        waitUntilDoesNotExist(hasText("Added to downloads"), 5_000)
        assertEquals(1, opened)
    }

    @Test
    fun a_message_leaves_by_itself() = runComposeUiTest {
        val state = SnackbarHostState()
        lateinit var scope: CoroutineScope
        setContent {
            scope = androidx.compose.runtime.rememberCoroutineScope()
            Box(Modifier.fillMaxSize()) { AppMessageHost(state, Modifier.align(Alignment.TopCenter)) }
        }
        scope.launch { state.showSnackbar(AppMessage("Already in Gym")) }
        waitUntilAtLeastOneExists(hasText("Already in Gym"), 5_000)
        waitUntilDoesNotExist(hasText("Already in Gym"), 6_000)
    }

    @Test
    fun messages_are_brief_but_long_ones_can_be_read() {
        assertEquals(2_620L, messageMillis("Added to downloads"))
        assertTrue(messageMillis("x".repeat(300)) <= 5_000L)
    }
}

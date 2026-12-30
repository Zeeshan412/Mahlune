package io.mahlune.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.mahlune.dynamicengine.yt.YtAccountInfo
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class SideBarAccountTest {
    private var signIns = 0

    private fun drawer(youTube: YouTubeAccountUi?, check: ComposeUiTest.() -> Unit) {
        Locale.setDefault(Locale.ENGLISH)
        runComposeUiTest {
            setContent {
                MahluneTheme { AppDrawer(AppSection.Discover, appVersion = null, onSelect = {}, youTube = youTube, onSignIn = { signIns++ }) }
            }
            check()
        }
    }

    @Test
    fun showsWhoIsSignedIn() = drawer(YouTubeAccountUi(ready = true, signedIn = true, YtAccountInfo(true, "Nadia", "nadia@test.dev"))) {
        onNodeWithText("Nadia").assertExists()
        onNodeWithText("nadia@test.dev").assertExists()
        onNodeWithText("Sign in with YouTube").assertDoesNotExist()
    }

    @Test
    fun offlineAnAccountIsNotAskedToSignInAgain() = drawer(YouTubeAccountUi(ready = true, signedIn = true, account = null)) {
        onNodeWithText("YouTube account").assertExists()
        onNodeWithText("Sign in with YouTube").assertDoesNotExist()
    }

    @Test
    fun signedOutOffersToSignIn() {
        drawer(YouTubeAccountUi(ready = true, signedIn = false, account = null)) { onNodeWithText("Sign in with YouTube").performClick() }
        assertEquals(1, signIns)
    }

    @Test
    fun aGuestHasNoAccount() = drawer(null) { onNodeWithText("Sign in with YouTube").assertDoesNotExist() }
}

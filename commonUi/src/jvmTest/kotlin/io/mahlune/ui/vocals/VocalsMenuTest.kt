package io.mahlune.ui.vocals

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.mahlune.dynamicengine.DynamicEngineManager
import io.mahlune.dynamicengine.embeddedEngineJsSource
import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackConfig
import io.mahlune.player.QueueState
import io.mahlune.settings.InMemorySettingsStore
import io.mahlune.ui.AppGraph
import io.mahlune.ui.CannedHttp
import io.mahlune.ui.NowPlayingScreen
import io.mahlune.ui.PlaybackCoordinator
import io.mahlune.ui.StubPlayer
import io.mahlune.ui.onNodeWithActionLabel
import io.mahlune.ui.textResponse
import kmpcommon.log.Crumb
import kmpcommon.log.CrumbLogger
import kmpcommon.log.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toOkioPath
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The player's button for a saved song, on a phone as narrow as any that splits songs. */
@OptIn(ExperimentalTestApi::class)
class VocalsMenuTest {
    private class Quiet(crumbs: List<Crumb> = emptyList()) : CrumbLogger(crumbs) {
        override fun fork(crumbs: List<Crumb>) = Quiet(crumbs)
        override fun log(level: Logger.Level, message: String, error: Throwable?) = Unit
    }

    private val halfway = CompletableDeferred<Unit>()
    private val engine = object : VocalEngine {
        override val fileType = "m4a"
        override suspend fun prepare(onProgress: (Float) -> Unit) = onProgress(1f)
        override suspend fun split(uri: String, music: Path, vocals: Path, onProgress: (Float) -> Unit) {
            onProgress(0.43f)
            halfway.await()
            FileSystem.SYSTEM.write(music) {}
            FileSystem.SYSTEM.write(vocals) {}
        }
    }

    private fun ComposeUiTest.picture(name: String) {
        val folder = System.getenv("VOCALS_PICTURES") ?: return
        val roots = onAllNodes(isRoot())
        for (i in roots.fetchSemanticsNodes().indices) ImageIO.write(roots[i].captureToImage().toAwtImage(), "png", File(folder, "$name-$i.png"))
    }

    @Test
    fun aSongIsSplitAndItsVocalsTurnedDown() = withPlayer(
        PlayableItem.LocalMedia("file:///m/song.m4a", title = "Let Her Go", artist = "Passenger", videoId = "abcdefghijk"),
    ) { splits, song ->
        val button = onNodeWithActionLabel("Vocals and music")
        val stage = onNodeWithTag("stage").getUnclippedBoundsInRoot()
        picture("player")
        for (label in listOf("Vocals and music", "Up next")) {
            val at = onNodeWithActionLabel(label).getUnclippedBoundsInRoot()
            assertTrue(at.left >= stage.left && at.right <= stage.right && at.right - at.left >= 43.dp, "$label at $at in $stage")
        }
        button.performClick()
        waitForIdle()
        picture("split")
        onNodeWithText("Split vocals").performClick()
        waitUntil(timeoutMillis = 5_000) { splits.states.value[splits.key(song)] == SplitState.Splitting(0.43f) }
        onNodeWithText("Splitting… 43%").assertExists()
        picture("splitting")
        halfway.complete(Unit)
        waitUntil(timeoutMillis = 5_000) { splits.states.value[splits.key(song)] == SplitState.Ready }
        waitForIdle()
        picture("ready")
        onNodeWithText("Music only").performClick()
        waitForIdle()
        fun mix() = splits.mixes.value[splits.key(song)] ?: 0f
        assertEquals(-1f, mix())
        assertTrue(splits.parts(song)!!.musicUri.endsWith("music.m4a"))
        picture("music")
        // Dragged, and heard before the finger is lifted.
        val slider = onNode(hasText("Vocals and music, ", substring = true))
        slider.performTouchInput {
            down(centerLeft)
            moveTo(Offset(width * 0.1f, centerY))
            moveTo(Offset(width * 0.25f, centerY))
        }
        waitForIdle()
        assertEquals(-0.5f, mix(), 0.02f)
        onNodeWithText("Vocals 50%").assertExists()
        picture("half")
        slider.performTouchInput { moveTo(Offset(width * 0.52f, centerY)); up() }
        waitForIdle()
        assertEquals(0f, mix())
        onNodeWithText("Vocals only").performClick()
        waitForIdle()
        assertEquals(1f, mix())
        picture("vocals")
        onNodeWithText("Delete the split").performClick()
        waitUntil(timeoutMillis = 5_000) { splits.key(song) !in splits.states.value }
        assertEquals(null, splits.parts(song))
    }

    private fun withPlayer(song: PlayableItem.LocalMedia, test: ComposeUiTest.(VocalSplits, PlayableItem.LocalMedia) -> Unit) {
        val engines = DynamicEngineManager(
            CannedHttp { request, _ -> textResponse(request, "{}", "application/json") }, appVersion = 1, jsSource = embeddedEngineJsSource(),
        )
        val folder = kotlin.io.path.createTempDirectory("vocals").toOkioPath()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val splits = VocalSplits(engine, folder, FileSystem.SYSTEM, scope, Quiet())
        val player = StubPlayer()
        player.queueState.value = QueueState(items = listOf(song), currentIndex = 0)
        (player.config as MutableStateFlow).value = PlaybackConfig(audioOnly = true)
        try {
            runComposeUiTest {
                setContent {
                    val graph = AppGraph(settings = InMemorySettingsStore(), engines = engines, player = player, vocals = splits, playerSurface = {})
                    val coordinator = PlaybackCoordinator(graph, rememberCoroutineScope())
                    Box(Modifier.requiredSize(375.dp, 812.dp).testTag("stage")) { NowPlayingScreen(graph, coordinator, onClose = {}) }
                }
                waitForIdle()
                test(splits, song)
            }
        } finally {
            scope.cancel()
            FileSystem.SYSTEM.deleteRecursively(folder)
            runBlocking { engines.close() }
        }
    }
}

package io.mahlune.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.mahlune.player.PlaybackState
import io.mahlune.player.Player
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** How far the profile picture has turned: like a record, on while music sounds and still where it stopped. One for the app, so every page shows the same. */
internal class MusicSpin {
    var degrees by mutableFloatStateOf(0f)
}

internal val LocalMusicSpin = staticCompositionLocalOf { MusicSpin() }

/** Turns with [LocalMusicSpin]. Only the drawing follows it: nothing is composed or laid out again. */
@Composable
internal fun Modifier.spinsWithMusic(): Modifier {
    val spin = LocalMusicSpin.current
    return graphicsLayer { rotationZ = spin.degrees }
}

/** The app's [MusicSpin], turning while [player] sounds and the picture is [visible]. */
@Composable
internal fun rememberMusicSpin(player: Player, visible: Boolean): MusicSpin {
    val spin = remember { MusicSpin() }
    val sounds by remember(player) {
        player.status.map { (it.state as? PlaybackState.Prepared)?.run { playWhenReady && !buffering && !ended } == true }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    LaunchedEffect(sounds && visible) {
        // Off where the phone is set to show no animations.
        if (!sounds || !visible || currentCoroutineContext()[MotionDurationScale]?.scaleFactor == 0f) return@LaunchedEffect
        var last = withFrameMillis { it }
        while (true) {
            // So small a picture needs no more steps than this to turn smoothly; every one costs battery.
            delay(STEP_MS)
            withFrameMillis { now ->
                spin.degrees = (spin.degrees + (now - last).coerceAtMost(200) * 360f / TURN_MS) % 360f
                last = now
            }
        }
    }
    return spin
}

private const val TURN_MS = 12_000
private const val STEP_MS = 30L

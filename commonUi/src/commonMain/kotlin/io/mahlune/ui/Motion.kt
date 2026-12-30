package io.mahlune.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

/** iOS's own curve for pages and sheets: quick to leave, long to settle. */
private val PageEasing = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)

/** The move from one page or tab to the next. */
internal fun <T> pageSpec(): TweenSpec<T> = if (phoneShell) tween(380, easing = PageEasing) else tween(SwipeSwitchDurationMs)

/** A phone's sheet, sliding up over the page. */
internal val SheetSpring = spring<Float>(dampingRatio = 1f, stiffness = 260f)

private class PageAt(var section: AppSection, var depth: Int)

/**
 * On a phone, brings each new page in: a page opened over another comes from the end side, the one under it back from
 * the start side, and another section fades in where it is.
 */
@Composable
internal fun Modifier.pageEnter(section: AppSection, depth: Int): Modifier {
    if (!phoneShell) return this
    val at = remember { PageAt(section, depth) }
    val side = remember(section, depth) {
        val side = if (at.section != section) 0 else (depth - at.depth).coerceIn(-1, 1)
        at.section = section
        at.depth = depth
        side
    }
    val first = remember { booleanArrayOf(true) }
    val shown = remember(section, depth) { Animatable(if (first[0]) 1f else 0f).also { first[0] = false } }
    LaunchedEffect(shown) { shown.animateTo(1f, pageSpec()) }
    val mirror = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    return graphicsLayer {
        val left = 1f - shown.value
        alpha = (shown.value * 1.6f).coerceAtMost(1f)
        translationX = left * size.width * 0.3f * side * mirror
        if (side == 0) {
            scaleX = 1f - 0.025f * left
            scaleY = scaleX
        }
    }
}

/** Glass gives a little under the finger and springs back. */
@Composable
internal fun Modifier.glassPress(source: InteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 1.1f else 1f, spring(dampingRatio = 0.5f, stiffness = 500f))
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

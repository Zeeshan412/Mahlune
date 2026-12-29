package io.mahlune.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** The picture behind the glass bars: the screens' own drawing, kept in a layer the bars can draw again. */
@Stable
internal class GlassBackdrop(val layer: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Zero)
}

/** What the glass floats over; null where nothing scrolls behind it, and the bars are plain cards. */
internal val LocalGlassBackdrop = staticCompositionLocalOf<GlassBackdrop?> { null }

@Composable
internal fun rememberGlassBackdrop(): GlassBackdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdrop(layer) }
}

/** Draws the content as usual and keeps it in [backdrop], over [ground]. */
internal fun Modifier.glassSource(backdrop: GlassBackdrop, ground: Color): Modifier =
    onGloballyPositioned { backdrop.origin = it.positionInRoot() }
        .drawWithContent {
            backdrop.layer.record {
                drawRect(ground)
                this@drawWithContent.drawContent()
            }
            drawLayer(backdrop.layer)
        }

/** Painted, not Modifier.shadow: Skia leaves that one with a hard edge under a pane this size. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.glassShadow(radius: Float) {
    val drop = 3.dp.toPx()
    for (step in SHADOW_STEPS downTo 1) {
        val spread = 12.dp.toPx() * step / SHADOW_STEPS
        drawRoundRect(
            Color.Black.copy(alpha = 0.007f),
            topLeft = Offset(-spread, drop - spread),
            size = Size(size.width + 2 * spread, size.height + 2 * spread),
            cornerRadius = CornerRadius(radius + spread),
        )
    }
}

private const val SHADOW_STEPS = 12

/** A floating pane of glass: what is behind it blurred, bent at the edge, tinted, with a lit rim. [dense] for a pane of text. */
@Composable
internal fun Modifier.liquidGlass(corner: Dp, dense: Boolean = false): Modifier {
    val shape = RoundedCornerShape(corner)
    val backdrop = LocalGlassBackdrop.current
    val dark = DesignColors.isDark
    val solid = DesignColors.SurfaceDim
    val tint = if (dark) Color(0xFF242426).copy(alpha = if (dense) 0.62f else 0.52f) else Color.White.copy(alpha = if (dense) 0.7f else 0.6f)
    val pane = rememberGraphicsLayer()
    var origin by remember { mutableStateOf(Offset.Zero) }
    val effect = remember(dense) { GlassEffectCache(dense) }
    return this
        .onGloballyPositioned { origin = it.positionInRoot() }
        .drawBehind {
            val radius = minOf(corner.toPx(), size.minDimension / 2)
            if (!dark) glassShadow(radius)
            if (backdrop == null) {
                drawRoundRect(solid, cornerRadius = CornerRadius(radius))
            } else {
                val shift = backdrop.origin - origin
                pane.record { translate(shift.x, shift.y) { drawLayer(backdrop.layer) } }
                pane.renderEffect = effect.get(size, radius, density)
                pane.setRoundRectOutline(Offset.Zero, size, radius)
                pane.clip = true
                drawLayer(pane)
                drawRoundRect(tint, cornerRadius = CornerRadius(radius))
            }
            glassSheen(radius, dark)
            glassRim(radius, dark)
        }
        .clip(shape)
}

/** The light lying on the glass: a soft gleam over its upper part. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.glassSheen(radius: Float, dark: Boolean) {
    val height = minOf(size.height, 64.dp.toPx())
    val strength = if (dark) 0.13f else 0.4f
    drawRoundRect(
        Brush.verticalGradient(0f to Color.White.copy(alpha = strength), 0.55f to Color.White.copy(alpha = strength * 0.2f), 1f to Color.Transparent, endY = height),
        cornerRadius = CornerRadius(radius),
    )
}

/** The rim alone, for a small pane with nothing behind it. */
internal fun Modifier.glassEdge(dark: Boolean): Modifier = drawWithContent {
    drawContent()
    glassRim(size.minDimension / 2, dark, 0.5f)
}

/** The light the edge catches: bright at the top, faint at the sides, a little back at the bottom. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.glassRim(radius: Float, dark: Boolean, share: Float = 1f) {
    val line = 1.dp.toPx()
    val strength = (if (dark) 0.46f else 1f) * share
    drawRoundRect(
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = strength),
            0.45f to Color.White.copy(alpha = strength * 0.22f),
            1f to Color.White.copy(alpha = strength * 0.5f),
        ),
        topLeft = Offset(line / 2, line / 2),
        size = Size(size.width - line, size.height - line),
        cornerRadius = CornerRadius(radius - line / 2),
        style = Stroke(line),
    )
}

/** One pane's effect, built again only when the pane changes size. */
private class GlassEffectCache(private val dense: Boolean) {
    private var key: Triple<Size, Float, Float>? = null
    private var effect: RenderEffect? = null

    fun get(size: Size, radius: Float, density: Float): RenderEffect? {
        val next = Triple(size, radius, density)
        if (next != key) {
            key = next
            // A big pane of text hides the lens anyway: blurring alone keeps its slide cheap.
            effect = if (dense) BlurEffect(DENSE_BLUR_DP * density, DENSE_BLUR_DP * density, TileMode.Clamp) else glassEffect(size, radius, density)
        }
        return effect
    }
}

/** Blurs a pane's backdrop and, where the platform runs shaders, bends it at the edge. */
internal expect fun glassEffect(size: Size, radius: Float, density: Float): RenderEffect?

private const val DENSE_BLUR_DP = 18f
internal const val GLASS_BLUR_DP = 9f
internal const val GLASS_EDGE_DP = 20f
internal const val GLASS_BEND_DP = 36f

/** The lens (SkSL): flat in the middle, pulling the picture inward towards the rounded edge. */
internal const val GLASS_SHADER = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform float edge;
uniform float bend;

float outline(float2 p) {
    float2 q = abs(p) - size * 0.5 + radius;
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
}

half4 main(float2 at) {
    float2 p = at - size * 0.5;
    float rim = clamp(1.0 + outline(p) / edge, 0.0, 1.0);
    float2 slope = float2(
        outline(p + float2(1.0, 0.0)) - outline(p - float2(1.0, 0.0)),
        outline(p + float2(0.0, 1.0)) - outline(p - float2(0.0, 1.0)));
    float2 outward = slope / max(length(slope), 0.0001);
    float2 pull = outward * (1.0 - sqrt(1.0 - rim * rim)) * bend;
    half4 mid = content.eval(at - pull);
    half3 color = half3(content.eval(at - pull * 1.08).r, mid.g, content.eval(at - pull * 0.92).b);
    half grey = dot(color, half3(0.2126, 0.7152, 0.0722));
    color = clamp(mix(half3(grey), color, 1.45), 0.0, 1.0);
    return half4(color, 1.0);
}
"""

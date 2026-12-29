package io.mahlune.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.asComposeRenderEffect
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder

private val lens by lazy { RuntimeEffect.makeForShader(GLASS_SHADER) }

internal actual fun glassEffect(size: Size, radius: Float, density: Float): RenderEffect? {
    val blur = ImageFilter.makeBlur(GLASS_BLUR_DP * density, GLASS_BLUR_DP * density, FilterTileMode.CLAMP)
    val shader = RuntimeShaderBuilder(lens).apply {
        uniform("size", size.width, size.height)
        uniform("radius", radius)
        uniform("edge", GLASS_EDGE_DP * density)
        uniform("bend", GLASS_BEND_DP * density)
    }
    return ImageFilter.makeRuntimeShader(shader, "content", blur).asComposeRenderEffect()
}

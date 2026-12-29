package io.mahlune.ui

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.TileMode

internal actual fun glassEffect(size: Size, radius: Float, density: Float): RenderEffect? =
    BlurEffect(GLASS_BLUR_DP * density, GLASS_BLUR_DP * density, TileMode.Clamp)

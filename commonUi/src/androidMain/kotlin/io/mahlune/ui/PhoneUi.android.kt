package io.mahlune.ui

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberSystemVolume(): SystemVolume? = null

@Composable
internal actual fun rememberRoutePicker(): (() -> Unit)? = null

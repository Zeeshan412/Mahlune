package io.mahlune.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.mahlune.imageloader.ImageLoader
import io.mahlune.imageloader.defaultMemoryCacheBudget
import io.mahlune.imageloader.networkFetcher
import io.mahlune.ui.CatalogueScreen
import io.mahlune.ui.LocalImageLoader
import io.mahlune.ui.MahluneTheme
import kmphttp.KmpHttpClient
import kmphttp.create

/**
 * Standalone UI-component catalogue — `./gradlew :desktopApp:catalogue`. Boots NOTHING but a
 * window and a bare image loader (no engines, no media store), so the design-feedback
 * loop is seconds. Same screen is also inside the app (drawer → "UI catalogue").
 */
fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "Mahlune · UI catalogue",
        state = rememberWindowState(size = DpSize(460.dp, 940.dp)),
    ) {
        val loader = remember {
            ImageLoader(
                fetchers = listOf(networkFetcher(KmpHttpClient.create { })),
                logger = StdoutLogger(),
                memoryCacheBytes = defaultMemoryCacheBudget(),
            )
        }
        MahluneTheme {
            CompositionLocalProvider(LocalImageLoader provides loader) {
                CatalogueScreen()
            }
        }
    }
}

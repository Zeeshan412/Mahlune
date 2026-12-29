package io.mahlune.ios

import io.mahlune.ui.IncomingLinks

/** A mahlune:// url the app was opened with (SwiftUI onOpenURL). */
fun iosOpenUrl(url: String) {
    IncomingLinks.open(url)
}

package io.mahlune.ios

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.popoverPresentationController

/** The system share sheet with [text], over the top view controller. */
internal fun iosShareText(text: String) = iosShare(text)

/** The system share sheet with the file at [path]. */
internal fun iosShareFile(path: String) = iosShare(NSURL.fileURLWithPath(path))

@OptIn(ExperimentalForeignApi::class)
private fun iosShare(thing: Any) {
    val host = topViewController() ?: return
    val sheet = UIActivityViewController(activityItems = listOf(thing), applicationActivities = null)
    // iPad presents the sheet as a popover, which must be anchored or UIKit throws.
    sheet.popoverPresentationController?.let { popover ->
        val view = host.view
        popover.sourceView = view
        view.bounds.useContents { popover.sourceRect = CGRectMake(size.width / 2, size.height / 2, 0.0, 0.0) }
        popover.permittedArrowDirections = 0u
    }
    host.presentViewController(sheet, animated = true, completion = null)
}

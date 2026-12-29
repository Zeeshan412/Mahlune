package io.mahlune.ios

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import kotlin.coroutines.resume

/** Opens [url] in the app that owns it; false when no installed app does. */
internal suspend fun iosOpenInOtherApp(url: String): Boolean = withContext(Dispatchers.Main) {
    val target = NSURL.URLWithString(url) ?: return@withContext false
    suspendCancellableCoroutine { done ->
        UIApplication.sharedApplication.openURL(target, emptyMap<Any?, Any>()) { opened -> if (done.isActive) done.resume(opened) }
    }
}

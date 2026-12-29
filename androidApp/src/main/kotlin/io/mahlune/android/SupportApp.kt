package io.mahlune.android

import android.content.Context
import android.content.pm.PackageManager

/**
 * The "Support Development" app, sold on Google Play: having it installed is Mahlune's legacy premium. Nothing is
 * verified — installed is enough.
 */
internal object SupportApp {
    const val PACKAGE = "com.kdev.mahlune.support"

    fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }
}

package io.mahlune.ui

import io.mahlune.settings.AppSettings
import io.mahlune.settings.SettingsStore
import io.mahlune.settings.flow

/** The user's chosen download-location folder uri (`file://` on desktop, SAF `content://` on Android), or
 *  null when unset — the headless download service's `downloadFolder` provider. */
fun SettingsStore.downloadLocationFolder(): String? =
    flow(AppSettings.downloadLocation).value.takeIf { it.isNotBlank() }

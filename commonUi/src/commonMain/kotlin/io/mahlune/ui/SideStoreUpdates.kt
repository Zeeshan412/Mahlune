package io.mahlune.ui

import io.mahlune.ui.strings.StringResource
import kmpcommon.io.buffer
import kmpcommon.log.Logger
import kmphttp.HttpStatusException
import kmphttp.KmpHttpClient
import kmphttp.RequestBuilder
import kmphttp.asyncSource
import kmphttp.json.JsonReader
import kmphttp.toHttpUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okio.use
import projectcommon.json.objects
import projectcommon.json.string
import projectcommon.json.stringOrNull

/** A release as the SideStore source of this app lists it. */
data class SideStoreRelease(val versionCode: Int, val versionName: String, val notes: String, val ipaUrl: String, val page: String)

/**
 * The newest release in a SideStore source, or null when it lists none. [releases] is the
 * repository's releases url: an ipa from anywhere else is refused, so a changed source cannot send
 * the user to install a stranger's app.
 */
fun newestSideStoreRelease(source: JsonObject, releases: String): SideStoreRelease? =
    source.objects("apps").firstOrNull()?.objects("versions").orEmpty()
        .map {
            val ipa = it.string("downloadURL")
            require(ipa.startsWith("$releases/download/")) { "the ipa is not from $releases: $ipa" }
            SideStoreRelease(
                versionCode = it.string("buildVersion").toInt(),
                versionName = it.string("version"),
                notes = it.stringOrNull("localizedDescription").orEmpty(),
                ipaUrl = ipa,
                page = "$releases/tag/" + ipa.removePrefix("$releases/download/").substringBefore('/'),
            )
        }
        .maxByOrNull { it.versionCode }

/** The link that has SideStore download [ipaUrl] and install it over the copy it installed before. */
fun sideStoreInstallLink(ipaUrl: String): String = "sidestore://install?url=" + buildString {
    for (byte in ipaUrl.encodeToByteArray()) {
        val c = byte.toInt().toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") append(c)
        else append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
    }
}

/**
 * Updates of a sideloaded iPhone app. iOS lets no app replace itself, so this only finds the newest
 * release of [repository] ("owner/name") and hands its ipa to SideStore, which downloads, signs and
 * installs it. The release is ready to install as soon as it is found: SideStore does the download.
 */
class SideStoreUpdates(
    private val client: KmpHttpClient,
    repository: String,
    private val installedVersionCode: Int,
    private val scope: CoroutineScope,
    /** Opens a url in the app that owns it; false when no app does. */
    private val openUrl: suspend (String) -> Boolean,
    private val logger: Logger?,
    /** False where SideStore does not exist (Android): an update is a download from the release's page. */
    private val sideStore: Boolean = true,
) : AppUpdates {
    private val releases = "https://github.com/$repository/releases"
    private var newest: SideStoreRelease? = null

    private val _status = MutableStateFlow<AppUpdateStatus>(AppUpdateStatus.None)
    override val status: StateFlow<AppUpdateStatus> = _status
    override val blockedReason: StringResource? get() = null

    init {
        scope.launch { checkNow() }
    }

    override suspend fun checkNow(): UpdateCheck {
        val release = try {
            newestSideStoreRelease(fetchSource(), releases)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logger?.captureError(t, "update check failed")
            return UpdateCheck.Failed
        }
        if (release == null || release.versionCode <= installedVersionCode) return UpdateCheck.UpToDate
        newest = release
        _status.value = AppUpdateStatus.Offered(
            versionCode = release.versionCode,
            versionName = release.versionName,
            notes = release.notes,
            changelogUrl = release.page,
            installInApp = sideStore,
            downloadPage = release.page,
            download = if (sideStore) UpdateDownload.Ready else UpdateDownload.Idle,
        )
        return UpdateCheck.Found
    }

    // Off the caller's thread, and past the HTTP cache: GitHub's "latest" address is reused by every release.
    private suspend fun fetchSource(): JsonObject = withContext(Dispatchers.IO) {
        val request = RequestBuilder().url("$releases/latest/download/source.json".toHttpUrl())
            .header("Cache-Control", "no-cache").get().build()
        client.execute(request).use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code)
            JsonReader(response.body.asyncSource().buffer()).readObject()
        }
    }

    override fun download() = installAndRestart()

    /** Without SideStore on the phone, the release's page opens instead. */
    override fun installAndRestart() {
        val release = newest ?: return
        scope.launch { if (!sideStore || !openUrl(sideStoreInstallLink(release.ipaUrl))) openUrl(release.page) }
    }
}

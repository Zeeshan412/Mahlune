package io.mahlune.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.URLDecoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SideStoreUpdatesTest {
    private val releases = "https://github.com/me/app/releases"

    private fun source(vararg versions: Pair<Int, String>) = Json.parseToJsonElement(
        """{"apps":[{"versions":[${versions.joinToString { (code, url) ->
            """{"version":"4.0.$code","buildVersion":"$code","localizedDescription":"New look","downloadURL":"$url"}"""
        }}]}]}""",
    ).jsonObject

    @Test
    fun offersTheHighestVersion() {
        val found = newestSideStoreRelease(
            source(42 to "$releases/download/ios-4.0.42/a.ipa", 43 to "$releases/download/ios-4.0.43/a.ipa"),
            releases,
        )
        assertEquals(
            SideStoreRelease(43, "4.0.43", "New look", "$releases/download/ios-4.0.43/a.ipa", "$releases/tag/ios-4.0.43"),
            found,
        )
    }

    @Test
    fun refusesAnIpaFromAnotherRepository() {
        assertFailsWith<IllegalArgumentException> {
            newestSideStoreRelease(source(42 to "https://github.com/else/app/releases/download/x/a.ipa"), releases)
        }
    }

    @Test
    fun anEmptySourceOffersNothing() = assertNull(newestSideStoreRelease(source(), releases))

    @Test
    fun theInstallLinkCarriesTheWholeUrl() {
        val ipa = "$releases/download/ios-4.0.43/Mahlune é&x=1.ipa"
        val link = URI(sideStoreInstallLink(ipa))
        assertEquals("sidestore" to "install", link.scheme to link.host)
        assertEquals(ipa, URLDecoder.decode(link.rawQuery.removePrefix("url="), "UTF-8"))
    }

    /** What the updater asked the phone to open, with SideStore installed or not. */
    private fun install(installed: Int, hasSideStore: Boolean): Pair<UpdateCheck, List<String>> = runBlocking {
        val opened = mutableListOf<String>()
        val updates = SideStoreUpdates(
            client = CannedHttp { request, _ ->
                assertEquals("$releases/latest/download/source.json", request.url.toString())
                textResponse(request, source(43 to "$releases/download/ios-4.0.43/a.ipa").toString(), "application/octet-stream")
            },
            repository = "me/app",
            installedVersionCode = installed,
            scope = CoroutineScope(Dispatchers.Unconfined),
            openUrl = { url -> opened += url; hasSideStore || !url.startsWith("sidestore:") },
            logger = null,
        )
        val check = updates.checkNow()
        updates.installAndRestart()
        check to opened
    }

    @Test
    fun aNewerReleaseGoesToSideStore() = assertEquals(
        UpdateCheck.Found to listOf(sideStoreInstallLink("$releases/download/ios-4.0.43/a.ipa")),
        install(installed = 42, hasSideStore = true),
    )

    @Test
    fun withoutSideStoreTheReleasePageOpens() = assertEquals("$releases/tag/ios-4.0.43", install(42, hasSideStore = false).second.last())

    @Test
    fun theInstalledVersionIsNotOffered() = assertEquals(UpdateCheck.UpToDate to emptyList(), install(43, hasSideStore = true))
}

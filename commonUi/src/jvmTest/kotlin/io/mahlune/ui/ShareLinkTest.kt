package io.mahlune.ui

import io.mahlune.dynamicengine.yt.YtFeedItem
import kotlin.test.Test
import kotlin.test.assertEquals

class ShareLinkTest {
    @Test
    fun aSharedLinkLeadsBackToTheSameThing() {
        val channel = "UCuAXFkgsw1L7xaCfnd5JJOw"
        for ((kind, id, address) in listOf(
            Triple(YtFeedItem.KIND_VIDEO, "dQw4w9WgXcQ", "watch?v=dQw4w9WgXcQ"),
            Triple(YtFeedItem.KIND_PLAYLIST, "VLPL123", "playlist?list=PL123"),
            Triple(YtFeedItem.KIND_CHANNEL, channel, "channel/$channel"),
        )) assertEquals("https://www.youtube.com/$address", fromShareLink(youtubeShareLink(kind, id)!!))
    }

    @Test
    fun otherLinksStayAsTheyAre() = assertEquals("https://youtu.be/dQw4w9WgXcQ", fromShareLink("https://youtu.be/dQw4w9WgXcQ"))

    @Test
    fun anInviteSurvivesTheShareLink() {
        val opened = fromShareLink(inviteLink("PL123", "a+b/c=")!!)
        val link = "/playlist?" + opened.substringAfter('?')
        assertEquals("PL123", playlistIdOf(link))
        assertEquals("a+b/c=", inviteTokenOf(link))
    }
}

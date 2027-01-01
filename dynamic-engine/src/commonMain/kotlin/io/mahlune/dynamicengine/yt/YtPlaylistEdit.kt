package io.mahlune.dynamicengine.yt

import io.mahlune.dynamicengine.DynamicEngineManager
import kmpcommon.log.Logger
import kotlinx.coroutines.flow.update

/** One of the signed-in viewer's own playlists, as the add-to-playlist picker lists it. */
data class YtPlaylistTarget(
    val playlistId: String,
    val title: String,
    /** PUBLIC | UNLISTED | PRIVATE; null when YouTube didn't say. */
    val privacy: String?,
    /** The playlist already holds the video the picker was opened for. */
    val containsVideo: Boolean,
) {
    companion object {
        const val PUBLIC = "PUBLIC"
        const val UNLISTED = "UNLISTED"
        const val PRIVATE = "PRIVATE"
    }
}

/** The viewer's playlists [videoId] can be added to (Watch later included). */
suspend fun DynamicEngineManager.playlistTargets(videoId: String, logger: Logger? = null): List<YtPlaylistTarget> =
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/targets",
            log = logger.cmd("playlistTargets", "videoId" to videoId),
            writeFields = { w -> w.name("videoId").value(videoId) },
        ) { readPlaylistTargets(it) }
    }

/** Append [videoId] to the viewer's playlist [playlistId]. */
suspend fun DynamicEngineManager.addToPlaylist(playlistId: String, videoId: String, logger: Logger? = null) {
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/add",
            log = logger.cmd("addToPlaylist", "playlistId" to playlistId, "videoId" to videoId),
            writeFields = { w ->
                w.name("playlistId").value(playlistId)
                w.name("videoId").value(videoId)
            },
        ) { it.skipValue() }
    }
}

/** Remove a video, every copy of it, from the viewer's playlist through its [YtFeedItem.removeToken]. [copies] are the
 *  tokens of its other rows, if any. None of them comes back from [extractPlaylistDetail] afterwards: YouTube can serve
 *  the old list for a while. */
suspend fun DynamicEngineManager.removeFromPlaylist(
    removeToken: String,
    copies: Collection<String> = emptyList(),
    logger: Logger? = null,
) {
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/remove",
            log = logger.cmd("removeFromPlaylist"),
            writeFields = { w -> w.name("token").value(removeToken) },
        ) { it.skipValue() }
    }
    removedFromPlaylists.update { it + removeToken + copies }
}

/** This page without the rows [removed] names by their [YtFeedItem.removeToken]. A song added again gets a new token. */
internal fun YtFeedPage.withoutRemoved(removed: Set<String>): YtFeedPage {
    if (removed.isEmpty() || sections.none { s -> s.items.any { it.removeToken in removed } }) return this
    return copy(sections = sections.map { s -> s.copy(items = s.items.filterNot { it.removeToken in removed }) })
}

/** Create a playlist named [title] ([privacy] one of [YtPlaylistTarget.PUBLIC]…) holding [videoIds];
 *  returns its id. */
suspend fun DynamicEngineManager.createPlaylist(
    title: String,
    privacy: String,
    videoIds: List<String>,
    logger: Logger? = null,
): String = use { engine ->
    engine.jsonCommand(
        "yt/playlist/create",
        log = logger.cmd("createPlaylist", "privacy" to privacy, "videos" to videoIds.size),
        writeFields = { w ->
            w.name("title").value(title)
            w.name("privacy").value(privacy)
            w.name("videoIds").beginArray()
            videoIds.forEach { w.value(it) }
            w.endArray()
        },
    ) { readCreatedPlaylistId(it) }
}

/** What the viewer may do with a playlist. */
data class YtPlaylistAccess(
    /** The viewer made it. */
    val owned: Boolean,
    /** [YtPlaylistTarget.PUBLIC]…; null for someone else's playlist, or when YouTube didn't say. */
    val privacy: String?,
    /** Other people can add songs to it. */
    val shared: Boolean,
)

suspend fun DynamicEngineManager.playlistAccess(playlistId: String, logger: Logger? = null): YtPlaylistAccess =
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/access",
            log = logger.cmd("playlistAccess", "playlistId" to playlistId),
            writeFields = { w -> w.name("playlistId").value(playlistId) },
        ) { readPlaylistAccess(it) }
    }

/** Lets other people add songs to the viewer's [playlistId]; returns the invite's token, for [joinPlaylist]. YouTube
 *  refuses it on a private playlist. */
suspend fun DynamicEngineManager.inviteToPlaylist(playlistId: String, logger: Logger? = null): String = use { engine ->
    engine.jsonCommand(
        "yt/playlist/invite",
        log = logger.cmd("inviteToPlaylist", "playlistId" to playlistId),
        writeFields = { w -> w.name("playlistId").value(playlistId) },
    ) { readInviteToken(it) }
}

/** Joins someone's [playlistId] by an invite's [token]: the viewer can then add songs to it. An ended invite, or having
 *  joined already, fails with [INVITE_REFUSED_CODE]. */
suspend fun DynamicEngineManager.joinPlaylist(playlistId: String, token: String, logger: Logger? = null) {
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/join",
            log = logger.cmd("joinPlaylist", "playlistId" to playlistId),
            writeFields = { w ->
                w.name("playlistId").value(playlistId)
                w.name("token").value(token)
            },
        ) { it.skipValue() }
    }
}

/** Ends every invite to the viewer's [playlistId] and takes everyone else off it. */
suspend fun DynamicEngineManager.closePlaylist(playlistId: String, logger: Logger? = null) {
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/close",
            log = logger.cmd("closePlaylist", "playlistId" to playlistId),
            writeFields = { w -> w.name("playlistId").value(playlistId) },
        ) { it.skipValue() }
    }
}

/** Sets who can open the viewer's [playlistId]: [privacy] is one of [YtPlaylistTarget.PUBLIC]…. */
suspend fun DynamicEngineManager.setPlaylistPrivacy(playlistId: String, privacy: String, logger: Logger? = null) {
    use { engine ->
        engine.jsonCommand(
            "yt/playlist/privacy",
            log = logger.cmd("setPlaylistPrivacy", "playlistId" to playlistId, "privacy" to privacy),
            writeFields = { w ->
                w.name("playlistId").value(playlistId)
                w.name("privacy").value(privacy)
            },
        ) { it.skipValue() }
    }
}

/** The engine's code for an invite YouTube turned down. */
const val INVITE_REFUSED_CODE = "invite_refused"

/** The engine's code for a playlist the viewer can't open: private to someone else, or deleted. */
const val PLAYLIST_PRIVATE_CODE = "playlist_private"

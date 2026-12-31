package io.mahlune.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.mahlune.dynamicengine.yt.YtFeedItem
import io.mahlune.dynamicengine.yt.YtPlaylistAccess
import io.mahlune.dynamicengine.yt.YtPlaylistTarget
import io.mahlune.dynamicengine.yt.closePlaylist
import io.mahlune.dynamicengine.yt.inviteToPlaylist
import io.mahlune.dynamicengine.yt.playlistAccess
import io.mahlune.dynamicengine.yt.setPlaylistPrivacy
import io.mahlune.settings.AppSettings
import io.mahlune.settings.SettingsStore
import io.mahlune.settings.flow
import io.mahlune.settings.put
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.collab_closed
import io.mahlune.ui.resources.collab_explain
import io.mahlune.ui.resources.collab_join
import io.mahlune.ui.resources.collab_join_body
import io.mahlune.ui.resources.collab_join_title
import io.mahlune.ui.resources.collab_send
import io.mahlune.ui.resources.collab_stop
import io.mahlune.ui.resources.collab_title
import io.mahlune.ui.resources.dialog_cancel
import io.mahlune.ui.resources.playlist_make_unlisted
import io.mahlune.ui.resources.playlist_private_body
import io.mahlune.ui.resources.playlist_private_title
import io.mahlune.ui.strings.getString
import io.mahlune.ui.strings.stringResource
import kmpcommon.log.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import projectcommon.error.errorCode

/** The playlist an app link ("/playlist?list=…") opens; null for any other link. */
internal fun playlistIdOf(link: String): String? =
    linkQuery(link, "list")?.takeIf { link.startsWith("/playlist?") }?.removePrefix("VL")

/** The invite to add songs an app link carries. */
internal fun inviteTokenOf(link: String): String? = linkQuery(link, "jct")

private fun linkQuery(link: String, name: String): String? =
    link.substringAfter('?', "").split('&').firstOrNull { it.startsWith("$name=") }
        ?.substringAfter('=')?.let(::percentDecode)?.ifEmpty { null }

internal fun percentDecode(value: String): String {
    val bytes = okio.Buffer()
    var i = 0
    while (i < value.length) {
        val byte = if (value[i] == '%') value.substring(i + 1, minOf(i + 3, value.length)).takeIf { it.length == 2 }?.toIntOrNull(16) else null
        if (byte != null) {
            bytes.writeByte(byte)
            i += 3
        } else {
            bytes.writeUtf8CodePoint(value[i].code)
            i++
        }
    }
    return bytes.readUtf8()
}

/** Playlists a person makes themselves; YouTube's own lists (mixes, albums, Liked) belong to no one. */
internal fun canBeShared(playlistId: String): Boolean = playlistId.startsWith("PL")

/** The link that lets whoever opens it add songs to [playlistId]. */
internal fun inviteLink(playlistId: String, token: String): String? =
    youtubeShareLink(YtFeedItem.KIND_PLAYLIST, playlistId)?.let { "$it&jct=${percentEncode(token)}" }

/** Other people's playlists joined here, id to title: YouTube's own picker may leave them out. */
internal object JoinedPlaylists {
    fun all(settings: SettingsStore): Map<String, String> {
        val saved = settings.flow(AppSettings.joinedPlaylists).value.ifEmpty { return emptyMap() }
        return runCatching {
            Json.parseToJsonElement(saved).jsonObject.mapValues { (it.value as JsonPrimitive).contentOrNull.orEmpty() }
        }.getOrDefault(emptyMap())
    }

    suspend fun add(settings: SettingsStore, playlistId: String, title: String) = save(settings, all(settings) + (playlistId to title))

    suspend fun remove(settings: SettingsStore, playlistId: String) = save(settings, all(settings) - playlistId)

    private suspend fun save(settings: SettingsStore, playlists: Map<String, String>) =
        settings.put(AppSettings.joinedPlaylists, buildJsonObject { playlists.forEach { (id, title) -> put(id, JsonPrimitive(title)) } }.toString())
}

/** What sharing a playlist is waiting on the user for. */
internal sealed interface PlaylistSharePrompt {
    val playlistId: String

    /** The viewer's own playlist is private: its link would open for nobody else. */
    data class Private(override val playlistId: String) : PlaylistSharePrompt

    data class Collaborate(override val playlistId: String) : PlaylistSharePrompt
}

/** Inviting people to a playlist, or making a private one openable before its link goes out. */
@Composable
internal fun PlaylistShareDialog(
    graph: AppGraph,
    prompt: PlaylistSharePrompt,
    /** Hands a finished link to the phone's share sheet, or copies it. */
    onSend: (link: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbar.current
    val log = remember(graph) { graph.logger?.fork("PlaylistShare") }
    val id = prompt.playlistId
    val collaborate = prompt is PlaylistSharePrompt.Collaborate
    var access by remember(prompt) {
        mutableStateOf(if (collaborate) null else YtPlaylistAccess(owned = true, privacy = YtPlaylistTarget.PRIVATE, shared = false))
    }
    var failed by remember(prompt) { mutableStateOf<String?>(null) }
    var busy by remember(prompt) { mutableStateOf(false) }

    fun run(what: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failed = null
        scope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                log?.log(Logger.Level.WARN, "$what failed", error)
                failed = error.errorCode() ?: "E60068"
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(prompt) {
        if (access == null) run("playlist access") { access = graph.engines.playlistAccess(id, log) }
    }

    val known = access
    val private = known?.privacy == YtPlaylistTarget.PRIVATE
    val dismiss = { if (!busy) onDismiss() }
    ElevatedBarDialog(
        title = stringResource(if (collaborate && !private) Res.string.collab_title else Res.string.playlist_private_title),
        onDismiss = dismiss,
        canScrollBackward = false,
        canScrollForward = false,
        buttons = {
            DialogSecondaryButton(stringResource(Res.string.dialog_cancel), enabled = !busy, onClick = dismiss)
            if (known != null && private) {
                TextButton(enabled = !busy, onClick = {
                    run("make unlisted") {
                        graph.engines.setPlaylistPrivacy(id, YtPlaylistTarget.UNLISTED, log)
                        if (collaborate) {
                            access = known.copy(privacy = YtPlaylistTarget.UNLISTED)
                        } else {
                            youtubeShareLink(YtFeedItem.KIND_PLAYLIST, id)?.let(onSend)
                            onDismiss()
                        }
                    }
                }) { Text(stringResource(Res.string.playlist_make_unlisted), color = DesignColors.Accent) }
            } else if (known != null) {
                TextButton(enabled = !busy, onClick = {
                    run("invite") {
                        inviteLink(id, graph.engines.inviteToPlaylist(id, log))?.let(onSend)
                        onDismiss()
                    }
                }) { Text(stringResource(Res.string.collab_send), color = DesignColors.Accent) }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (known != null) {
                Text(
                    stringResource(if (private) Res.string.playlist_private_body else Res.string.collab_explain),
                    style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, color = DesignColors.Ink),
                )
                if (known.shared && !private) {
                    TextButton(enabled = !busy, onClick = {
                        run("stop collaborating") {
                            graph.engines.closePlaylist(id, log)
                            snackbar(getString(Res.string.collab_closed))
                            onDismiss()
                        }
                    }) { Text(stringResource(Res.string.collab_stop), color = DesignColors.InkSecondary) }
                }
            }
            failed?.let { Text(errorMessage(it), style = TextStyle(fontSize = 14.sp, color = DesignColors.InkSecondary)) }
            if (busy) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = DesignColors.Accent, strokeWidth = 2.dp)
                }
            }
        }
    }
}

/** On a playlist opened by an invite: joins it. */
@Composable
internal fun JoinPlaylistCard(joining: Boolean, onJoin: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .background(DesignColors.SettingsCard, RoundedCornerShape(MediaCardCorner))
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.PersonAdd, null, Modifier.size(24.dp), tint = DesignColors.Accent)
        Column(Modifier.weight(1f)) {
            Text(stringResource(Res.string.collab_join_title), style = ListTitleStyle.copy(fontWeight = FontWeight.SemiBold))
            Text(stringResource(Res.string.collab_join_body), style = ListSubStyle)
        }
        if (joining) {
            CircularProgressIndicator(Modifier.padding(end = 8.dp).size(20.dp), color = DesignColors.Accent, strokeWidth = 2.dp)
        } else {
            TextButton(onClick = onJoin) { Text(stringResource(Res.string.collab_join), color = DesignColors.Accent) }
        }
    }
}

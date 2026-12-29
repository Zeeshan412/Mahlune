package io.mahlune.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.model.Playlist
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.playlist_already_in
import io.mahlune.ui.resources.playlist_create_confirm
import io.mahlune.ui.resources.playlist_create_title
import io.mahlune.ui.resources.playlist_target_create
import io.mahlune.ui.resources.playlist_target_none
import io.mahlune.ui.resources.yt_playlist_added
import io.mahlune.ui.strings.getString
import io.mahlune.ui.strings.stringResource

/**
 * The choices of the offline playlist a download joins: none, a new one ([newName] fills in its name), or one of the
 * library's. Hosts the dialog that names the new one. The download adds the video's id to [target]; the song shows up
 * there once its file has landed.
 */
@Composable
internal fun downloadPlaylistChoices(
    store: BetterMediaStore,
    target: Playlist?,
    newName: String,
    onPick: (Playlist?) -> Unit,
): List<Choice> {
    var reload by remember { mutableStateOf(0) }
    var creating by remember { mutableStateOf(false) }
    val playlists by produceState(emptyList<Playlist>(), store, reload) { value = store.playlists() }
    if (creating) {
        PlaylistNameDialog(
            title = stringResource(Res.string.playlist_create_title),
            confirmLabel = stringResource(Res.string.playlist_create_confirm),
            initial = newName,
            existingNames = playlists.map { it.name },
            onDismiss = { creating = false },
            onConfirm = { name ->
                onPick(store.createPlaylist(name))
                reload++
            },
        )
    }
    return listOf(
        Choice(stringResource(Res.string.playlist_target_none), target == null) { onPick(null) },
        Choice(stringResource(Res.string.playlist_target_create), selected = false) { creating = true },
    ) + playlists.map { playlist -> Choice(playlist.name, playlist.id == target?.id) { onPick(playlist) } }
}

/** Adds the songs of [codes] to [playlist], which holds each once, and returns what to tell the listener. */
internal suspend fun BetterMediaStore.addTelling(playlist: Playlist, codes: List<String>): String {
    val before = playlistItems(playlist.id).mapTo(HashSet()) { it.code }
    addCodesToPlaylist(playlist.id, codes)
    return getString(if (before.containsAll(codes)) Res.string.playlist_already_in else Res.string.yt_playlist_added, playlist.name)
}

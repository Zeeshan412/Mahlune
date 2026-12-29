package io.mahlune.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import io.mahlune.download.DownloadFormat
import io.mahlune.mediastore.BetterMediaStore
import io.mahlune.mediastore.model.MediaStoreItem
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.dialog_cancel
import io.mahlune.ui.resources.menu_play
import io.mahlune.ui.resources.playlist_download_all
import io.mahlune.ui.resources.playlist_redownload_message
import io.mahlune.ui.resources.playlist_skip_downloaded
import io.mahlune.ui.resources.redownload_confirm
import io.mahlune.ui.resources.redownload_message
import io.mahlune.ui.resources.redownload_other_confirm
import io.mahlune.ui.resources.redownload_other_format
import io.mahlune.ui.resources.redownload_same_format
import io.mahlune.ui.resources.redownload_title
import io.mahlune.ui.strings.pluralStringResource
import io.mahlune.ui.strings.stringResource
import projectcommon.error.runSuspendCatching

/** The format this file would have been downloaded as: by its extension, else its MIME type (a content
 *  uri may carry no name). Null for a file of any other kind. */
internal fun MediaStoreItem.downloadFormat(): DownloadFormat? {
    val path = uri.toString()
    return DownloadFormat.entries.firstOrNull { path.endsWith(".${it.fileExtension}", ignoreCase = true) }
        ?: DownloadFormat.entries.firstOrNull { it.mimeType() == mimeType }
}

/**
 * Asks before downloading [title] as [format] when the Library already holds [videoId], naming the
 * format it has: the same one offers [onPlay] first, another one offers to add [format]. A confirmed
 * re-download is saved as a new file (`name_1.ext`), never over the old one.
 */
@Composable
internal fun RedownloadDialog(
    store: BetterMediaStore?,
    videoId: String,
    title: String,
    format: DownloadFormat,
    onPlay: (MediaStoreItem) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val loaded by produceState<List<MediaStoreItem>?>(null, store, videoId) {
        value = runSuspendCatching { store?.findItemsByVideoId(videoId) }.getOrNull().orEmpty()
    }
    val copies = loaded ?: return
    val formats = copies.mapNotNull { it.downloadFormat() }.distinct()
    val same = copies.firstOrNull { it.downloadFormat() == format }
    val message = when {
        same != null -> stringResource(Res.string.redownload_same_format, title, format.displayName())
        formats.isEmpty() -> stringResource(Res.string.redownload_message, title)
        else -> stringResource(
            Res.string.redownload_other_format, title, formats.joinToString { it.displayName() }, format.displayName(),
        )
    }
    ConfirmDialog(message, onDismiss) {
        if (same != null) {
            TextButton(onClick = onConfirm) { Text(stringResource(Res.string.redownload_confirm), color = DesignColors.InkSoft) }
            TextButton(onClick = { onPlay(same) }) { Text(stringResource(Res.string.menu_play), color = DesignColors.Accent) }
        } else {
            val label = if (formats.isEmpty()) {
                stringResource(Res.string.redownload_confirm)
            } else {
                stringResource(Res.string.redownload_other_confirm, format.displayName())
            }
            TextButton(onClick = onConfirm) { Text(label, color = DesignColors.Accent) }
        }
    }
}

/** The playlist form: [count] of the picked videos are already downloaded — skip them or take all. */
@Composable
internal fun PlaylistRedownloadDialog(count: Int, onSkip: () -> Unit, onAll: () -> Unit, onDismiss: () -> Unit) {
    ConfirmDialog(pluralStringResource(Res.plurals.playlist_redownload_message, count, count), onDismiss) {
        TextButton(onClick = onAll) { Text(stringResource(Res.string.playlist_download_all), color = DesignColors.InkSoft) }
        TextButton(onClick = onSkip) { Text(stringResource(Res.string.playlist_skip_downloaded), color = DesignColors.Accent) }
    }
}

@Composable
private fun ConfirmDialog(message: String, onDismiss: () -> Unit, actions: @Composable () -> Unit) {
    ElevatedBarDialog(
        title = stringResource(Res.string.redownload_title),
        onDismiss = onDismiss,
        canScrollBackward = false,
        canScrollForward = false,
        buttons = {
            DialogSecondaryButton(stringResource(Res.string.dialog_cancel), onClick = onDismiss)
            actions()
        },
    ) {
        Text(
            message,
            Modifier.fillMaxWidth().padding(horizontal = DesignSpacing.Space24, vertical = DesignSpacing.Space16),
            style = TextStyle(fontSize = 14.sp, color = DesignColors.Ink, lineHeight = 20.sp),
        )
    }
}

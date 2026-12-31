package io.mahlune.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import io.mahlune.dynamicengine.yt.YtFeedItem
import io.mahlune.dynamicengine.yt.YtThumb
import io.mahlune.mediastore.model.MediaStoreItem
import io.mahlune.player.PlayableItem
import io.mahlune.player.formatProgressClock
import io.mahlune.ui.playhistory.PlayedSong
import io.mahlune.ui.resources.Res
import io.mahlune.ui.resources.dialog_cancel
import io.mahlune.ui.resources.cd_remove_from_history
import io.mahlune.ui.resources.history_clear_body
import io.mahlune.ui.resources.history_clear_confirm
import io.mahlune.ui.resources.history_clear_title
import io.mahlune.ui.resources.history_empty
import io.mahlune.ui.resources.search_clear_history
import io.mahlune.ui.resources.ymix_history_today
import io.mahlune.ui.resources.ymix_history_yesterday
import io.mahlune.ui.strings.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.toLocalDateTime
import projectcommon.error.TechnicalException
import projectcommon.log.captureUnlessEnvironmental
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** A song of the History tab: [play] is what a tap plays, [local] its downloaded copy while the Library has one. */
internal class HistoryRow(val played: PlayedSong, val play: PlayableItem, val local: MediaStoreItem?) {
    val feedItem: YtFeedItem? = (play as? PlayableItem.YtMedia)?.let(::feedItemOf) ?: local?.youtubeVid?.let { feedItemOf(play, it) }
}

/**
 * [songs] as they can be played now. A downloaded song plays its file, found again by library id, file or video; one
 * whose download is gone streams instead.
 */
internal fun historyRows(songs: List<PlayedSong>, library: List<MediaStoreItem>): List<HistoryRow> {
    val byId = library.associateBy { it.id }
    val byUri = library.associateBy { it.uri.toString() }
    val byVideo = library.filter { it.youtubeVid != null }.associateBy { it.youtubeVid }
    return songs.map { song ->
        val item = song.item
        if (item !is PlayableItem.LocalMedia) return@map HistoryRow(song, item, null)
        val videoId = item.videoId
        // A library id is reused once its song is gone, so it counts only while it is still the same song.
        val found = byUri[item.uri]
            ?: item.mediaId?.let(byId::get)?.takeIf { if (videoId != null) it.youtubeVid == videoId else it.title == item.title }
            ?: videoId?.let(byVideo::get)
        when {
            found != null -> HistoryRow(song, found.toLocalMedia(), found)
            videoId != null -> HistoryRow(
                song,
                PlayableItem.YtMedia(
                    videoId = videoId,
                    title = item.title,
                    artist = item.artist,
                    thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
                    durationMs = item.durationMs,
                ),
                null,
            )
            else -> HistoryRow(song, item, null)
        }
    }
}

private fun feedItemOf(item: PlayableItem, id: String): YtFeedItem = YtFeedItem(
    kind = YtFeedItem.KIND_VIDEO,
    id = id,
    title = item.displayTitle.orEmpty(),
    subtitleLine1 = (item as? PlayableItem.LocalMedia)?.artist ?: (item as? PlayableItem.YtMedia)?.artist,
    channelTitle = (item as? PlayableItem.LocalMedia)?.artist ?: (item as? PlayableItem.YtMedia)?.artist,
    channelUrl = (item as? PlayableItem.YtMedia)?.channelUrl,
    // Square: the row of a song, not of a video.
    thumbs = listOfNotNull(item.displayThumbnailUrl?.let { YtThumb(it, 1, 1) }),
    duration = (item as? PlayableItem.YtMedia)?.duration ?: item.durationMs?.let { formatProgressClock(it).removePrefix("0") },
    durationMs = item.durationMs,
)

private fun feedItemOf(item: PlayableItem.YtMedia): YtFeedItem = feedItemOf(item, item.videoId)

/** The songs played in this app, newest first under their day, as YouTube's own history shows them. */
@Composable
fun HistoryScreen(graph: AppGraph, coordinator: PlaybackCoordinator) {
    val store = graph.playHistory?.playLog
    if (store == null) {
        EmptyState(stringResource(Res.string.history_empty), onReload = null)
        return
    }
    val log = remember { graph.logger?.fork("history") }
    val scope = rememberCoroutineScope()
    val showSnackbar = LocalSnackbar.current
    var rows by remember { mutableStateOf<List<HistoryRow>?>(null) }
    var errorCode by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    var clearing by remember { mutableStateOf(false) }

    LaunchedEffect(store, reloads) {
        store.changes.onStart { emit(Unit) }.collectLatest {
            try {
                rows = historyRows(store.songs(), graph.mediaStore?.allItems().orEmpty())
                errorCode = null
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                log?.captureUnlessEnvironmental(TechnicalException("E60070", "history failed to load", cause = e))
                errorCode = "E60070"
            }
        }
    }
    actionError?.let { code ->
        val message = errorMessage(code)
        LaunchedEffect(code, message) {
            showSnackbar(message)
            actionError = null
        }
    }

    fun change(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                log?.captureError(TechnicalException("E60071", "history failed to change", cause = e))
                actionError = "E60071"
            }
        }
    }

    val listState = rememberLazyListState()
    TrackScroll { listState.canScrollBackward }
    val code = errorCode
    val list = rows
    when {
        code != null -> ErrorState(code) { reloads++ }
        list == null -> CenteredBox { CircularProgressIndicator() }
        list.isEmpty() -> EmptyState(stringResource(Res.string.history_empty), onReload = null)
        else -> {
            val days = remember(list) { list.groupBy { dayOf(it.played.playedAt) }.toList() }
            LazyColumn(
                modifier = Modifier.fillMaxSize().itemList(),
                state = listState,
                contentPadding = PaddingValues(bottom = DesignSpacing.Space16 + LocalMiniPlayerInset.current),
            ) {
                days.forEachIndexed { index, (day, songs) ->
                    item(key = "day:$day", contentType = "day") {
                        DayHeader(songs.first().played.playedAt, day, onClear = if (index == 0) ({ clearing = true }) else null)
                    }
                    items(songs, key = { it.played.id }, contentType = { "song" }) { row ->
                        FeedListItem(
                            row.feedItem ?: feedItemOf(row.play, row.played.id.toString()),
                            historyActions(row, coordinator) { change { store.remove(row.played.id) } },
                            onClick = { coordinator.playItems(list.map { it.play }, list.indexOf(row)) },
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
            }
        }
    }
    if (clearing) {
        ElevatedBarDialog(
            title = stringResource(Res.string.history_clear_title),
            onDismiss = { clearing = false },
            canScrollBackward = false,
            canScrollForward = false,
            buttons = {
                TextButton(onClick = { clearing = false }) { Text(stringResource(Res.string.dialog_cancel)) }
                TextButton(
                    onClick = {
                        clearing = false
                        change { store.clear() }
                    },
                ) { Text(stringResource(Res.string.history_clear_confirm), color = DesignColors.Accent) }
            },
        ) {
            Text(
                stringResource(Res.string.history_clear_body),
                style = ListSubStyle,
                modifier = Modifier.padding(horizontal = DesignSpacing.Space24, vertical = DesignSpacing.Space16),
            )
        }
    }
}

/** The song's usual menu, the downloaded one's for a downloaded song, with "Remove from history" at its end. */
@Composable
private fun historyActions(row: HistoryRow, coordinator: PlaybackCoordinator, onRemove: () -> Unit): ItemActions {
    val remove = stringResource(Res.string.cd_remove_from_history)
    val local = row.local
    val feedItem = row.feedItem
    val entries = when {
        local != null -> songActions(local, coordinator, onSelect = null).entries
        feedItem != null -> itemActions(feedItem, coordinator).entries
        else -> emptyList()
    }
    return ItemActions(entries + (remove to onRemove))
}

@OptIn(ExperimentalTime::class)
private fun dayOf(epochMs: Long): LocalDate = Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault()).date

@OptIn(ExperimentalTime::class)
@Composable
private fun DayHeader(epochMs: Long, day: LocalDate, onClear: (() -> Unit)?) {
    val today = dayOf(Clock.System.now().toEpochMilliseconds())
    Row(
        Modifier.fillMaxWidth().padding(start = DesignSpacing.Space16, end = DesignSpacing.Space8, top = DesignSpacing.Space16, bottom = DesignSpacing.Space4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            when (day) {
                today -> stringResource(Res.string.ymix_history_today)
                today.minus(1, DateTimeUnit.DAY) -> stringResource(Res.string.ymix_history_yesterday)
                else -> formatShortDate(epochMs)
            },
            style = ListTitleStyle.copy(fontWeight = FontWeight.Bold),
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (onClear != null) {
            TextButton(onClick = onClear) { Text(stringResource(Res.string.search_clear_history), color = DesignColors.Accent) }
        }
    }
}

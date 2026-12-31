package io.mahlune.ui.playhistory

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import io.mahlune.player.PlayableItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** One song in the History tab, last played at [playedAt] (epoch millis) on that day. */
data class PlayedSong(val id: Long, val item: PlayableItem, val playedAt: Long)

/**
 * What was played, newest first, as YouTube's own history lists it: a song played again the same day moves up instead
 * of showing twice. Kept to the [keep] newest. Shares the play-history database.
 */
@OptIn(ExperimentalTime::class)
class PlayLogStore(
    private val driver: SqlDriver,
    private val keep: Int = KEEP,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    private val io = playHistoryDispatcher()

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val changes: Flow<Unit> = _changes.asSharedFlow()

    suspend fun add(item: PlayableItem) {
        val local = item as? PlayableItem.LocalMedia
        val video = item as? PlayableItem.YtMedia
        val song = item.videoId ?: local?.uri ?: return
        val at = now()
        withContext(io) {
            driver.execute(null, "DELETE FROM play_log WHERE song = ? AND played_at >= ?", 2) {
                bindString(0, song)
                bindLong(1, startOfDay(at))
            }
            driver.execute(
                null,
                """
                INSERT INTO play_log(
                    song, played_at, video_id, uri, media_id, title, artist, album, thumbnail_url, duration, duration_ms, channel_url
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
                12,
            ) {
                bindString(0, song)
                bindLong(1, at)
                bindString(2, item.videoId)
                bindString(3, local?.uri)
                bindLong(4, local?.mediaId)
                bindString(5, item.displayTitle)
                bindString(6, local?.artist ?: video?.artist)
                bindString(7, local?.album)
                bindString(8, item.displayThumbnailUrl)
                bindString(9, video?.duration)
                bindLong(10, item.durationMs)
                bindString(11, video?.channelUrl)
            }
            driver.execute(
                null,
                "DELETE FROM play_log WHERE id IN (SELECT id FROM play_log ORDER BY played_at DESC, id DESC LIMIT -1 OFFSET ?)",
                1,
            ) { bindLong(0, keep.toLong()) }
        }
        _changes.tryEmit(Unit)
    }

    suspend fun songs(): List<PlayedSong> = withContext(io) {
        driver.executeQuery(
            null,
            """
            SELECT id, played_at, video_id, uri, media_id, title, artist, album, thumbnail_url, duration, duration_ms, channel_url
            FROM play_log ORDER BY played_at DESC, id DESC
            """.trimIndent(),
            { cursor ->
                val songs = mutableListOf<PlayedSong>()
                while (cursor.next().value) {
                    val videoId = cursor.getString(2)
                    val uri = cursor.getString(3)
                    val item = when {
                        uri != null -> PlayableItem.LocalMedia(
                            uri = uri,
                            mediaId = cursor.getLong(4),
                            title = cursor.getString(5),
                            artist = cursor.getString(6),
                            album = cursor.getString(7),
                            thumbnailUrl = cursor.getString(8),
                            durationMs = cursor.getLong(10),
                            videoId = videoId,
                        )
                        videoId != null -> PlayableItem.YtMedia(
                            videoId = videoId,
                            title = cursor.getString(5),
                            artist = cursor.getString(6),
                            thumbnailUrl = cursor.getString(8),
                            duration = cursor.getString(9),
                            durationMs = cursor.getLong(10),
                            channelUrl = cursor.getString(11),
                        )
                        else -> continue
                    }
                    songs += PlayedSong(cursor.getLong(0)!!, item, cursor.getLong(1)!!)
                }
                QueryResult.Value(songs)
            },
            0,
        ).value
    }

    suspend fun remove(id: Long) {
        withContext(io) { driver.execute(null, "DELETE FROM play_log WHERE id = ?", 1) { bindLong(0, id) } }
        _changes.tryEmit(Unit)
    }

    suspend fun clear() {
        withContext(io) { driver.execute(null, "DELETE FROM play_log", 0) }
        _changes.tryEmit(Unit)
    }

    private fun startOfDay(at: Long): Long {
        val zone = TimeZone.currentSystemDefault()
        return Instant.fromEpochMilliseconds(at).toLocalDateTime(zone).date.atStartOfDayIn(zone).toEpochMilliseconds()
    }

    companion object {
        const val KEEP = 1_000
    }
}

package io.mahlune.ui

import io.mahlune.player.PlayableItem
import io.mahlune.player.PlaybackState
import io.mahlune.player.PlaybackStatus
import io.mahlune.player.Progress
import io.mahlune.player.QueueOrigin
import io.mahlune.player.QueueState
import io.mahlune.ui.playhistory.PlayAgainRecorder
import io.mahlune.ui.playhistory.PlayAgainSession
import io.mahlune.ui.playhistory.PlayHistoryStore
import io.mahlune.ui.playhistory.playHistoryJdbcDriver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The song the app was closed with: its place survives being put back, and is saved on from there. */
class LastQueueTest {
    private val items = listOf(PlayableItem.YtMedia("a", "One"), PlayableItem.YtMedia("b", "Two", durationMs = 200_000L))
    private val session = PlayAgainSession("q", "Two", null, null, 1, 2, 83_000L, 200_000L, 0, listOf(null, null))

    @Test
    fun a_queue_put_back_keeps_its_saved_place_until_it_plays_on() = runBlocking {
        val file = File.createTempFile("history", ".db").apply { delete() }
        try {
            val store = PlayHistoryStore(playHistoryJdbcDriver(file.absolutePath)).playAgain
            store.save(session, items)
            val player = StubPlayer()
            val job = Job()
            PlayAgainRecorder(player, store, log = null).start(CoroutineScope(Dispatchers.Default + job))

            (player.progress as MutableStateFlow<Progress>).value = Progress(83_000L, 200_000L)
            player.queueState.value = QueueState(items, 1, queueId = "q", origin = QueueOrigin.Resume)
            delay(300)
            assertEquals(83_000L, store.sessions().single().positionMs)

            // Pressing play loads it: the engine reports 0 before it reaches the place.
            (player.progress as MutableStateFlow<Progress>).value = Progress()
            (player.status as MutableStateFlow<PlaybackStatus>).value = PlaybackStatus(PlaybackState.Prepared(true, buffering = true, ended = false))
            delay(300)
            assertEquals(83_000L, store.sessions().single().positionMs)

            (player.progress as MutableStateFlow<Progress>).value = Progress(95_000L, 200_000L)
            delay(100)
            (player.status as MutableStateFlow<PlaybackStatus>).value = PlaybackStatus(PlaybackState.Prepared(false, buffering = false, ended = false))
            delay(300)
            assertEquals(95_000L, store.sessions().single().positionMs)
            job.cancelAndJoin()
        } finally {
            file.delete()
        }
    }
}

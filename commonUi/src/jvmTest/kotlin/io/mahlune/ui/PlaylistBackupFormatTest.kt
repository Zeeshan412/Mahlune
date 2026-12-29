package io.mahlune.ui

import kotlinx.coroutines.runBlocking
import okio.Buffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class PlaylistBackupFormatTest {
    private fun read(format: String) = runBlocking {
        readPlaylistBackup(Buffer().writeUtf8("""{"format":"$format","version":1,"exportedAt":5,"playlists":[{"name":"Gym","items":[]}]}"""))
    }

    @Test
    fun backups_from_before_the_rename_still_open() {
        assertEquals(listOf("Gym"), read("ymusic.playlists").playlists.map { it.name })
        assertEquals(listOf("Gym"), read("mahlune.playlists").playlists.map { it.name })
        assertFails { read("something.else") }
    }
}

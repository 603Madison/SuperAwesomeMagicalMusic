package com.music.server

import com.music.player.model.SourceType
import com.music.server.db.Backups
import com.music.server.db.Database
import com.music.server.db.Schema
import com.music.server.music.ApiTrack
import com.music.server.playlists.HistoryStore
import com.music.server.playlists.Listen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch

/** The database kept in a file: long reads out of everyone's way, nightly copies, and listens kept once. */
class DatabaseTest {
    private val folder = Files.createTempDirectory("samm-db").toFile()
    private fun open() = Database.file(File(folder, "samm.db").path).also(Schema::migrate)
    private suspend fun Database.person(name: String) =
        tx { update("INSERT INTO users (id, username, display_name, role, created_at) VALUES (?, ?, ?, 'USER', 0)", name, name, name) }

    @Test
    fun `a long read doesn't hold up changes, and later reads see them`() = runBlocking {
        val db = open()
        val reading = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val slow = launch(Dispatchers.Default) { db.read { reading.complete(Unit); finish.await() } }
        reading.await()
        withTimeout(5_000) { db.person("maddie") }
        finish.countDown()
        slow.join()
        assertEquals(1L, db.read { long("SELECT COUNT(*) FROM users") })
        // Reading is all it can do.
        assertTrue(runCatching { db.read { update("DELETE FROM users") } }.isFailure)
        db.close()
    }

    @Test
    fun `copies are whole, dated, and only the latest are kept`() = runBlocking {
        val db = open()
        db.person("maddie")
        var now = 1_800_000_000_000
        val backups = Backups(db, File(folder, "backups"), keep = 2, clock = { now })
        val made = (1..3).map { backups.make().also { now += 86_400_000 } }
        assertEquals(made.drop(1).reversed(), backups.list())
        assertEquals(2, File(folder, "backups").list()!!.size)
        val copy = Database.file(made.last().path)
        assertEquals("maddie", copy.read { one("SELECT username FROM users") { it.string("username") } })
        assertEquals("ok", copy.read { one("PRAGMA integrity_check") { it.string("integrity_check") } })
        copy.close()
        db.close()
    }

    @Test
    fun `a listen sent twice is kept once`() = runBlocking {
        val db = open()
        db.person("maddie")
        val history = HistoryStore(db)
        val song = ApiTrack(SourceType.JELLYFIN, "1", "Neon Tidepool", "Velvet Satellites")
        val listen = Listen(song, 1_000, 200_000, "app")
        history.add("maddie", listOf(listen))
        history.add("maddie", listOf(listen, listen.copy(playedAt = 300_000)))
        assertEquals(listOf(300_000L, 1_000L), history.list("maddie").map { it.playedAt })
        db.close()
    }
}

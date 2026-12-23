package com.music.player.downloads

import androidx.test.core.app.ApplicationProvider
import com.music.player.MusicApp
import com.music.player.data.DownloadEntity
import com.music.player.data.DownloadStatus
import com.music.player.model.SourceType
import com.music.player.model.Track
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Downloads kept on the phone or an SD card, waiting for a card that's out, and moved between them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadStorageTest {
    private val context = ApplicationProvider.getApplicationContext<MusicApp>()
    private val container = context.container
    private val dao = container.database.downloads()
    private val song = Track(SourceType.JELLYFIN, "sd-1", "On a Card", "Artist")

    @Test
    fun `the phone is the only choice without a card, and a card in is another`() {
        val root = java.nio.file.Files.createTempDirectory("card").toFile()
        val storage = DownloadStorage(context, removable = { listOf(DownloadStorage.Removable(root, "sd:ABCD-1234", "SD card")) })
        assertEquals(listOf(DownloadStorage.PHONE, "sd:ABCD-1234"), storage.volumes().map { it.id })
        // The phone's folder is the one downloads have always used.
        assertEquals(File(context.filesDir, "downloads"), storage.volume(DownloadStorage.PHONE)!!.folder)
        assertEquals(File(root, "music"), storage.volume("sd:ABCD-1234")!!.folder)
        // The card out: it's not there.
        assertNull(DownloadStorage(context, removable = { emptyList() }).volume("sd:ABCD-1234"))
    }

    @Test
    fun `downloads move to a card and back, staying playable`() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("card").toFile()
        val storage = DownloadStorage(context, removable = { listOf(DownloadStorage.Removable(root, "sd:ABCD-1234", "SD card")) })
        val repo = DownloadRepository(context, container.database.downloads(), container.settings, storage)
        val phone = storage.volume(DownloadStorage.PHONE)!!
        val card = storage.volume("sd:ABCD-1234")!!
        val bytes = ByteArray(3000) { (it % 200).toByte() }
        val file = File(phone.folder, "song.flac").apply { writeBytes(bytes) }
        dao.upsert(DownloadEntity(song.key, song, DownloadStatus.COMPLETED, 1f, file.path, bytes.size.toLong(), createdAt = 0))
        try {
            assertEquals(1, repo.move(card))
            val onCard = File(dao.get(song.key)!!.filePath!!)
            assertEquals(card.folder, onCard.parentFile)
            assertTrue(onCard.readBytes().contentEquals(bytes))
            assertTrue(!file.exists())
            // Nothing left to move, and no half copies left behind.
            assertEquals(0, repo.move(card))
            assertTrue(card.folder.listFiles().orEmpty().none { it.name.endsWith(".moving") })

            assertEquals(1, repo.move(phone))
            assertEquals(phone.folder, File(dao.get(song.key)!!.filePath!!).parentFile)
            assertTrue(card.folder.listFiles().orEmpty().isEmpty())
        } finally {
            dao.delete(song.key)
            File(dao.get(song.key)?.filePath ?: file.path).delete()
        }
    }

    @Test
    fun `new downloads wait while the chosen card is out, and go to it once it's in`() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("card").toFile()
        var cardIn = false
        val storage = DownloadStorage(context, removable = { if (cardIn) listOf(DownloadStorage.Removable(root, "sd:ABCD-1234", "SD card")) else emptyList() })
        val repo = DownloadRepository(context, container.database.downloads(), container.settings, storage)
        val before = container.settings.current().downloads
        container.settings.setDownloads(before.copy(storage = "sd:ABCD-1234"))
        try {
            assertNull(repo.folder())
            assertNull(repo.fileFor("k", "flac"))
            cardIn = true
            val target = repo.fileFor("k", "flac")!!
            assertEquals(File(root, "music"), target.parentFile)
            assertEquals("flac", target.extension)
        } finally {
            container.settings.setDownloads(before)
        }
    }

    @Test
    fun `songs on a card aren't shown as downloaded while it's out`() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("card").toFile()
        var cardIn = true
        val storage = DownloadStorage(context, removable = { if (cardIn) listOf(DownloadStorage.Removable(root, "sd:ABCD-1234", "SD card")) else emptyList() })
        val repo = DownloadRepository(context, dao, container.settings, storage)
        val file = File(storage.volume("sd:ABCD-1234")!!.folder, "song.flac").apply { writeText("x") }
        dao.upsert(DownloadEntity(song.key, song, DownloadStatus.COMPLETED, 1f, file.path, 1, createdAt = 0))
        try {
            assertTrue(song.key in repo.completedKeys.first())
            cardIn = false
            repo.resumeQueued()
            assertTrue(song.key !in repo.completedKeys.first())
            cardIn = true
            repo.resumeQueued()
            assertTrue(song.key in repo.completedKeys.first())
        } finally {
            dao.delete(song.key)
        }
    }
}

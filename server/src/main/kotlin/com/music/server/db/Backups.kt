package com.music.server.db

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A copy of the server's database (accounts, playlists, listening history, sources) made once a
 * day in [folder], keeping the latest [keep]: for a bad disk write, or a mistake noticed days
 * later. A copy is whole however busy the server is. What the sources' passwords are sealed with
 * (secret.key) isn't in it, so a copy by itself gives none of them away.
 */
class Backups(
    private val db: Database,
    private val folder: File,
    private val keep: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Mutex()

    fun start(scope: CoroutineScope) {
        if (keep <= 0) return
        scope.launch {
            delay(START_DELAY_MS)
            while (isActive) {
                try {
                    if (due()) make()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Couldn't back up the database: {}", e.message)
                }
                delay(CHECK_EVERY_MS)
            }
        }
    }

    /** The copies kept, newest first. */
    fun list(): List<File> = folder.listFiles { file -> NAME.matches(file.name) }.orEmpty().sortedByDescending { it.name }

    private fun due(): Boolean = clock() - (list().firstOrNull()?.let(::timeOf) ?: 0L) >= EVERY_MS

    private fun timeOf(file: File): Long? =
        runCatching { STAMP.parse(NAME.matchEntire(file.name)!!.groupValues[1], Instant::from).toEpochMilli() }.getOrNull()

    /** Makes a copy now, and lets go of the oldest over [keep]. */
    suspend fun make(): File = lock.withLock {
        withContext(Dispatchers.IO) {
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("can't make the folder $folder")
            runCatching { Files.setPosixFilePermissions(folder.toPath(), PosixFilePermissions.fromString("rwx------")) }
            // Under another name until it's whole, so a half-made copy never counts as one.
            val making = File(folder, "making.tmp").also { it.delete() }
            val done = File(folder, "samm-${STAMP.format(Instant.ofEpochMilli(clock()))}.db")
            try {
                db.copyTo(making)
                runCatching { Files.setPosixFilePermissions(making.toPath(), PosixFilePermissions.fromString("rw-------")) }
                Files.move(making.toPath(), done.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                making.delete()
            }
            list().drop(keep.coerceAtLeast(1)).forEach { it.delete() }
            log.info("Backed up the database: {} ({} KB)", done.name, done.length() / 1024)
            done
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(Backups::class.java)
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
        val NAME = Regex("""samm-(\d{8}-\d{6})\.db""")

        const val START_DELAY_MS = 60_000L
        const val CHECK_EVERY_MS = 30L * 60 * 1000
        const val EVERY_MS = 24L * 60 * 60 * 1000
    }
}

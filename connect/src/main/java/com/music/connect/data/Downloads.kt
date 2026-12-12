package com.music.connect.data

import android.content.Context
import android.util.Log
import com.music.connect.net.ApiJson
import com.music.connect.net.ApiTrack
import com.music.connect.net.ServerApi
import com.music.connect.net.ServerException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

data class Download(
    val track: ApiTrack,
    val file: File?,
    val bytes: Long,
    val description: String,
    val state: String,
    val error: String?,
    /** Null: kept by the person. "smart:" and a station's id: kept by the phone from that station. */
    val origin: String? = null,
    /** Downloaded, but on an SD card that isn't in: it can't be played until it's back. */
    val away: Boolean = false,
) {
    val done: Boolean get() = state == DownloadRow.STATE_DONE && file != null && !away
    val smart: Boolean get() = origin?.startsWith(Downloads.SMART) == true
}

/** How far moving downloads to another storage has got. */
data class MoveProgress(val done: Int, val total: Int)

/**
 * Songs kept on the phone for listening offline, on its own storage or on an SD card
 * ([DownloadStorage]). Each is fetched whole at the download quality, into a part file that's
 * picked up where it stopped (a satellite link can drop mid-song) and renamed once complete; a
 * converted stream can't be resumed, so it starts again.
 *
 * Some are kept by the phone itself, from the person's stations ([SmartDownloads]): those have an
 * [DownloadRow.origin], and are the only ones it ever lets go of.
 */
class Downloads(
    private val context: Context,
    private val db: ConnectDb,
    private val api: ServerApi,
    private val http: OkHttpClient,
    private val prefs: Prefs,
    private val storage: DownloadStorage = DownloadStorage(context),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Called when there's something new to fetch. */
    private val onQueued: () -> Unit = {},
) {
    private val dao = db.downloads()
    private val moveLock = Mutex()

    /** Bumped when a card goes in or out (what's on it is then there, or not). */
    private val storageTick = MutableStateFlow(0)
    val storageChanges: StateFlow<Int> = storageTick

    private val _moving = MutableStateFlow<MoveProgress?>(null)
    val moving: StateFlow<MoveProgress?> = _moving

    val all: Flow<List<Download>> = combine(dao.all(), storageTick) { rows, _ ->
        val there = HashMap<String, Boolean>()
        rows.mapNotNull { it.toDownload(there) }
    }

    /** The downloaded keys that can be played now, for marking songs that play offline. */
    val doneKeys: Flow<Set<String>> = combine(dao.all(), storageTick) { rows, _ ->
        val there = HashMap<String, Boolean>()
        rows.filter { it.state == DownloadRow.STATE_DONE && it.isThere(there) }.map { it.key }.toSet()
    }

    /** A card went in or out: what's on it is there or not, and downloads that waited for it go on. */
    fun storageChanged() {
        storageTick.update { it + 1 }
        onQueued()
    }

    suspend fun fileFor(track: ApiTrack): File? =
        dao.get(track.key)?.takeIf { it.state == DownloadRow.STATE_DONE }?.file?.let(::File)?.takeIf { it.exists() }

    /**
     * Queues [tracks]. A song the person asks for ([origin] null) that the phone kept by itself
     * becomes theirs, which it never lets go of. [origin] says which station a smart download is for.
     */
    suspend fun queue(tracks: List<ApiTrack>, origin: String? = null) {
        var added = false
        for (track in tracks.filter { it.isSong && !it.isMissing }) {
            val existing = dao.get(track.key)
            if (existing != null && existing.state != DownloadRow.STATE_FAILED) {
                if (origin == null && existing.origin != null) dao.upsert(existing.copy(origin = null))
                continue
            }
            dao.upsert(
                DownloadRow(
                    track.key, ApiJson.encodeToString(ApiTrack.serializer(), track), updatedAt = clock(),
                    origin = origin, wantedAt = if (origin != null) clock() else 0,
                ),
            )
            added = true
        }
        if (added) onQueued()
    }

    /** Takes a download off the phone, because the person asked to: a song smart downloads kept isn't put back. */
    suspend fun remove(track: ApiTrack) {
        val row = dao.get(track.key)
        if (row?.origin != null) prefs.update { it.copy(smartDismissed = (it.smartDismissed - track.key + track.key).takeLast(MAX_DISMISSED)) }
        row?.let { removeRow(it) }
        // (Parts too, though the row may be gone already.)
        storage.folders().forEach { partFile(track.key, it).delete() }
        dao.delete(track.key)
    }

    /** Every row, whoever kept it. */
    suspend fun allRows(): List<DownloadRow> = dao.every()

    /** Notes that smart downloads [keys] are still wanted. */
    suspend fun stillWanted(keys: Collection<String>) {
        val now = clock()
        for (key in keys) dao.get(key)?.takeIf { it.origin != null }?.let { dao.upsert(it.copy(wantedAt = now)) }
    }

    /** Makes the phone's smart downloads the person's own (they're kept), or lets them all go. */
    suspend fun endSmart(keep: Boolean) {
        for (row in dao.smart()) {
            if (keep && row.state == DownloadRow.STATE_DONE) dao.upsert(row.copy(origin = null)) else removeRow(row)
        }
    }

    private suspend fun removeRow(row: DownloadRow) {
        row.file?.let { File(it).delete() }
        storage.folders().forEach { partFile(row.key, it).delete() }
        dao.delete(row.key)
    }

    /** Lets go of one smart download. */
    suspend fun letGo(key: String) {
        dao.get(key)?.takeIf { it.origin != null }?.let { removeRow(it) }
    }

    /** Fetches everything queued; returns false if something should be tried again later. */
    suspend fun runQueue(): Boolean {
        val queued = dao.queued()
        if (queued.isEmpty()) return true
        // The SD card the person chose isn't in: wait for it (a card going in starts this again).
        val volume = storage.volume(prefs.current().downloadStorage) ?: return false
        var allDone = true
        for (row in queued) {
            val track = runCatching { ApiJson.decodeFromString(ApiTrack.serializer(), row.track) }.getOrNull()
            if (track == null) {
                dao.delete(row.key)
                continue
            }
            try {
                fetch(row, track, volume.folder)
            } catch (e: ServerException) {
                // The server can't provide it (gone from every source): give up on it.
                dao.upsert(row.copy(state = DownloadRow.STATE_FAILED, error = e.message, updatedAt = clock()))
            } catch (e: IOException) {
                Log.i(TAG, "Download of ${track.title} stopped: ${e.message}")
                allDone = false
                break // The connection went: the rest can wait too.
            }
        }
        return allDone
    }

    /**
     * Moves every downloaded song to [to] (the person changed where downloads are kept). A song
     * stays where it was until its copy is whole, so nothing is lost if the card comes out or the
     * phone stops part way. Returns how many were moved; throws when there isn't room, or some
     * couldn't be moved.
     */
    suspend fun move(to: StorageVolume): Int = moveLock.withLock {
        withContext(Dispatchers.IO) {
            val rows = dao.done().filter { row -> row.file?.let(::File)?.let { it.exists() && it.parentFile != to.folder } == true }
            if (rows.isEmpty()) return@withContext 0
            val needed = rows.sumOf { File(it.file!!).length() }
            if (to.freeBytes < needed + MOVE_MARGIN) {
                throw IOException("There isn't room on ${to.label}: ${megabytes(needed)} to move, ${megabytes(to.freeBytes)} free")
            }
            var moved = 0
            var failed = 0
            try {
                for ((i, row) in rows.withIndex()) {
                    _moving.value = MoveProgress(i, rows.size)
                    try {
                        moveOne(row, to.folder)
                        moved++
                    } catch (e: IOException) {
                        Log.w(TAG, "Couldn't move ${row.key}: ${e.message}")
                        failed++
                    }
                }
            } finally {
                _moving.value = null
            }
            if (failed > 0) throw IOException("Moved $moved songs; $failed couldn't be moved")
            moved
        }
    }

    private suspend fun moveOne(row: DownloadRow, folder: File) {
        val source = File(row.file ?: return)
        if (!source.exists()) return
        val target = File(folder, source.name)
        val temp = File(folder, source.name + ".moving")
        try {
            source.copyTo(temp, overwrite = true)
            if (!temp.renameTo(target)) throw IOException("Couldn't save ${source.name}")
        } finally {
            temp.delete()
        }
        // The row as it is now (the song may have been taken off while it was copied).
        val current = dao.get(row.key)
        if (current == null) {
            target.delete()
            return
        }
        dao.upsert(current.copy(file = target.path))
        source.delete()
    }

    private suspend fun fetch(row: DownloadRow, track: ApiTrack, folder: File) = withContext(Dispatchers.IO) {
        val kbps = prefs.current().kbpsDownload
        val resolved = api.resolve(track, kbps, thorough = true)
        val part = partFile(row.key, folder)
        // A part left in the other storage (the choice changed) can't be picked up again.
        storage.folders().filter { it != folder }.forEach { partFile(row.key, it).delete() }
        val resumeFrom = if (resolved.seekable && part.exists()) part.length() else 0L
        if (resumeFrom == 0L) part.delete()
        val request = Request.Builder().url(api.absolute(resolved.streamUrl)).apply {
            if (resumeFrom > 0) header("Range", "bytes=$resumeFrom-")
        }.build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw ServerException(response.code, "The server answered HTTP ${response.code}")
            val append = resumeFrom > 0 && response.code == 206
            val body = response.body
            java.io.FileOutputStream(part, append).use { out -> body.byteStream().use { it.copyTo(out, 64 * 1024) } }
        }
        val extension = resolved.extension.ifBlank { "audio" }.filter { it.isLetterOrDigit() }.take(5)
        val file = File(folder, "${hash(row.key)}.$extension")
        if (!part.renameTo(file)) throw IOException("Couldn't save the download")
        // The row as it is now: the song may have been taken off, or made the person's own, while it was fetched.
        val current = dao.get(row.key)
        if (current == null) {
            file.delete()
            return@withContext
        }
        dao.upsert(
            current.copy(
                file = file.path,
                bytes = file.length(),
                description = resolved.description,
                state = DownloadRow.STATE_DONE,
                error = null,
                updatedAt = clock(),
                track = ApiJson.encodeToString(ApiTrack.serializer(), track),
            ),
        )
    }

    private fun partFile(key: String, folder: File) = File(folder, "${hash(key)}.part")

    /** Whether the storage [file] is on is in (its folder is there): [there] remembers each folder, as many songs share one. */
    private fun DownloadRow.isThere(there: MutableMap<String, Boolean>): Boolean {
        val folder = file?.let(::File)?.parent ?: return false
        return there.getOrPut(folder) { File(folder).isDirectory }
    }

    private fun DownloadRow.toDownload(there: MutableMap<String, Boolean>): Download? = runCatching {
        val away = state == DownloadRow.STATE_DONE && file != null && !isThere(there)
        Download(ApiJson.decodeFromString(ApiTrack.serializer(), track), file?.let(::File), bytes, description, state, error, origin, away)
    }.getOrNull()

    companion object {
        private const val TAG = "Downloads"

        /** The start of the origin of a song the phone kept by itself (then the station's id). */
        const val SMART = "smart:"

        /** The songs the person took off that smart downloads remember not to put back. */
        private const val MAX_DISMISSED = 500

        /** Room left over when moving. */
        private const val MOVE_MARGIN = 50L * 1024 * 1024

        private fun megabytes(bytes: Long) = "${bytes / 1_048_576} MB"

        fun hash(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
    }
}

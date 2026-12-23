package com.music.player.downloads

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.music.player.data.DownloadDao
import com.music.player.data.DownloadEntity
import com.music.player.data.DownloadStatus
import com.music.player.model.Track
import com.music.player.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Offline copies of songs from any source, stored in app-private storage. */
class DownloadRepository(
    private val context: Context,
    private val dao: DownloadDao,
    private val settings: SettingsRepository,
    private val storage: DownloadStorage = DownloadStorage(context),
) {
    val downloads: Flow<List<DownloadEntity>> = dao.observeAll()

    /** Counts the times an SD card went in or out. */
    private val cards = MutableStateFlow(0)

    /** The songs that can play from their download now: not ones on an SD card that's out. */
    val completedKeys: Flow<Set<String>> = combine(dao.observeCompleted(), cards) { songs, _ ->
        val folders = storage.folders().map { it.path }.toSet()
        songs.filter { it.filePath.substringBeforeLast('/') in folders }.map { it.trackKey }.toSet()
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    /** Songs being moved between storages (done of total), or null. */
    val moving = MutableStateFlow<Pair<Int, Int>?>(null)
    private val moveLock = Mutex()

    /** Where new downloads go: the storage the person chose, or null when it's an SD card that isn't in. */
    suspend fun folder(): File? = storage.volume(settings.current().downloads.storage)?.folder

    /** Calls this when a card goes in: downloads that waited for it go on. */
    suspend fun resumeQueued() {
        cards.update { it + 1 }
        val constraints = constraints()
        dao.all().filter { it.status == DownloadStatus.QUEUED }.forEach { schedule(it.trackKey, upgrade = false, constraints, ExistingWorkPolicy.REPLACE) }
    }

    /**
     * Moves every downloaded song to [target] (the phone or an SD card), keeping each one playable
     * until its copy is in place. Returns how many were moved; throws if there's no room or a copy fails.
     */
    suspend fun move(target: StorageVolume): Int = moveLock.withLock {
        withContext(Dispatchers.IO) {
            val todo = dao.all().filter { it.status == DownloadStatus.COMPLETED && it.filePath != null }
                .filter { File(it.filePath!!).let { f -> f.isFile && f.parentFile != target.folder } }
            val needed = todo.sumOf { File(it.filePath!!).length() }
            if (needed + MARGIN > target.freeBytes) throw IOException("Not enough room on ${target.label}: needs ${needed / 1_000_000} MB, has ${target.freeBytes / 1_000_000} MB free")
            var moved = 0
            var failed = 0
            try {
                todo.forEachIndexed { i, entity ->
                    moving.value = i to todo.size
                    val source = File(entity.filePath!!)
                    val temp = File(target.folder, source.name + ".moving")
                    val dest = File(target.folder, source.name)
                    try {
                        source.copyTo(temp, overwrite = true)
                        if (!temp.renameTo(dest)) throw IOException("Couldn't save ${dest.name}")
                        // The song may have changed (or gone) meanwhile: only point at the copy if it's still the same file.
                        val current = dao.get(entity.trackKey)
                        if (current?.filePath == entity.filePath) {
                            dao.upsert(current.copy(filePath = dest.path))
                            source.delete()
                            moved++
                        } else {
                            dest.delete()
                        }
                    } catch (e: IOException) {
                        temp.delete()
                        failed++
                    }
                }
            } finally {
                moving.value = null
            }
            if (failed > 0) throw IOException("Moved $moved songs; $failed couldn't be moved")
            moved
        }
    }

    /**
     * Downloads [tracks]. [auto] marks downloads made for a kept playlist, which are removed again
     * once no kept playlist needs them; downloading a song yourself makes it permanent.
     */
    suspend fun enqueue(tracks: List<Track>, auto: Boolean = false) {
        val constraints = constraints()
        for (track in tracks.distinctBy { it.key }.filter { !it.isMissing }) {
            val existing = dao.get(track.key)
            if (existing?.status == DownloadStatus.COMPLETED && existing.filePath?.let { File(it).exists() } == true) {
                if (!auto && existing.autoDownloaded) dao.upsert(existing.copy(autoDownloaded = false))
                continue
            }
            val inProgress = existing?.status == DownloadStatus.QUEUED || existing?.status == DownloadStatus.DOWNLOADING
            if (!inProgress) dao.upsert(
                DownloadEntity(
                    trackKey = track.key,
                    track = track,
                    status = DownloadStatus.QUEUED,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    autoDownloaded = auto && existing?.autoDownloaded != false,
                ),
            ) else if (!auto && existing.autoDownloaded) {
                dao.upsert(existing.copy(autoDownloaded = false))
            }
            // KEEP leaves a running download alone but still enqueues one if its job was lost.
            val policy = if (inProgress) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
            schedule(track.key, upgrade = false, constraints, policy)
        }
    }

    /**
     * Looks for a better copy of downloaded songs on every service, replacing the file when one
     * is found. The current copy stays playable meanwhile.
     */
    suspend fun checkForBetterCopies(keys: List<String>) {
        val constraints = constraints()
        keys.forEach { schedule(it, upgrade = true, constraints, ExistingWorkPolicy.KEEP) }
    }

    private fun schedule(key: String, upgrade: Boolean, constraints: Constraints, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_TRACK to key, DownloadWorker.KEY_UPGRADE to upgrade))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(workName(key), policy, request)
    }

    suspend fun delete(trackKey: String) {
        WorkManager.getInstance(context).cancelUniqueWork(workName(trackKey))
        dao.get(trackKey)?.filePath?.let { File(it).delete() }
        dao.delete(trackKey)
    }

    /** Where the song's file goes, or null when the chosen SD card isn't in. */
    suspend fun fileFor(trackKey: String, extension: String): File? = folder()?.let { File(it, "${hash(trackKey)}.${safeExtension(extension)}") }

    private suspend fun constraints(): Constraints {
        val policy = settings.current().downloads
        val networkType = when {
            // Satellite links are bandwidth-constrained, which Android's job scheduler never
            // treats as "connected"; the worker enforces the network policy itself instead.
            policy.allowSatellite -> NetworkType.NOT_REQUIRED
            policy.allowCellular -> NetworkType.CONNECTED
            else -> NetworkType.UNMETERED
        }
        return Constraints.Builder().setRequiredNetworkType(networkType).setRequiresStorageNotLow(true).build()
    }

    companion object {
        /**
         * The file extension servers report ("flac", "m4a"…), kept to a few letters and digits: it
         * comes from the server, and anything else (a "../", say) could put the file elsewhere.
         */
        fun safeExtension(extension: String): String =
            extension.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(5).ifEmpty { "audio" }

        const val TAG = "downloads"

        /** Room kept free on the storage a move goes to. */
        private const val MARGIN = 50_000_000L

        fun workName(trackKey: String) = "download:$trackKey"

        private fun hash(value: String): String =
            MessageDigest.getInstance("SHA-1").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

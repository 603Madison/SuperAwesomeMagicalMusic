package com.music.player.data

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.music.player.model.SourceType
import com.music.player.model.Track

@Entity(tableName = "playlists")
data class PlaylistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    /** Tombstone: kept until the deletion has been pushed to Nextcloud. */
    val deleted: Boolean = false,
    /** File name of this playlist in the Nextcloud folder, once uploaded. */
    val remoteFileName: String? = null,
    val remoteEtag: String? = null,
    /** The [updatedAt] value that was last uploaded to or downloaded from Nextcloud. */
    val syncedUpdatedAt: Long? = null,
    /** The Nextcloud account (`user@server`) the playlist belongs to; null when not connected. */
    val ownerId: String? = null,
    /** Keep every song downloaded, including songs added later, upgrading to better copies. */
    @ColumnInfo(defaultValue = "0") val keepDownloaded: Boolean = false,
    /** When it was last played on this device (0: never). Not synced, and not a change to the playlist. */
    @ColumnInfo(defaultValue = "0") val playedAt: Long = 0,
) {
    val needsUpload: Boolean get() = syncedUpdatedAt == null || updatedAt > syncedUpdatedAt
}

@Entity(
    tableName = "playlist_entries",
    primaryKeys = ["playlistId", "position"],
    foreignKeys = [
        ForeignKey(
            entity = PlaylistEntity::class,
            parentColumns = ["id"],
            childColumns = ["playlistId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("playlistId")],
)
data class PlaylistEntryEntity(
    val playlistId: String,
    val position: Int,
    @Embedded(prefix = "track_") val track: Track,
)

data class PlaylistSummary(
    val id: String,
    val name: String,
    val description: String?,
    val updatedAt: Long,
    val trackCount: Int,
    val needsUpload: Boolean,
    val keepDownloaded: Boolean,
)

/**
 * A song waiting for Lidarr once it is reachable: its artist is checked in (and if needed added
 * to) Lidarr, then the album with the song is searched for.
 */
@Entity(tableName = "lidarr_requests")
data class LidarrRequestEntity(
    /**
     * The song's key (normalized artist, title and version), so each song is only queued once.
     * Requests queued by older versions hold just the normalized artist name.
     */
    @PrimaryKey val artistKey: String,
    val artistName: String,
    /** The song that was played, whose album Lidarr is asked for. */
    val trackTitle: String? = null,
    val requestedAt: Long,
    val attempts: Int = 0,
    val lastAttemptAt: Long? = null,
    val lastError: String? = null,
    /** The album it was played from, if known, to pick the right album in Lidarr. */
    val trackAlbum: String? = null,
)

enum class DownloadStatus { QUEUED, DOWNLOADING, COMPLETED, FAILED }

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val trackKey: String,
    @Embedded(prefix = "track_") val track: Track,
    val status: DownloadStatus,
    val progress: Float = 0f,
    val filePath: String? = null,
    val sizeBytes: Long = 0,
    /** Where the file actually came from, e.g. "Jellyfin · FLAC (original file)". */
    val qualityDescription: String? = null,
    val error: String? = null,
    val createdAt: Long,
    /** Bitrate of the downloaded copy, to recognise better copies later. */
    val kbps: Int? = null,
    /** Downloaded because a kept playlist contains the song (removed when no longer needed). */
    @ColumnInfo(defaultValue = "0") val autoDownloaded: Boolean = false,
    /** When the services were last checked for a better copy. */
    val qualityCheckedAt: Long? = null,
) {
    val isLossless: Boolean get() = filePath?.substringAfterLast('.')?.lowercase() in setOf("flac", "wav", "alac")

    /** The service the file came from, as recorded in [qualityDescription]. */
    val downloadedFrom: SourceType?
        get() = SourceType.entries.firstOrNull { qualityDescription?.startsWith("${it.label} ·") == true }

    /** The known bitrate, or an estimate from file size and duration for older downloads. */
    val effectiveKbps: Int?
        get() = kbps ?: track.durationMs?.takeIf { it > 0 && sizeBytes > 0 }?.let { (sizeBytes * 8 / it).toInt() }
}

/** A song played (or heard on SiriusXM): the listening history, newest first. */
@Entity(tableName = "history", indices = [Index("playedAt")])
data class HistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @Embedded(prefix = "track_") val track: Track,
    val playedAt: Long,
    /** Where it was heard (a SiriusXM channel or Pandora station), or null for music you chose. */
    val heardOn: String? = null,
    /** Heard on SiriusXM: saving it looks for the library copy first, as for any heard song. */
    val heard: Boolean = false,
)

/** A listen waiting to be scrobbled (sent once online). */
@Entity(tableName = "pending_scrobbles")
data class PendingScrobbleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @Embedded(prefix = "track_") val track: Track,
    /** When the song started, as scrobbling services want it. */
    val playedAt: Long,
    val attempts: Int = 0,
    /** Sent to each service separately, so a retry never sends one twice. */
    val listenBrainzDone: Boolean = false,
    val lastFmDone: Boolean = false,
)

/** An artist added to Lidarr, watched until their music has been downloaded. */
@Entity(tableName = "lidarr_added")
data class LidarrAddedEntity(
    @PrimaryKey val artistId: Int,
    val artistName: String,
    val addedAt: Long,
)

/** A song saved whole in the playback cache, which plays from there when offline. */
@Entity(tableName = "cached_copies")
data class CachedCopyEntity(
    /** The queued song. */
    @PrimaryKey val trackKey: String,
    /** The key of the cached bytes (identifies the exact copy and format). */
    val cacheKey: String,
    /** The copy that was cached (may be another service's copy of the song). */
    @Embedded(prefix = "copy_") val copy: Track,
    val description: String,
    val kbps: Int? = null,
    val gainDb: Float? = null,
    val cachedAt: Long,
)

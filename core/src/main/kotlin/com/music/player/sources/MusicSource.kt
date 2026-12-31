package com.music.player.sources

import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.player.quality.StreamQuality

/** A resolved, directly fetchable audio stream. */
data class SourceStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    /** Human readable, e.g. "FLAC (original)" or "Opus 128 kbps". */
    val description: String,
    /** False when the source could not go as low as the requested cap (e.g. Qobuz below 320 kbps). */
    val withinCap: Boolean = true,
    /** File extension to use when saving the stream for offline listening. */
    val fileExtension: String,
    /** False for live transcodes, which must be fetched in a single request. */
    val supportsRangeRequests: Boolean = true,
    /** Nominal bitrate, used to compare copies across services; lossless counts as 1411+. */
    val kbps: Int? = null,
    /** The gain (dB) that brings this song to -18 LUFS, where the source knows it. */
    val gainDb: Float? = null,
    /** The audio codec ("flac", "alac", "mp3", "aac", "opus"…), where known. */
    val codec: String? = null,
)

interface MusicSource {
    val type: SourceType

    suspend fun isAvailable(): Boolean

    suspend fun search(query: String, limit: Int = 25): List<Track>

    suspend fun stream(sourceId: String, quality: StreamQuality): SourceStream

    /** Forgets what's kept about [sourceId]'s stream (its address stopped working): the next [stream] asks afresh. */
    fun forget(sourceId: String) {}

    /** Looks for [track] (which may come from another source) in this source's catalog. */
    suspend fun findMatch(track: Track): Track? {
        if (track.source == type) return track
        return TrackMatcher.bestMatch(track, search(TrackMatcher.searchQuery(track), limit = 15))
    }
}

/**
 * Someone's own music library (Jellyfin, a Subsonic server): asked first for every song, and gone
 * through whole to learn its songs for Listen.
 */
interface MusicLibrary : MusicSource {
    /**
     * Looks for [track] by its title and artist, even when it's from this kind of library already
     * (another server's ids mean nothing here).
     */
    suspend fun lookUp(track: Track): Track?

    override suspend fun findMatch(track: Track): Track? = if (track.source == type) track else lookUp(track)

    /** A page of every song in the library, from [cursor] (null for the first page). */
    suspend fun songs(cursor: String?): LibraryPage

    /**
     * A page of the songs added or changed since [sinceMs], from [cursor]; null when this library
     * can't say (then only going through it all, with [songs], finds what's new).
     */
    suspend fun songsChangedSince(sinceMs: Long, cursor: String?): LibraryPage? = null
}

/** Some of a library's songs, and where the next page starts (null after the last). */
data class LibraryPage(val tracks: List<Track>, val next: String?)

open class SourceUnavailableException(message: String) : Exception(message)

/** The service is turning requests away for now (YouTube asking whether this is a bot): asking for more makes it worse. */
class SourceRefusingException(message: String) : SourceUnavailableException(message)

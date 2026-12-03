package com.music.server.music

import com.music.player.CoreLog
import com.music.player.lidarr.LidarrAlbumMatcher
import com.music.player.lidarr.LidarrArtist
import com.music.player.lidarr.LidarrClient
import com.music.player.lidarr.LidarrSongFinder
import com.music.player.model.Track
import com.music.player.net.HttpException
import com.music.player.settings.LidarrConfig
import com.music.player.sources.TrackMatcher
import com.music.server.auth.User
import com.music.server.db.Database
import com.music.server.sources.SourceKind
import com.music.server.sources.SourceRegistry
import com.music.server.sources.SourceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class LidarrRequestView(val artist: String, val status: String, val detail: String, val updatedAt: Long)

/**
 * Asks Lidarr for songs that aren't in anyone's library yet (when the person's Lidarr, or the
 * shared one, is set to add artists automatically): the song's artist is added if Lidarr doesn't
 * have them (each artist is asked about once), then the album in Lidarr with the song is
 * monitored and searched for (each song once per person, each album at most once every
 * [ALBUM_SEARCH_MS]). The outcomes are kept so people can see what was asked for them.
 */
class LidarrRequests(
    private val db: Database,
    private val store: SourceStore,
    private val registry: SourceRegistry,
    http: OkHttpClient,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long to wait between looks for a new artist's albums, while Lidarr fetches them. */
    pollDelaysMs: List<Long> = LidarrSongFinder.POLL_DELAYS_MS,
) {
    private val client = LidarrClient(http)
    private val finder = LidarrSongFinder(client, pollDelaysMs)
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val artistCache = ConcurrentHashMap<String, Pair<Long, List<LidarrArtist>>>()
    private val addLock = Mutex()

    /** Asks in the background; the job is returned for tests (null: nothing to ask, or already asking). */
    fun request(user: User, track: Track): Job? {
        val artist = TrackMatcher.cleanArtist(track.artist).ifBlank { return null }
        val key = "${user.id}|${songKey(artist, track.title)}"
        if (!inFlight.add(key)) return null
        return scope.launch {
            try {
                process(user, artist, track)
            } catch (e: Exception) {
                CoreLog.w(TAG, "Lidarr request for $artist – ${track.title} failed", e)
            } finally {
                inFlight.remove(key)
            }
        }
    }

    suspend fun list(user: User): List<LidarrRequestView> = db.tx {
        query("SELECT * FROM lidarr_requests WHERE user_id = ? ORDER BY updated_at DESC LIMIT 200", user.id) {
            val detail = listOfNotNull(it.string("detail").ifBlank { null }, it.stringOrNull("song_detail")).joinToString(" · ")
            LidarrRequestView(it.string("artist"), it.string("status"), detail, it.long("updated_at"))
        }
    }

    private class ArtistStep(val artist: LidarrArtist?, val justAdded: Boolean)

    private suspend fun process(user: User, artist: String, track: Track) {
        val source = store.activeFor(user).firstOrNull { it.kind == SourceKind.LIDARR } ?: return
        val config = registry.lidarrConfig(source)
        if (!config.isConfigured || !config.autoAddArtists) return
        val step = addLock.withLock { artistStep(user, source.id, config, artist) } ?: return
        val lidarrArtist = step.artist ?: return
        if (track.title.isNotBlank()) songStep(user, source.id, config, artist, lidarrArtist, step.justAdded, track)
    }

    /** Makes sure Lidarr has the artist (once); null when it doesn't and won't for now. */
    private suspend fun artistStep(user: User, sourceId: String, config: LidarrConfig, artist: String): ArtistStep? {
        val previous = db.tx {
            one("SELECT status, updated_at FROM lidarr_requests WHERE user_id = ? AND artist = ?", user.id, artist) {
                it.string("status") to it.long("updated_at")
            }
        }
        if (previous != null) {
            val (status, at) = previous
            if (status == STATUS_ADDED || status == STATUS_PRESENT) {
                val inLidarr = try {
                    findInLibrary(libraryArtists(sourceId, config), artist)
                } catch (e: IOException) {
                    CoreLog.i(TAG, "Couldn't ask Lidarr about $artist: ${describe(e)}")
                    return null
                }
                // Lidarr fetches a new artist's albums for a while after adding them.
                return ArtistStep(inLidarr, justAdded = status == STATUS_ADDED && clock() - at < RECENTLY_ADDED_MS)
            }
            val retryAfter = if (status == STATUS_FAILED) RETRY_FAILED_MS else RETRY_NOT_FOUND_MS
            if (clock() - at < retryAfter) return null
        }
        val outcome = try {
            ensureArtist(sourceId, config, artist)
        } catch (e: IOException) {
            ArtistOutcome(STATUS_FAILED, describe(e), null)
        }
        db.tx {
            update(
                """INSERT INTO lidarr_requests (user_id, artist, source_id, status, detail, updated_at) VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT (user_id, artist) DO UPDATE SET source_id = excluded.source_id, status = excluded.status,
                   detail = excluded.detail, updated_at = excluded.updated_at""",
                user.id, artist, sourceId, outcome.status, outcome.detail, clock(),
            )
        }
        return ArtistStep(outcome.artist, justAdded = outcome.status == STATUS_ADDED)
    }

    /** Gets the album with [track] (once per song): monitored, and searched for unless it was lately. */
    private suspend fun songStep(
        user: User,
        sourceId: String,
        config: LidarrConfig,
        artist: String,
        lidarrArtist: LidarrArtist,
        justAdded: Boolean,
        track: Track,
    ) {
        if (lidarrArtist.id <= 0) return
        val songKey = songKey(artist, track.title)
        val previous = db.tx {
            one("SELECT status, updated_at FROM lidarr_songs WHERE user_id = ? AND song_key = ?", user.id, songKey) {
                it.string("status") to it.long("updated_at")
            }
        }
        if (previous != null) {
            val (status, at) = previous
            val retryAfter = when (status) {
                SONG_FAILED -> RETRY_FAILED_MS
                SONG_NO_ALBUM -> RETRY_NO_ALBUM_MS
                else -> return
            }
            if (clock() - at < retryAfter) return
        }
        val outcome = try {
            getSong(sourceId, config, lidarrArtist, justAdded, track)
        } catch (e: IOException) {
            SongOutcome(SONG_FAILED, "Couldn't search for “${track.title}”: ${describe(e)}", null)
        }
        val now = clock()
        db.tx {
            update(
                """INSERT INTO lidarr_songs (user_id, song_key, artist, title, album, source_id, lidarr_album_id, lidarr_album, status, detail, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   ON CONFLICT (user_id, song_key) DO UPDATE SET source_id = excluded.source_id, lidarr_album_id = excluded.lidarr_album_id,
                   lidarr_album = excluded.lidarr_album, status = excluded.status, detail = excluded.detail, updated_at = excluded.updated_at""",
                user.id, songKey, artist, track.title, track.album, sourceId, outcome.album?.first, outcome.album?.second,
                outcome.status, outcome.detail, now,
            )
            update(
                "UPDATE lidarr_requests SET song_detail = ?, updated_at = ? WHERE user_id = ? AND artist = ?",
                outcome.detail, now, user.id, artist,
            )
        }
    }

    private suspend fun getSong(sourceId: String, config: LidarrConfig, artist: LidarrArtist, justAdded: Boolean, track: Track): SongOutcome {
        val match = finder.find(config, artist.id, track.title, track.album, justAdded)
            ?: return SongOutcome(SONG_NO_ALBUM, "Lidarr has no album by ${artist.artistName} with “${track.title}”", null)
        val album = match.album
        val found = album.id to album.title
        if (match.alreadyHave) return SongOutcome(SONG_HAVE, "Lidarr already has “${track.title}”", found)
        if (!claimAlbumSearch(sourceId, album.id)) {
            return SongOutcome(SONG_SEARCHING, "Lidarr is getting “${album.title}”, with “${track.title}”", found)
        }
        try {
            finder.get(config, album)
        } catch (e: IOException) {
            db.tx { update("DELETE FROM lidarr_album_searches WHERE source_id = ? AND album_id = ?", sourceId, album.id) }
            throw e
        }
        return SongOutcome(SONG_SEARCHING, "Searching for “${album.title}” in Lidarr, for “${track.title}”", found)
    }

    /** Whether this album may be searched for now (not searched for within [ALBUM_SEARCH_MS]); if so, notes that it is. */
    private suspend fun claimAlbumSearch(sourceId: String, albumId: Int): Boolean {
        val now = clock()
        return db.tx {
            update(
                """INSERT INTO lidarr_album_searches (source_id, album_id, searched_at) VALUES (?, ?, ?)
                   ON CONFLICT (source_id, album_id) DO UPDATE SET searched_at = excluded.searched_at
                   WHERE lidarr_album_searches.searched_at <= ?""",
                sourceId, albumId, now, now - ALBUM_SEARCH_MS,
            )
        } > 0
    }

    private class ArtistOutcome(val status: String, val detail: String, val artist: LidarrArtist?)

    private class SongOutcome(val status: String, val detail: String, val album: Pair<Int, String>?)

    private suspend fun ensureArtist(sourceId: String, config: LidarrConfig, creditedArtist: String): ArtistOutcome {
        val existing = libraryArtists(sourceId, config)
        findInLibrary(existing, creditedArtist)?.let { return ArtistOutcome(STATUS_PRESENT, "Already in Lidarr", it) }
        val match = candidates(creditedArtist).firstNotNullOfOrNull { name ->
            client.lookup(config, name).firstOrNull { result ->
                result["artistName"]?.jsonPrimitive?.content?.let { sameName(it, name) } == true
            }
        } ?: return ArtistOutcome(STATUS_NOT_FOUND, "Lidarr couldn't find this artist", null)
        val added = addWithDefaults(config, match)
        artistCache[sourceId] = clock() to (existing + added)
        return ArtistOutcome(STATUS_ADDED, "Added to Lidarr as ${added.artistName}", added)
    }

    private fun candidates(creditedArtist: String): List<String> =
        listOf(TrackMatcher.cleanArtist(creditedArtist), TrackMatcher.primaryArtist(creditedArtist))
            .filter { it.isNotBlank() }
            .distinctBy(TrackMatcher::normalize)

    private fun findInLibrary(existing: List<LidarrArtist>, creditedArtist: String): LidarrArtist? =
        candidates(creditedArtist).firstNotNullOfOrNull { name -> existing.firstOrNull { sameName(it.artistName, name) } }

    private suspend fun addWithDefaults(config: LidarrConfig, lookupResult: JsonObject): LidarrArtist {
        val options = client.serverOptions(config)
        val rootFolder = options.rootFolders.firstOrNull { it.path == config.rootFolderPath }
            ?: options.rootFolders.firstOrNull()
            ?: throw IOException("Lidarr has no root folder set up")
        val qualityProfile = config.qualityProfileId
            ?: rootFolder.defaultQualityProfileId?.takeIf { it > 0 }
            ?: options.qualityProfiles.firstOrNull()?.id
            ?: throw IOException("Lidarr has no quality profile")
        val metadataProfile = config.metadataProfileId
            ?: rootFolder.defaultMetadataProfileId?.takeIf { it > 0 }
            ?: options.metadataProfiles.firstOrNull()?.id
            ?: throw IOException("Lidarr has no metadata profile")
        return client.addArtist(config, lookupResult, qualityProfile, metadataProfile, rootFolder.path)
    }

    private suspend fun libraryArtists(sourceId: String, config: LidarrConfig): List<LidarrArtist> {
        val now = clock()
        artistCache[sourceId]?.let { (at, artists) -> if (now - at < CACHE_MS) return artists }
        return client.artists(config).also { artistCache[sourceId] = now to it }
    }

    private fun describe(e: IOException): String = when (e) {
        is HttpException -> if (e.code == 401) "Lidarr rejected the API key" else "Lidarr answered HTTP ${e.code}"
        is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.UnknownHostException -> "Lidarr wasn't reachable"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun sameName(a: String, b: String): Boolean {
        val na = TrackMatcher.normalize(a).removePrefix("the ")
        val nb = TrackMatcher.normalize(b).removePrefix("the ")
        return na.isNotEmpty() && na == nb
    }

    private fun songKey(artist: String, title: String): String = LidarrAlbumMatcher.songKey(artist, title)

    companion object {
        private const val TAG = "LidarrRequests"
        const val STATUS_ADDED = "added"
        const val STATUS_PRESENT = "present"
        const val STATUS_NOT_FOUND = "not_found"
        const val STATUS_FAILED = "failed"

        /** Lidarr has been asked to search for the song's album (or it is already getting it). */
        const val SONG_SEARCHING = "searching"
        const val SONG_HAVE = "have"
        const val SONG_NO_ALBUM = "no_album"
        const val SONG_FAILED = "failed"

        private const val CACHE_MS = 10L * 60 * 1000
        private const val RETRY_FAILED_MS = 30L * 60 * 1000
        private const val RETRY_NOT_FOUND_MS = 7L * 24 * 3600 * 1000
        private const val RETRY_NO_ALBUM_MS = 24L * 3600 * 1000

        /** An artist added this recently may still be getting their albums from Lidarr. */
        private const val RECENTLY_ADDED_MS = 10L * 60 * 1000

        /** Each album is searched for at most once in this long (each person's songs from it included). */
        const val ALBUM_SEARCH_MS = 12L * 3600 * 1000
    }
}

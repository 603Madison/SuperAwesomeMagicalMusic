package com.music.player.lidarr

import android.util.Log
import com.music.player.data.LidarrRequestDao
import com.music.player.data.LidarrRequestEntity
import com.music.player.data.LidarrAddedEntity
import com.music.player.data.LidarrAddedDao
import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.player.net.HttpException
import com.music.player.settings.LidarrConfig
import com.music.player.sources.TrackMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException

sealed interface LidarrEvent {
    data class ArtistAdded(val artist: String) : LidarrEvent
    data class ArtistNotFound(val artist: String) : LidarrEvent
    data class Failed(val artist: String, val message: String) : LidarrEvent
    /** Lidarr has downloaded music by an artist it added for you. */
    data class ArtistDownloaded(val artist: String) : LidarrEvent
    /** Lidarr was asked to search for [album], the album with a song that was played. */
    data class SearchingForAlbum(val artist: String, val album: String, val title: String) : LidarrEvent
}

/** Whether the Lidarr server answered the last time the queue was processed. */
sealed interface LidarrReachability {
    data object Unknown : LidarrReachability
    data class Reachable(val at: Long) : LidarrReachability
    data class Unreachable(val at: Long, val reason: String) : LidarrReachability
}

/**
 * When a song has to come from outside Jellyfin, make sure its artist is in Lidarr so the music
 * ends up in the library.
 *
 * Lidarr usually only answers on the home network, so requests are queued in the database and
 * sent whenever the server can be reached: right away when it can, otherwise on the next network
 * change, periodic check or manual retry. For each queued song, its artist is looked up on
 * MusicBrainz and added (monitored, searching for albums) unless Lidarr already has them; then the
 * album in Lidarr with the song is monitored and searched for ([LidarrSongFinder]; each album at
 * most once every [ALBUM_SEARCH_MS]), in the background, as Lidarr may still be fetching a new
 * artist's albums.
 */
class LidarrService(
    private val client: LidarrClient,
    private val config: suspend () -> LidarrConfig,
    private val queue: LidarrRequestDao,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Artists added for you, watched until Lidarr has their music (null: not watched). */
    private val added: LidarrAddedDao? = null,
    private val songs: LidarrSongFinder = LidarrSongFinder(client),
) {
    /** Artists added for you whose music Lidarr hasn't downloaded yet. */
    val waitingForDownloads: Flow<List<LidarrAddedEntity>> = added?.observeAll() ?: kotlinx.coroutines.flow.flowOf(emptyList())

    private var downloadsCheckedAt = 0L

    private val _events = MutableSharedFlow<LidarrEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<LidarrEvent> = _events

    private val _reachability = MutableStateFlow<LidarrReachability>(LidarrReachability.Unknown)
    val reachability: StateFlow<LidarrReachability> = _reachability.asStateFlow()

    val pending: Flow<List<LidarrRequestEntity>> = queue.observeAll()

    private val mutex = Mutex()

    /** Songs ([LidarrAlbumMatcher.songKey]) already dealt with this session, so each is only queued once. */
    private val handled = mutableSetOf<String>()

    /** Normalized names of artists Lidarr couldn't find this session: their other songs aren't asked about. */
    private val unfound = mutableSetOf<String>()

    /** When Lidarr was last asked to search for each album (by its id). */
    private val albumSearchedAt = mutableMapOf<Int, Long>()

    /** When each artist was added for you this session (by their Lidarr id). */
    private val addedAt = mutableMapOf<Int, Long>()
    private var cachedArtists: List<LidarrArtist>? = null
    private var cachedAt = 0L

    /** Fire-and-forget: called when a song that isn't in Jellyfin is played, downloaded or saved. */
    fun onTrackMissingFromJellyfin(track: Track) {
        if (track.source == SourceType.JELLYFIN) return
        scope.launch { request(track) }
    }

    /** Queues [track] (its artist, then its album), then tries to reach Lidarr. */
    suspend fun request(track: Track) {
        val settings = config()
        if (!settings.isConfigured || !settings.autoAddArtists) return
        val name = TrackMatcher.cleanArtist(track.artist).ifBlank { return }
        val artistKey = TrackMatcher.normalize(name)
        if (artistKey.isEmpty()) return
        val key = LidarrAlbumMatcher.songKey(name, track.title)
        if (synchronized(handled) { key in handled || artistKey in unfound }) return
        queue.enqueue(
            LidarrRequestEntity(
                artistKey = key, artistName = name, trackTitle = track.title.ifBlank { null }, trackAlbum = track.album,
                requestedAt = clock(),
            ),
        )
        // Lidarr was just found unreachable (away from home, say): leave it queued rather than
        // trying again for every song. A network change or the queue worker sends it later.
        val reachability = _reachability.value
        if (reachability is LidarrReachability.Unreachable && clock() - reachability.at < RETRY_UNREACHABLE_MS) return
        process()
    }

    /** Fire-and-forget [process], e.g. after a network change. */
    fun processInBackground() {
        scope.launch { runCatching { process() }.onFailure { Log.w(TAG, "Lidarr queue failed", it) } }
    }

    fun remove(artistKey: String) {
        scope.launch { queue.delete(artistKey) }
    }

    /** Sends every queued request if Lidarr can be reached. Returns how many were completed. */
    suspend fun process(): Int = mutex.withLock {
        val settings = config()
        if (!settings.isConfigured) return 0
        val requests = queue.all()
        val watched = added?.all().orEmpty()
        if (requests.isEmpty() && (watched.isEmpty() || clock() - downloadsCheckedAt < DOWNLOAD_CHECK_MS)) return 0

        try {
            client.testConnection(settings)
            _reachability.value = LidarrReachability.Reachable(clock())
        } catch (e: IOException) {
            // Not on the home network (or the server is down): keep everything queued.
            _reachability.value = LidarrReachability.Unreachable(clock(), describe(e))
            return 0
        }

        var completed = 0
        for (request in requests) {
            try {
                val outcome = ensureArtist(settings, request.artistName)
                when (outcome) {
                    is Outcome.Added -> {
                        _events.tryEmit(LidarrEvent.ArtistAdded(outcome.artist.artistName))
                        if (outcome.artist.id > 0) added?.upsert(LidarrAddedEntity(outcome.artist.id, outcome.artist.artistName, clock()))
                    }
                    is Outcome.AlreadyPresent -> Unit
                    Outcome.NotFound -> {
                        _events.tryEmit(LidarrEvent.ArtistNotFound(request.artistName))
                        synchronized(handled) { unfound += TrackMatcher.normalize(request.artistName) }
                    }
                }
                queue.delete(request.artistKey)
                synchronized(handled) { handled += request.artistKey }
                completed++
                val title = request.trackTitle
                when {
                    title == null -> Unit
                    outcome is Outcome.Added -> {
                        synchronized(albumSearchedAt) { addedAt[outcome.artist.id] = clock() }
                        getSongInBackground(settings, outcome.artist, justAdded = true, title, request.trackAlbum)
                    }
                    outcome is Outcome.AlreadyPresent -> {
                        // Lidarr may still be fetching the albums of an artist added a moment ago.
                        val recent = synchronized(albumSearchedAt) { addedAt[outcome.artist.id] }?.let { clock() - it < RECENTLY_ADDED_MS } == true
                        getSongInBackground(settings, outcome.artist, justAdded = recent, title, request.trackAlbum)
                    }
                    else -> Unit
                }
            } catch (e: IOException) {
                val message = e.message ?: e.javaClass.simpleName
                queue.recordFailure(request.artistKey, message, clock())
                if (e !is HttpException) {
                    // The connection dropped: stop and try again later.
                    _reachability.value = LidarrReachability.Unreachable(clock(), message)
                    break
                }
                _events.tryEmit(LidarrEvent.Failed(request.artistName, message))
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                queue.recordFailure(request.artistKey, message, clock())
                _events.tryEmit(LidarrEvent.Failed(request.artistName, message))
            }
        }
        if (_reachability.value is LidarrReachability.Reachable && clock() - downloadsCheckedAt >= DOWNLOAD_CHECK_MS) {
            try {
                checkDownloads(settings)
            } catch (e: IOException) {
                Log.i(TAG, "Couldn't check Lidarr downloads", e)
            }
        }
        completed
    }

    private sealed interface Outcome {
        data class Added(val artist: LidarrArtist) : Outcome
        data class AlreadyPresent(val artist: LidarrArtist) : Outcome
        data object NotFound : Outcome
    }

    /**
     * Finds the album in Lidarr with the song (waiting a while for a new artist's albums), then
     * monitors and searches for it, unless Lidarr has the song or searched for the album lately.
     */
    private fun getSongInBackground(settings: LidarrConfig, artist: LidarrArtist, justAdded: Boolean, title: String, album: String?) {
        if (artist.id <= 0) return
        scope.launch {
            try {
                val match = songs.find(settings, artist.id, title, album, justAdded)
                if (match == null) {
                    Log.i(TAG, "Lidarr has no album by ${artist.artistName} with “$title”")
                    return@launch
                }
                if (match.alreadyHave) return@launch
                val now = clock()
                val claimed = synchronized(albumSearchedAt) {
                    val last = albumSearchedAt[match.album.id]
                    (last == null || now - last >= ALBUM_SEARCH_MS).also { if (it) albumSearchedAt[match.album.id] = now }
                }
                if (!claimed) return@launch
                try {
                    songs.get(settings, match.album)
                } catch (e: IOException) {
                    synchronized(albumSearchedAt) { albumSearchedAt.remove(match.album.id) }
                    throw e
                }
                _events.tryEmit(LidarrEvent.SearchingForAlbum(artist.artistName, match.album.title, title))
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't get “$title” from Lidarr", e)
            }
        }
    }

    private suspend fun ensureArtist(settings: LidarrConfig, creditedArtist: String): Outcome {
        val candidates = listOf(TrackMatcher.cleanArtist(creditedArtist), TrackMatcher.primaryArtist(creditedArtist))
            .filter { it.isNotBlank() }
            .distinctBy(TrackMatcher::normalize)

        val existing = libraryArtists(settings)
        candidates.firstNotNullOfOrNull { name -> existing.firstOrNull { sameName(it.artistName, name) } }
            ?.let { return Outcome.AlreadyPresent(it) }

        val match = candidates.firstNotNullOfOrNull { name ->
            client.lookup(settings, name).firstOrNull { result ->
                result["artistName"]?.jsonPrimitive?.content?.let { sameName(it, name) } == true
            }
        } ?: return Outcome.NotFound

        val added = addWithDefaults(settings, match)
        cachedArtists = existing + added
        return Outcome.Added(added)
    }

    /**
     * Checks on artists added for you: once Lidarr has downloaded some of their music, says so
     * and stops watching. Gives up on an artist after a month (nothing found to download).
     */
    private suspend fun checkDownloads(settings: LidarrConfig) {
        val dao = added ?: return
        downloadsCheckedAt = clock()
        for (artist in dao.all()) {
            val files = try {
                client.trackFileCount(settings, artist.artistId)
            } catch (e: HttpException) {
                continue
            }
            when {
                files == null -> dao.delete(artist.artistId)
                files > 0 -> {
                    _events.tryEmit(LidarrEvent.ArtistDownloaded(artist.artistName))
                    dao.delete(artist.artistId)
                }
                clock() - artist.addedAt > GIVE_UP_MS -> dao.delete(artist.artistId)
            }
        }
    }

    private suspend fun addWithDefaults(settings: LidarrConfig, lookupResult: JsonObject): LidarrArtist {
        val options = client.serverOptions(settings)
        val rootFolder = options.rootFolders.firstOrNull { it.path == settings.rootFolderPath }
            ?: options.rootFolders.firstOrNull()
            ?: error("Lidarr has no root folder configured")
        val qualityProfile = settings.qualityProfileId
            ?: rootFolder.defaultQualityProfileId?.takeIf { it > 0 }
            ?: options.qualityProfiles.firstOrNull()?.id
            ?: error("Lidarr has no quality profile")
        val metadataProfile = settings.metadataProfileId
            ?: rootFolder.defaultMetadataProfileId?.takeIf { it > 0 }
            ?: options.metadataProfiles.firstOrNull()?.id
            ?: error("Lidarr has no metadata profile")
        return client.addArtist(settings, lookupResult, qualityProfile, metadataProfile, rootFolder.path)
    }

    private suspend fun libraryArtists(settings: LidarrConfig): List<LidarrArtist> {
        val now = clock()
        cachedArtists?.takeIf { now - cachedAt < CACHE_MS }?.let { return it }
        return client.artists(settings).also {
            cachedArtists = it
            cachedAt = now
        }
    }

    private fun describe(e: IOException): String = when (e) {
        is HttpException -> if (e.code == 401) "the API key was rejected" else "it answered HTTP ${e.code}"
        is java.net.ConnectException, is java.net.SocketTimeoutException, is java.net.UnknownHostException,
        is java.net.NoRouteToHostException,
        -> "not reachable from this network"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun sameName(a: String, b: String): Boolean {
        val na = TrackMatcher.normalize(a).removePrefix("the ")
        val nb = TrackMatcher.normalize(b).removePrefix("the ")
        return na.isNotEmpty() && na == nb
    }

    private companion object {
        const val TAG = "LidarrService"
        const val CACHE_MS = 10 * 60 * 1000L

        /** How often to ask Lidarr whether added artists' music has arrived. */
        const val DOWNLOAD_CHECK_MS = 15 * 60 * 1000L
        const val GIVE_UP_MS = 30L * 24 * 3600 * 1000

        /** After finding Lidarr unreachable, new requests just wait in the queue this long. */
        const val RETRY_UNREACHABLE_MS = 5 * 60 * 1000L

        /** Each album is searched for at most once in this long. */
        const val ALBUM_SEARCH_MS = 12L * 3600 * 1000

        /** An artist added this recently may still be getting their albums from Lidarr. */
        const val RECENTLY_ADDED_MS = 10L * 60 * 1000
    }
}

package com.music.player.lidarr

import com.music.player.settings.LidarrConfig
import com.music.player.sources.TrackMatcher
import kotlinx.coroutines.delay

/** The album in Lidarr to get for a song that was played. */
data class LidarrSongMatch(
    val album: LidarrAlbum,
    /** The song on [album]; null when the album was only recognised by its title. */
    val track: LidarrTrack?,
    /** Lidarr already has a file for the song (on this album or another). */
    val alreadyHave: Boolean,
)

/**
 * Picks the album in Lidarr that holds a played song: an album with a track of the same title
 * (and the same version: not a live take or a remix of it), preferring the album it was played
 * from, then studio albums over EPs and singles over compilations, live albums and the like, then
 * the earliest. With no such track, an album with the played album's title will do.
 */
object LidarrAlbumMatcher {
    private val RELEASE_SUFFIX = Regex("\\s+-\\s+(single|ep)$", RegexOption.IGNORE_CASE)

    /** The same song by the same artist, whichever service it was played from ("Live" or a remix is another song). */
    fun songKey(artist: String, title: String): String {
        val tags = TrackMatcher.variant(title).sorted().joinToString(" ")
        return listOf(TrackMatcher.normalize(TrackMatcher.cleanArtist(artist)), TrackMatcher.normalizeTitle(title), tags).joinToString("|")
    }

    /** "Song - Single" (YouTube's name for a single) and "OK Computer (Remastered)" -> "song", "ok computer". */
    fun albumKey(title: String): String = TrackMatcher.normalizeTitle(title.trim().replace(RELEASE_SUFFIX, ""))

    fun pick(albums: List<LidarrAlbum>, tracks: List<LidarrTrack>, title: String, album: String?): LidarrSongMatch? {
        val byId = albums.associateBy { it.id }
        val playedAlbum = album?.let(::albumKey)?.takeIf { it.isNotEmpty() }
        val fromPlayedAlbum = { a: LidarrAlbum -> if (playedAlbum != null && albumKey(a.title) == playedAlbum) 0 else 1 }
        val preference = compareBy(fromPlayedAlbum).thenBy(::kind).thenBy { it.releaseDate ?: "9999" }.thenBy { it.id }

        val wanted = TrackMatcher.normalizeTitle(title)
        val onAlbums = if (wanted.isEmpty()) {
            emptyList()
        } else {
            tracks.filter {
                it.albumId in byId && TrackMatcher.normalizeTitle(it.title) == wanted && TrackMatcher.sameVariant(it.title, title)
            }
        }
        val alreadyHave = onAlbums.any { it.hasFile }
        onAlbums.minWithOrNull(compareBy(preference) { byId.getValue(it.albumId) })?.let { track ->
            return LidarrSongMatch(byId.getValue(track.albumId), track, alreadyHave)
        }
        if (playedAlbum == null) return null
        return albums.filter { albumKey(it.title) == playedAlbum }.minWithOrNull(preference)
            ?.let { LidarrSongMatch(it, track = null, alreadyHave = false) }
    }

    /** 0: a studio album; 1: an EP or single; 2: anything else (compilations, live albums, soundtracks…). */
    private fun kind(album: LidarrAlbum): Int {
        if (album.secondaryTypeNames.isNotEmpty()) return 2
        return when (album.albumType?.lowercase()) {
            "album" -> 0
            "ep", "single" -> 1
            else -> 2
        }
    }
}

/**
 * Finds a played song's album in Lidarr ([LidarrAlbumMatcher]) and gets it.
 *
 * After an artist is added, Lidarr fetches their albums and tracks in the background, so for a
 * new artist (or one with no albums yet) the albums are asked for again a few times, after each of
 * [pollDelaysMs], until the song turns up.
 */
class LidarrSongFinder(
    private val client: LidarrClient,
    private val pollDelaysMs: List<Long> = POLL_DELAYS_MS,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun find(config: LidarrConfig, artistId: Int, title: String, album: String?, justAdded: Boolean): LidarrSongMatch? {
        var attempt = 0
        while (true) {
            val albums = client.albums(config, artistId)
            val tracks = if (albums.isEmpty()) emptyList() else client.tracks(config, artistId)
            val match = LidarrAlbumMatcher.pick(albums, tracks, title, album)
            val lastTry = attempt >= pollDelaysMs.size
            // An artist Lidarr has had a while: what's there is all there is.
            val settled = albums.isNotEmpty() && !justAdded
            // Recognised by the album's title alone while the tracks are still coming: wait for them.
            val waitForTracks = match != null && match.track == null && tracks.isEmpty()
            if (lastTry || settled || (match != null && !waitForTracks)) return match
            sleep(pollDelaysMs[attempt++])
        }
    }

    /** Monitors [album] if it isn't, then starts Lidarr's search for it. */
    suspend fun get(config: LidarrConfig, album: LidarrAlbum) {
        if (!album.monitored) client.monitorAlbums(config, listOf(album.id))
        client.searchAlbums(config, listOf(album.id))
    }

    companion object {
        /** About three minutes in all. */
        val POLL_DELAYS_MS: List<Long> = listOf(10_000L, 10_000L, 15_000L, 15_000L) + List(7) { 20_000L }
    }
}

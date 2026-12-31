package com.music.server.discover

import com.music.player.model.SourceType
import com.music.player.net.AppJson
import com.music.player.net.fetchString
import com.music.player.sources.TrackMatcher
import com.music.server.music.ApiTrack
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * What Deezer's public catalog knows about music: which artists are like which, their best-known
 * songs, and a song's cover and length. Only names are asked about (no account, and nothing about
 * who's asking); the songs themselves play from the person's own sources.
 */
class Deezer(private val http: OkHttpClient, private val base: String = BASE) {
    data class Artist(val id: Long, val name: String)

    /** A song as Deezer lists it. */
    data class Song(val id: Long, val title: String, val artist: String, val album: String?, val durationMs: Long?, val cover: String?) {
        fun toTrack() = ApiTrack(SourceType.SIRIUSXM, songId(id), title, artist, album, durationMs, cover?.let(::coverUrl))
    }

    private val pace = Mutex()
    private var nextAt = 0L

    suspend fun artist(name: String): Artist? {
        val found = list("search/artist", "q" to name, "limit" to "8").mapNotNull { it.artist() }
        val same = found.filter { TrackMatcher.normalize(it.name) == TrackMatcher.normalize(name) }
        return same.firstOrNull() ?: found.firstOrNull { TrackMatcher.isSameArtist(it.name, name) }
    }

    /** Artists like [artist], the most alike first. */
    suspend fun related(artist: Artist, limit: Int = 20): List<Artist> = list("artist/${artist.id}/related", "limit" to "$limit").mapNotNull { it.artist() }

    suspend fun topSongs(artist: Artist, limit: Int = 10): List<Song> = list("artist/${artist.id}/top", "limit" to "$limit").mapNotNull { it.song() }

    /** The recording of [title] by [artist] people know: not a live take, a cover version or a remix, when there's the original. */
    suspend fun find(title: String, artist: String): Song? {
        val main = TrackMatcher.primaryArtist(artist).split(FIRST_ARTIST).first().trim()
        val wanted = TrackMatcher.normalizeTitle(title)
        fun best(songs: List<Song>) = songs
            .filter { TrackMatcher.normalizeTitle(it.title) == wanted && TrackMatcher.isSameArtist(it.artist, main) }
            .minByOrNull { TrackMatcher.variant(it.title).size }
        return best(songs("artist:\"$main\" track:\"${TrackMatcher.searchTitle(title)}\"")) ?: best(songs("$main ${TrackMatcher.searchTitle(title)}"))
    }

    private suspend fun songs(query: String) = list("search", "q" to query, "limit" to "15").mapNotNull { it.song() }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull

    private fun JsonObject.artist(): Artist? = Artist(number("id") ?: return null, text("name") ?: return null)

    private fun JsonObject.song(): Song? {
        val album = get("album") as? JsonObject
        return Song(
            id = number("id") ?: return null,
            title = text("title") ?: return null,
            artist = (get("artist") as? JsonObject)?.text("name") ?: return null,
            album = album?.text("title"),
            durationMs = number("duration")?.takeIf { it > 0 }?.times(1000),
            cover = album?.text("md5_image")?.takeIf { it.matches(COVER) },
        )
    }

    private suspend fun list(path: String, vararg params: Pair<String, String>): List<JsonObject> {
        val url = "$base$path".toHttpUrl().newBuilder().apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }.build()
        repeat(ATTEMPTS) { attempt ->
            // It takes 50 questions in 5 seconds from one address: these are spaced out to fit.
            pace.withLock {
                val now = System.currentTimeMillis()
                if (nextAt > now) delay(nextAt - now)
                nextAt = System.currentTimeMillis() + SPACING_MS
            }
            val json = AppJson.parseToJsonElement(http.fetchString(Request.Builder().url(url).build())) as? JsonObject
                ?: throw IOException("Deezer sent something unexpected")
            val error = json["error"] as? JsonObject ?: return (json["data"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            if (error.number("code") != QUOTA) throw IOException("Deezer: ${error.text("message")}")
            delay(1_500L * (attempt + 1))
        }
        throw IOException("Deezer is busy")
    }

    companion object {
        const val BASE = "https://api.deezer.com/"
        private const val ATTEMPTS = 4
        private const val SPACING_MS = 120L
        private const val QUOTA = 4L
        private val COVER = Regex("[0-9a-f]{32}")
        private val FIRST_ARTIST = Regex("\\s+(?:&|and|with|x|vs\\.?)\\s+", RegexOption.IGNORE_CASE)

        /**
         * A song known by name, rather than on one of the person's sources: "song:…" ones are
         * found in their sources when played, like songs saved from the radio.
         */
        fun songId(id: Long) = "song:dz-$id"

        fun coverUrl(cover: String) = "https://cdn-images.dzcdn.net/images/cover/$cover/500x500-000000-80-0-0.jpg"
    }
}

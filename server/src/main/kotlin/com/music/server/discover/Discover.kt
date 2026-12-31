package com.music.server.discover

import com.music.player.CoreLog
import com.music.player.sources.TrackMatcher
import com.music.server.ApiError
import com.music.server.Services
import com.music.server.auth.User
import com.music.server.db.Database
import com.music.server.music.ApiTrack
import com.music.server.playlists.PlaylistStore
import com.music.server.radio.Rotation
import com.music.server.radio.StationKind
import com.music.server.radio.Taste
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * A playlist the server makes, rather than one the person keeps: [kind] says which sort
 * ("personal", "decade" or "year"). Clients show the [artwork] of its songs as its cover, or,
 * when it has a [badge] ("80s"), that on a tile of its [colors].
 */
@Serializable
data class CuratedSummary(
    val id: String,
    val name: String,
    val description: String,
    val kind: String,
    /** How many songs; null when they haven't been picked yet. */
    val count: Int? = null,
    val durationMs: Long? = null,
    val artwork: List<String> = emptyList(),
    val badge: String? = null,
    val colors: List<String> = emptyList(),
)

@Serializable
data class CuratedSection(val title: String, val playlists: List<CuratedSummary>)

@Serializable
data class CuratedPlaylist(val summary: CuratedSummary, val tracks: List<ApiTrack>)

/** The lists picked for each person, kept until it's time for new ones. */
class CuratedStore(private val db: Database) {
    data class Kept(val madeAt: Long, val tracks: List<ApiTrack>)

    suspend fun get(userId: String, id: String): Kept? = db.tx {
        one("SELECT made_at, tracks FROM curated WHERE user_id = ? AND id = ?", userId, id) {
            Kept(it.long("made_at"), PlaylistStore.TrackJson.decodeFromString(Tracks, it.string("tracks")))
        }
    }

    suspend fun put(userId: String, id: String, kept: Kept) = db.tx {
        update(
            "INSERT OR REPLACE INTO curated (user_id, id, made_at, tracks) VALUES (?, ?, ?, ?)",
            userId, id, kept.madeAt, PlaylistStore.TrackJson.encodeToString(Tracks, kept.tracks),
        )
        // Mixes of artists they've moved on from.
        update("DELETE FROM curated WHERE user_id = ? AND made_at < ?", userId, kept.madeAt - FORGET_MS)
    }

    private companion object {
        val Tracks = ListSerializer(ApiTrack.serializer())
        const val FORGET_MS = 60 * Taste.DAY_MS
    }
}

/**
 * The Discover page: playlists made for each person from what they listen to and like (some of
 * them with artists they've never heard), and the top hits of every year and decade.
 */
class Discover(private val services: Services, private val deezer: Deezer, charts: Charts? = null) {
    val charts = charts ?: Charts(services.http, deezer, services.config.dataDir.resolve("charts"), services.clock)
    private val store = CuratedStore(services.db)
    private val making = ConcurrentHashMap<String, Mutex>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** The playlists made for each person: how long one lasts, and what it's called. */
    private enum class Personal(val id: String, val title: String, val description: String, val days: Int) {
        DAILY("daily-mix", "Daily mix", "Your favourites and a few new finds, mixed fresh every day", 1),
        REPEAT("on-repeat", "On repeat", "What you can't stop playing right now", 1),
        REWIND("rewind", "Rewind", "Songs you loved and haven't played in a while", 1),
        DISCOVERY("discovery", "Deeper cuts", "Songs you haven't heard, from artists you love", 7),
        NEW_ARTISTS("new-artists", "New artists for you", "Artists you've never played, picked from the ones you love. New every week", 7),
    }

    /** Everything on the Discover page. Lists not picked yet are started on in the background. */
    suspend fun page(user: User): List<CuratedSection> {
        val taste = services.personalRadio.taste(user)
        val forYou = if (taste.isEmpty) emptyList() else {
            Personal.entries.map { it.id } + mixArtists(taste).map(::mixId)
        }
        val made = forYou.mapNotNull { id ->
            val kept = store.get(user.id, id)
            if (kept == null || isOld(id, kept)) services.scope.launch { runCatching { tracks(user, id) } }
            // Picked, and there was nothing for it (not enough listening yet): not shown.
            if (kept != null && kept.tracks.isEmpty()) null else summary(user, id, kept?.tracks)
        }
        val years = charts.years
        return listOf(
            CuratedSection("Made for you", made),
            CuratedSection("Through the decades", decades().asReversed().map(::decadeSummary)),
            CuratedSection("Year by year", years.filter { it >= FIRST_YEAR_SHOWN }.asReversed().map(::yearSummary)),
        ).filter { it.playlists.isNotEmpty() }
    }

    suspend fun playlist(user: User, id: String): CuratedPlaylist {
        HITS_YEAR.matchEntire(id)?.let { m ->
            val year = m.groupValues[1].toInt()
            val songs = charts.year(year).ifEmpty { throw ApiError.notFound("There's no chart for $year") }.map { it.toTrack() }
            return CuratedPlaylist(yearSummary(year), songs)
        }
        HITS_DECADE.matchEntire(id)?.let { m ->
            val decade = m.groupValues[1].toInt()
            val songs = charts.decade(decade).ifEmpty { throw ApiError.notFound("There are no charts for the ${decade}s") }.map { it.toTrack() }
            return CuratedPlaylist(decadeSummary(decade), songs)
        }
        val tracks = tracks(user, id)
        return CuratedPlaylist(summary(user, id, tracks) ?: throw ApiError.notFound("There's no such playlist"), tracks)
    }

    /**
     * The curated playlists [query] could mean: "2014", "80s hits", "the nineties", "top hits",
     * "rewind"… None for a query with other things in it ("Blink 182 1999 live").
     */
    fun search(user: User, query: String): List<CuratedSummary> {
        val words = TrackMatcher.normalize(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val rest = words.filter { it !in HIT_WORDS }
        val years = charts.years
        if (rest.isEmpty()) {
            // "top hits", "best songs": this year's, then the decades. (Not for a lone "the" or "best".)
            if (words.none { it in setOf("hits", "billboard", "charts", "chart", "decades") }) return emptyList()
            return listOfNotNull(years.lastOrNull()?.let(::yearSummary)) + decades().asReversed().map(::decadeSummary)
        }
        val one = rest.singleOrNull()
        val year = one?.toIntOrNull()?.takeIf { it in years }
        if (year != null) return listOf(yearSummary(year), decadeSummary(year / 10 * 10))
        val decade = rest.joinToString("").let(::decadeOf)?.takeIf { it in decades() }
        if (decade != null) return listOf(decadeSummary(decade)) + years.filter { it / 10 * 10 == decade }.map(::yearSummary)
        val wanted = words.joinToString(" ")
        if (wanted.length < 3) return emptyList()
        return Personal.entries
            .filter { list -> TrackMatcher.normalize(list.title).let { it.startsWith(wanted) || " $wanted" in it } || (wanted == "discover" || wanted == "discovery") }
            .mapNotNull { summary(user, it.id, null) }
    }

    // ---- Charts ----

    private fun decades(): List<Int> = charts.years.map { it / 10 * 10 }.distinct()

    private fun decadeOf(text: String): Int? {
        DECADE_WORDS[text]?.let { return it }
        val digits = DECADE.matchEntire(text)?.groupValues?.get(1)?.toInt() ?: return null
        return when {
            digits >= 1900 -> digits
            digits >= 50 -> 1900 + digits
            digits <= 20 -> 2000 + digits
            else -> null
        }
    }

    private fun yearSummary(year: Int): CuratedSummary {
        val songs = charts.year(year)
        return CuratedSummary(
            "hits-$year", "$year top hits", "The ${songs.size} biggest songs of $year, from Billboard's year-end chart", "year",
            songs.size, songs.sumOf { (it.seconds ?: 0) * 1000L }, covers(songs), "$year", COLORS[year % COLORS.size],
        )
    }

    private fun decadeSummary(decade: Int): CuratedSummary {
        val songs = charts.decade(decade)
        val short = if (decade < 2000) "${decade % 100}s" else "${decade}s"
        return CuratedSummary(
            "hits-${decade}s", "${decade}s top hits", "The biggest songs of every year of the ${decade}s, from Billboard's charts", "decade",
            songs.size, songs.sumOf { (it.seconds ?: 0) * 1000L }, covers(songs), short, COLORS[decade / 10 % COLORS.size],
        )
    }

    private fun covers(songs: List<ChartSong>) = songs.asSequence().mapNotNull { it.cover }.distinct().take(4).map(Deezer::coverUrl).toList()

    // ---- Made for each person ----

    private fun mixArtists(taste: Taste) = taste.artists.take(MIXES).map { it.first }

    private fun summary(user: User, id: String, tracks: List<ApiTrack>?): CuratedSummary? {
        val list = Personal.entries.firstOrNull { it.id == id }
        val artist = mixArtist(id)
        val (name, description) = when {
            list != null -> list.title to list.description
            artist != null -> "$artist mix" to "$artist, and others like them: some you know, some you don't"
            else -> return null
        }
        return CuratedSummary(
            id, name, description, "personal",
            tracks?.size, tracks?.sumOf { it.durationMs ?: 0 },
            tracks.orEmpty().asSequence().mapNotNull { it.artworkUrl }.distinct().take(4).toList(),
            colors = COLORS[Math.floorMod(id.hashCode(), COLORS.size)],
        )
    }

    private fun periodMs(id: String, empty: Boolean): Long = when {
        // There was nothing to pick from: looked at again soon, as they listen.
        empty -> 60 * 60_000L
        else -> (Personal.entries.firstOrNull { it.id == id }?.days ?: MIX_DAYS) * Taste.DAY_MS
    }

    /** Whether it's time for new songs: a day (or a week) after the last ones, by the calendar so it's in the morning. */
    private fun isOld(id: String, kept: CuratedStore.Kept): Boolean {
        val period = periodMs(id, kept.tracks.isEmpty())
        return if (kept.tracks.isEmpty()) services.clock() - kept.madeAt > period
        else (services.clock() - NEW_AT_MS) / period != (kept.madeAt - NEW_AT_MS) / period
    }

    /** The songs on one of the person's lists: as picked already, or picked now. */
    private suspend fun tracks(user: User, id: String): List<ApiTrack> {
        if (Personal.entries.none { it.id == id } && mixArtist(id) == null) throw ApiError.notFound("There's no such playlist")
        store.get(user.id, id)?.takeIf { !isOld(id, it) }?.let { return it.tracks }
        val key = "${user.id}|$id"
        return making.getOrPut(key) { Mutex() }.withLock {
            val kept = store.get(user.id, id)
            if (kept != null && !isOld(id, kept)) return kept.tracks
            // The catalog didn't answer a moment ago: the old songs stay for now.
            val failed = failedAt[key]?.let { services.clock() - it < RETRY_MS } == true
            if (failed && kept != null) return kept.tracks
            try {
                val taste = services.personalRadio.taste(user)
                val songs = make(user, id, taste, kept?.tracks.orEmpty()).distinctBy { Taste.songKeyOf(it) }.filter { Taste.songKeyOf(it) !in taste.disliked }
                store.put(user.id, id, CuratedStore.Kept(services.clock(), songs))
                failedAt.remove(key)
                songs
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLog.w(TAG, "Couldn't pick songs for $id: ${e.message}")
                failedAt[key] = services.clock()
                kept?.tracks ?: throw if (e is ApiError) e else ApiError.upstream("Couldn't pick songs just now: try again in a minute")
            }
        }
    }

    private suspend fun make(user: User, id: String, taste: Taste, before: List<ApiTrack>): List<ApiTrack> {
        if (taste.isEmpty) return emptyList()
        val random = Random(services.clock() / Taste.DAY_MS * 31 + "${user.id}$id".hashCode())
        return when (Personal.entries.firstOrNull { it.id == id }) {
            Personal.REPEAT -> taste.pool(Rotation.POWER, emptyList()).map { it.track }.take(50)
            Personal.REWIND -> taste.pool(Rotation.RECURRENT, emptyList())
                // The best loved, in a different order (and with different ones let in) each day.
                .sortedByDescending { it.weight * (0.5 + random.nextDouble()) }.take(50).map { it.track }
            Personal.DAILY -> {
                val known = services.personalRadio.lineup(user, StationKind.MINE, 100)
                known.shuffled(random).take(50)
            }
            Personal.DISCOVERY -> interleave(services.personalRadio.newFromLoved(user).groupBy { Taste.artistKeyOf(it.artist) }.values.map { it.shuffled(random) }).take(50)
            Personal.NEW_ARTISTS -> newArtists(user, taste, before)
            null -> mix(mixArtist(id)!!, taste, random)
        }
    }

    /**
     * Songs by artists the person has never played (in all their history), chosen by how many of
     * the artists they love they're like, and how loved those are. Last week's make way.
     */
    private suspend fun newArtists(user: User, taste: Taste, before: List<ApiTrack>): List<ApiTrack> = coroutineScope {
        val heard = services.history.artists(user.id).mapTo(HashSet(), Taste::artistKeyOf) + taste.songs.values.map { it.artistKey }
        val loved = taste.artists.take(LOVED)
        val best = loved.firstOrNull()?.second?.coerceAtLeast(0.01) ?: return@coroutineScope emptyList()
        val related = loved.map { (name, score) -> async { (score / best) to deezer.artist(name)?.let { deezer.related(it) }.orEmpty() } }.awaitAll()
        val scores = HashMap<Long, Double>()
        val artists = HashMap<Long, Deezer.Artist>()
        for ((weight, alike) in related) alike.forEachIndexed { rank, artist ->
            if (Taste.artistKeyOf(artist.name) in heard) return@forEachIndexed
            artists[artist.id] = artist
            scores.merge(artist.id, (0.3 + weight) / (rank + 4), Double::plus)
        }
        val lastWeek = before.mapTo(HashSet()) { Taste.artistKeyOf(it.artist) }
        val chosen = artists.values
            .sortedWith(compareBy<Deezer.Artist> { Taste.artistKeyOf(it.name) in lastWeek }.thenByDescending { scores[it.id] })
            .take(NEW_ARTISTS)
        interleave(chosen.map { artist -> async { songsBy(artist, 2) } }.awaitAll())
    }

    /** [name]'s songs with those of artists like them, taking turns; the person's own copies where they have them. */
    private suspend fun mix(name: String, taste: Taste, random: Random): List<ApiTrack> = coroutineScope {
        val artist = deezer.artist(name) ?: return@coroutineScope emptyList()
        val alike = deezer.related(artist).take(14)
        val own = songsBy(artist, 15).shuffled(random)
        val others = interleave(alike.map { async { songsBy(it, 3).shuffled(random) } }.awaitAll())
        val mixed = mutableListOf<ApiTrack>()
        val (a, b) = own.iterator() to others.iterator()
        while (a.hasNext() || b.hasNext()) {
            if (a.hasNext()) mixed += a.next()
            repeat(2) { if (b.hasNext()) mixed += b.next() }
        }
        mixed.map { song -> taste.known(Taste.songKeyOf(song))?.track ?: song }.take(50)
    }

    /** [artist]'s best-known songs: their own ones, each once. */
    private suspend fun songsBy(artist: Deezer.Artist, count: Int): List<ApiTrack> =
        deezer.topSongs(artist, count * 2 + 4).filter { TrackMatcher.isSameArtist(it.artist, artist.name) }
            .distinctBy { TrackMatcher.normalizeTitle(it.title) }.take(count).map { it.toTrack() }

    companion object {
        private const val TAG = "Discover"

        /** The year playlists on the page start here (earlier ones are found by searching, and in their decades). */
        const val FIRST_YEAR_SHOWN = 2000
        private const val MIXES = 5
        private const val MIX_DAYS = 3
        private const val LOVED = 15
        private const val NEW_ARTISTS = 25
        private const val RETRY_MS = 5 * 60_000L

        /** New lists come at 9:00 UTC: early morning in the Americas, morning in Europe. */
        private const val NEW_AT_MS = 9 * 60 * 60_000L

        private val HITS_YEAR = Regex("hits-(\\d{4})")
        private val HITS_DECADE = Regex("hits-(\\d{3}0)s")
        private val DECADE = Regex("((?:19|20)?\\d0)s")
        private val HIT_WORDS = setOf(
            "top", "hit", "hits", "song", "songs", "music", "best", "biggest", "greatest", "of", "the", "from", "in", "year", "playlist", "playlists",
            "billboard", "chart", "charts", "popular", "100", "decades", "decade", "s",
        )
        private val DECADE_WORDS = mapOf(
            "fifties" to 1950, "sixties" to 1960, "seventies" to 1970, "eighties" to 1980, "nineties" to 1990, "noughties" to 2000, "aughts" to 2000,
        )

        /** Two colours each, for the covers that are a year or a decade. */
        private val COLORS = listOf(
            listOf("#5B3FD1", "#B03FB8"), listOf("#0E7C9B", "#3F5BD1"), listOf("#B4471A", "#B52B62"), listOf("#0F8A63", "#0E7C9B"),
            listOf("#8E2FA8", "#D1436B"), listOf("#A8590F", "#C23B3B"), listOf("#2F6FA8", "#6A3FD6"), listOf("#3D7A2A", "#0F8A7A"),
            listOf("#B52B62", "#6A3FD6"), listOf("#8A6A0F", "#B4471A"),
        )

        fun mixId(artist: String) = "mix-" + Base64.getUrlEncoder().withoutPadding().encodeToString(artist.toByteArray())

        fun mixArtist(id: String): String? = id.takeIf { it.startsWith("mix-") && it.length < 300 }?.let {
            runCatching { String(Base64.getUrlDecoder().decode(it.removePrefix("mix-"))) }.getOrNull()?.takeIf { name -> name.isNotBlank() }
        }

        /** Each list's first, then each one's second, and so on. */
        fun <T> interleave(lists: List<List<T>>): List<T> =
            (0 until (lists.maxOfOrNull { it.size } ?: 0)).flatMap { i -> lists.mapNotNull { it.getOrNull(i) } }
    }
}

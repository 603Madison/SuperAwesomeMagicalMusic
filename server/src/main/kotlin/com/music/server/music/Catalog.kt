package com.music.server.music

import com.music.player.CoreLog
import com.music.player.model.Track
import com.music.player.quality.StreamQuality
import com.music.player.sources.MusicLibrary
import com.music.player.sources.SourceStream
import com.music.player.sources.SourceUnavailableException
import com.music.player.sources.youtube.YouTubeMusicSource
import com.music.server.ApiError
import com.music.server.auth.User
import com.music.server.sources.SourceKind
import com.music.server.sources.SourceRegistry
import com.music.server.sources.SourceStore
import com.music.server.sources.StoredSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class SearchGroup(
    val sourceId: String,
    val sourceName: String,
    val kind: SourceKind,
    val tracks: List<ApiTrack>,
    val error: String? = null,
)

/** The copy picked to play for a song: possibly another source's copy of it. */
data class Resolution(val source: StoredSource, val track: Track, val stream: SourceStream)

/**
 * A person's music across their sources: picking where a song plays from, by the same rules as
 * the Standalone app:
 *
 *  1. Libraries (Jellyfin, Subsonic servers) first: a song from any service is looked for there.
 *  2. Not in any library: Lidarr is asked to get the artist (if set up).
 *  3. Otherwise a streaming service: the song's own first, then the others. With [thorough]
 *     every service is asked at once and the best copy within the bitrate cap wins; without,
 *     the first copy within the cap does (fewer round trips on a slow link).
 *  4. A copy over the cap (Qobuz can't go below 320 kbps) only when nothing fits.
 */
class Catalog(
    private val store: SourceStore,
    private val registry: SourceRegistry,
    private val lidarr: LidarrRequests,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Every library's songs, so a song's library copy is found without searching (see [LibraryIndex]). */
    private val index: LibraryIndex? = null,
) {
    private val streams = ConcurrentHashMap<String, Pair<Long, SourceStream>>()

    /** Songs a library was searched for lately and didn't have, by library and song: when. */
    private val misses = ConcurrentHashMap<String, Long>()

    /** Songs found ahead of being played ([prepare]), by person, song and quality: when, and where. */
    private val prepared = ConcurrentHashMap<String, Pair<Long, Resolution>>()

    /**
     * Finds [wanted] for [user] before it's asked for (it's coming up in their queue), comparing
     * every service, so that when it's played, [resolve] answers at once. Doesn't ask Lidarr for
     * it: that's for songs actually played.
     */
    suspend fun prepare(user: User, wanted: Track, via: String?, quality: StreamQuality) {
        val key = preparedKey(user, wanted, via, quality)
        // Found lately: kept as it is (looked for again once it's half way to being let go of).
        prepared[key]?.let { (at, _) -> if (clock() - at < PREPARED_MS / 2) return }
        // YouTube is turning requests away: only what's being played is asked for until it stops.
        val fromLibrary = store.activeFor(user).any { it.id == via && it.kind.isLibrary }
        if (!fromLibrary && store.activeFor(user).any { (registry.music(it) as? YouTubeMusicSource)?.refusing == true }) return
        val found = resolve(user, wanted, via, quality, thorough = true, requestMissing = false)
        val now = clock()
        if (prepared.size > 20_000) prepared.entries.removeIf { now - it.value.first >= PREPARED_MS }
        prepared[key] = now to found
    }

    private fun preparedKey(user: User, wanted: Track, via: String?, quality: StreamQuality) =
        "${user.id}|${wanted.key}|$via|${quality.toStored()}"

    suspend fun resolve(
        user: User,
        wanted: Track,
        via: String?,
        quality: StreamQuality,
        thorough: Boolean,
        requestMissing: Boolean = true,
    ): Resolution = coroutineScope {
        // Songs heard on SiriusXM are found in the person's sources like any other; live streams aren't.
        if (wanted.isLive) throw ApiError.badRequest("Live radio doesn't play through this")
        // Found ahead of time (it was next in the queue): used once, so asking again looks afresh.
        prepared.remove(preparedKey(user, wanted, via, quality))?.let { (at, found) ->
            if (clock() - at < PREPARED_MS && store.activeFor(user).any { it.id == found.source.id && it.updatedAt == found.source.updatedAt }) {
                return@coroutineScope found
            }
        }
        val sources = store.activeFor(user)
        val errors = mutableListOf<String>()
        val started = clock()
        val took = java.util.Collections.synchronizedList(mutableListOf<String>())
        fun since(at: Long) = "${(clock() - at) / 100 / 10.0} s"

        val libraries = sources.filter { it.kind.isLibrary }.sortedByDescending { it.id == via }
        // 3, ahead of time: a streaming service's song that isn't in a library will be played from
        // a service, so that's looked for while the libraries are searched, not after. (The
        // library's copy still wins when there is one: this one's then just dropped.)
        val fromLibrary = libraries.any { it.id == via && wanted.source == registry.music(it)?.type }
        // (Not when a library's index already has it: that copy plays.)
        val indexed = libraries.any { index?.lookUp(it, wanted) is LibraryIndex.Answer.Found }
        val ahead = if (!fromLibrary && !indexed && libraries.isNotEmpty()) async { onServices(sources, wanted, via, quality, thorough, errors, took) } else null

        // 1. Libraries, the one the song came from first.
        var missingFromLibraries = true
        for (library in libraries) {
            val music = registry.music(library) as? MusicLibrary ?: continue
            val own = wanted.source == music.type && via == library.id
            val known = if (own) null else index?.lookUp(library, wanted) ?: LibraryIndex.Answer.Unknown
            val missKey = "${library.id}|${library.updatedAt}|${wanted.key}"
            // No index for it yet, and searched for lately and not there: not searched again (a
            // library search can be slow). With an index, the index answers instead.
            if (known == LibraryIndex.Answer.Unknown && misses[missKey]?.let { clock() - it < MISS_MS } == true) continue
            val at = clock()
            try {
                val copy = when (known) {
                    null -> wanted
                    is LibraryIndex.Answer.Found -> known.track
                    LibraryIndex.Answer.Missing -> null
                    LibraryIndex.Answer.Unknown -> music.lookUp(wanted)
                }
                if (copy != null) {
                    ahead?.cancel()
                    took += "${library.name} ${since(at)} (found)"
                    return@coroutineScope Resolution(library, copy, streamOf(library, copy.sourceId, quality)).also { logSlow(wanted, started, took) }
                }
                took += "${library.name} ${since(at)} (not there${if (known == LibraryIndex.Answer.Missing) ", by its index" else ""})"
                if (misses.size > 10_000) misses.clear()
                misses[missKey] = clock()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The library couldn't be asked, so the song isn't known to be missing.
                missingFromLibraries = false
                took += "${library.name} ${since(at)} (failed)"
                synchronized(errors) { errors += "${library.name}: ${e.message ?: e.javaClass.simpleName}" }
                CoreLog.w(TAG, "${library.name} failed for ${wanted.key}", e)
            }
        }
        // 2. Lidarr.
        if (missingFromLibraries && requestMissing) lidarr.request(user, wanted)

        // 3. Streaming services: the song's own first.
        val candidates = ahead?.await() ?: onServices(sources, wanted, via, quality, thorough, errors, took)
        logSlow(wanted, started, took)
        // 4. Best within the cap, else anything.
        candidates.filter { it.stream.withinCap }.maxByOrNull { it.stream.kbps ?: 0 }?.let { return@coroutineScope it }
        candidates.firstOrNull()?.let { return@coroutineScope it }
        throw ApiError.upstream(
            if (errors.isEmpty()) "\"${wanted.title}\" isn't available from any of your sources"
            else "Couldn't play \"${wanted.title}\": ${errors.joinToString("; ")}",
        )
    }

    /**
     * The copies the streaming services have: with [thorough], every service asked at once;
     * without, the song's own service first and the next only if that had nothing within the cap.
     */
    private suspend fun onServices(
        sources: List<StoredSource>,
        wanted: Track,
        via: String?,
        quality: StreamQuality,
        thorough: Boolean,
        errors: MutableList<String>,
        took: MutableList<String>,
    ): List<Resolution> {
        val services = sources.filter { it.kind.isOnDemand && !it.kind.isLibrary }
            .sortedWith(compareByDescending<StoredSource> { it.id == via }.thenByDescending { it.kind.type == wanted.source })
        suspend fun timed(service: StoredSource): Resolution? {
            val at = clock()
            return attempt(service, wanted, quality, errors).also {
                took += "${service.name} ${(clock() - at) / 100 / 10.0} s (${if (it == null) "nothing" else "found"})"
            }
        }
        return if (thorough) {
            coroutineScope { services.map { async { timed(it) } }.awaitAll().filterNotNull() }
        } else {
            buildList {
                for (service in services) {
                    val found = timed(service) ?: continue
                    add(found)
                    if (found.stream.withinCap) break
                }
            }
        }
    }

    /** Says where the time went when finding a song was slow, so a slow source shows in the log. */
    private fun logSlow(wanted: Track, started: Long, took: List<String>) {
        val ms = clock() - started
        if (ms >= SLOW_MS) CoreLog.i(TAG, "Finding \"${wanted.title}\" took ${ms / 100 / 10.0} s: ${synchronized(took) { took.joinToString(", ") }}")
    }

    private suspend fun attempt(source: StoredSource, wanted: Track, quality: StreamQuality, errors: MutableList<String>): Resolution? = try {
        val music = registry.music(source)
        music?.findMatch(wanted)?.let { copy ->
            try {
                Resolution(source, copy, streamOf(source, copy.sourceId, quality))
            } catch (e: ApiError) {
                // YouTube often has a song more than once: one it won't play may play as another.
                // (Not while it's turning everything away: asking for more makes that worse.)
                if (music !is YouTubeMusicSource || music.refusing) throw e
                val other = music.another(wanted, not = copy.sourceId) ?: throw e
                CoreLog.i(TAG, "YouTube wouldn't play ${copy.sourceId} (${e.message}); playing ${other.sourceId} instead")
                Resolution(source, other, streamOf(source, other.sourceId, quality))
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        synchronized(errors) { errors += "${source.name}: ${e.message ?: e.javaClass.simpleName}" }
        CoreLog.w(TAG, "${source.name} failed for ${wanted.key}", e)
        null
    }

    /**
     * The stream for [sourceId] on [source] at [quality]. Kept for a while, since a player fetches
     * a song in several pieces; [fresh] asks again (the kept address stopped working).
     */
    suspend fun streamOf(source: StoredSource, sourceId: String, quality: StreamQuality, fresh: Boolean = false): SourceStream {
        val key = "${source.id}|${source.updatedAt}|$sourceId|${quality.toStored()}"
        val now = clock()
        if (!fresh) streams[key]?.let { (at, stream) -> if (now - at < STREAM_CACHE_MS) return stream }
        val music = registry.music(source) ?: throw ApiError.badRequest("${source.name} doesn't play songs")
        if (fresh) music.forget(sourceId)
        val stream = try {
            music.stream(sourceId, quality)
        } catch (e: SourceUnavailableException) {
            throw ApiError.upstream(e.message ?: "Not available")
        }
        if (streams.size > 2_000) streams.entries.removeIf { now - it.value.first > STREAM_CACHE_MS }
        streams[key] = now to stream
        return stream
    }

    private companion object {
        const val TAG = "Catalog"

        /** Streaming services' addresses last a few hours; this is well inside that. */
        const val STREAM_CACHE_MS = 15L * 60 * 1000

        /** A song found ahead of time is kept this long for when it's played (well inside [STREAM_CACHE_MS]). */
        const val PREPARED_MS = 10L * 60 * 1000

        /** How long a song a library didn't have isn't looked for there again (it may be added). */
        const val MISS_MS = 6L * 60 * 60 * 1000

        /** Finding a song taking longer than this is logged, with where the time went. */
        const val SLOW_MS = 3_000L
    }
}

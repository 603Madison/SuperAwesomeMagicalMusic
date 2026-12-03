package com.music.server.music

import com.music.player.model.Track
import com.music.player.sources.MusicLibrary
import com.music.player.sources.TrackMatcher
import com.music.server.sources.SourceRegistry
import com.music.server.sources.SourceStore
import com.music.server.sources.StoredSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Every song in each library (Jellyfin, a Subsonic server), kept in memory, so "is this song in
 * the library?" is answered here at once rather than by searching the library: before playing a
 * song from a streaming service, the server looks for the person's own copy, and a library's
 * search can take seconds.
 *
 * The index is the library's songs by title, as [TrackMatcher] compares them (a match must have
 * the same title once tidied), so a look-up is one map read and [TrackMatcher.bestMatch] over a
 * handful of songs. It's made by going through the library a page at a time, soon after the
 * server starts and then every half hour, and again when a library's settings change. Until a
 * library's index is ready (or after it failed), [lookUp] says it doesn't know, and the library
 * is searched as before.
 */
class LibraryIndex(
    private val store: SourceStore,
    private val registry: SourceRegistry,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** One library's songs, as of [builtAt], for the version of the source it was made from. */
    private class Snapshot(val version: Long, val builtAt: Long, val byTitle: Map<String, List<Track>>, val size: Int)

    /** What the index says about a song in one library. */
    sealed interface Answer {
        data class Found(val track: Track) : Answer

        data object Missing : Answer

        /** No index for that library yet (or it's out of date): it has to be asked. */
        data object Unknown : Answer
    }

    private val snapshots = ConcurrentHashMap<String, Snapshot>()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Keeps the indexes up to date in the background. */
    fun start() {
        scope.launch {
            delay(START_DELAY_MS)
            while (isActive) {
                try {
                    refreshAll()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("Indexing the libraries failed: {}", e.message)
                }
                withTimeoutOrNull(EVERY_MS) { wake.receive() }
            }
        }
    }

    /** Indexes again soon (a library was added or changed). */
    fun refreshSoon() {
        wake.trySend(Unit)
    }

    /** Whether [library] has [wanted], as far as the index knows. */
    fun lookUp(library: StoredSource, wanted: Track): Answer {
        val snapshot = snapshots[library.id]?.takeIf { it.version == library.updatedAt && clock() - it.builtAt < STALE_MS }
            ?: return Answer.Unknown
        val candidates = snapshot.byTitle[TrackMatcher.normalizeTitle(wanted.title)].orEmpty()
        return TrackMatcher.bestMatch(wanted, candidates)?.let { Answer.Found(it) } ?: Answer.Missing
    }

    /** How many songs each library's index holds (for the log and tests). */
    fun sizes(): Map<String, Int> = snapshots.mapValues { it.value.size }

    /** Indexes every library, dropping those that are gone. */
    suspend fun refreshAll() {
        val libraries = store.all().filter { it.kind.isLibrary && it.enabled }
        snapshots.keys.retainAll(libraries.map { it.id }.toSet())
        for (library in libraries) {
            try {
                refresh(library)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The last good index stays until it's too old to trust.
                log.warn("Couldn't index {}: {}", library.name, e.message)
            }
        }
    }

    /** Goes through [library]'s songs and keeps them by title. */
    suspend fun refresh(library: StoredSource) {
        val music = registry.music(library) as? MusicLibrary ?: return
        val started = clock()
        val byTitle = HashMap<String, MutableList<Track>>()
        val seen = HashSet<String>()
        var cursor: String? = null
        while (true) {
            val page = music.songs(cursor)
            var fresh = 0
            for (track in page.tracks) {
                if (!seen.add(track.sourceId)) continue
                fresh++
                byTitle.getOrPut(TrackMatcher.normalizeTitle(track.title)) { mutableListOf() } += track
            }
            // A server that hands out the same page again (ignoring where to start) has said all it will.
            if (page.tracks.isNotEmpty() && fresh == 0) break
            if (seen.size > MAX_SONGS) break
            cursor = page.next ?: break
        }
        snapshots[library.id] = Snapshot(library.updatedAt, clock(), byTitle, seen.size)
        log.info("Indexed {}: {} songs in {} ms", library.name, seen.size, clock() - started)
    }

    private companion object {
        val log = LoggerFactory.getLogger(LibraryIndex::class.java)

        /** Not at the very start: the server has other things to do first. */
        const val START_DELAY_MS = 15_000L
        const val EVERY_MS = 30L * 60 * 1000

        /** An index this old (its refreshes failing) isn't trusted: the library is asked instead. */
        const val STALE_MS = 3L * 60 * 60 * 1000

        /** More than any music library has: a server that never stops paging is cut off here. */
        const val MAX_SONGS = 1_000_000
    }
}

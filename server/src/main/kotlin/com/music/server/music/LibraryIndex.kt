package com.music.server.music

import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.player.sources.LibraryPage
import com.music.player.sources.MusicLibrary
import com.music.player.sources.TrackMatcher
import com.music.server.db.Database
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
import java.io.IOException

/**
 * Every song in each library (Jellyfin, a Subsonic server), so "is this song in the library?" is
 * answered here at once rather than by searching the library: before playing a song from a
 * streaming service, the server looks for the person's own copy, and a library's search can take
 * seconds.
 *
 * The songs are kept in a database of their own ([db], library-index.db), by title as
 * [TrackMatcher] compares them (a match must have the same title once tidied): a look-up is one
 * indexed query and [TrackMatcher.bestMatch] over a handful of songs, however big the library,
 * and nothing is held in memory. It's kept between restarts, so it's ready at once.
 *
 * Keeping it up to date: every few minutes, the songs added or changed since the last look (for
 * a library that can say, like Jellyfin), and once a day the whole library, which also lets go of
 * songs that have gone. A library that can't say what's new is gone through whole more often.
 * A library whose settings change is gone through again at once. Until a library has been gone
 * through (or when its index is too old to trust), [lookUp] says it doesn't know, and the library
 * is searched as before.
 */
class LibraryIndex(
    private val store: SourceStore,
    private val registry: SourceRegistry,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val db: Database = Database.inMemory(),
) {
    /** What the index says about a song in one library. */
    sealed interface Answer {
        data class Found(val track: Track) : Answer

        data object Missing : Answer

        /** No index for that library yet (or it's out of date): it has to be asked. */
        data object Unknown : Answer
    }

    /** When a library was last gone through whole, and last checked for what's new, for the version of its source. */
    private data class State(val version: Long, val fullAt: Long, val checkedAt: Long)

    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        db.blockingTx {
            execute(
                """CREATE TABLE IF NOT EXISTS songs (
                    source_id TEXT NOT NULL,
                    song_id TEXT NOT NULL,
                    title_key TEXT NOT NULL,
                    source TEXT NOT NULL,
                    title TEXT NOT NULL,
                    artist TEXT NOT NULL,
                    album TEXT,
                    duration_ms INTEGER,
                    artwork TEXT,
                    seen_at INTEGER NOT NULL,
                    PRIMARY KEY (source_id, song_id)
                ) WITHOUT ROWID""",
            )
            execute("CREATE INDEX IF NOT EXISTS songs_title ON songs (source_id, title_key)")
            execute(
                """CREATE TABLE IF NOT EXISTS libraries (
                    source_id TEXT PRIMARY KEY,
                    version INTEGER NOT NULL,
                    full_at INTEGER NOT NULL,
                    checked_at INTEGER NOT NULL
                )""",
            )
        }
    }

    fun close() = db.close()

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
    suspend fun lookUp(library: StoredSource, wanted: Track): Answer {
        val state = state(library.id)
        if (state == null || state.version != library.updatedAt || clock() - state.checkedAt > STALE_MS) return Answer.Unknown
        val candidates = db.tx {
            query("SELECT * FROM songs WHERE source_id = ? AND title_key = ?", library.id, TrackMatcher.normalizeTitle(wanted.title)) { row ->
                Track(
                    source = SourceType.valueOf(row.string("source")),
                    sourceId = row.string("song_id"),
                    title = row.string("title"),
                    artist = row.string("artist"),
                    album = row.stringOrNull("album"),
                    durationMs = row.longOrNull("duration_ms"),
                    artworkUrl = row.stringOrNull("artwork"),
                )
            }
        }
        return TrackMatcher.bestMatch(wanted, candidates)?.let { Answer.Found(it) } ?: Answer.Missing
    }

    /** How many songs each library's index holds. */
    suspend fun sizes(): Map<String, Int> = db.tx {
        query("SELECT source_id, COUNT(*) AS n FROM songs GROUP BY source_id") { it.string("source_id") to it.int("n") }.toMap()
    }

    /** Brings every library's index up to date, and forgets libraries that are gone. */
    suspend fun refreshAll() {
        val libraries = store.all().filter { it.kind.isLibrary && it.enabled }
        val keep = libraries.map { it.id }.toSet()
        db.tx {
            val known = query("SELECT source_id FROM libraries") { it.string("source_id") }
            for (gone in known.filter { it !in keep }) {
                update("DELETE FROM songs WHERE source_id = ?", gone)
                update("DELETE FROM libraries WHERE source_id = ?", gone)
            }
        }
        for (library in libraries) {
            try {
                refresh(library)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // What was indexed stays until it's too old to trust.
                log.warn("Couldn't index {}: {}", library.name, e.message)
            }
        }
    }

    /** Brings [library]'s index up to date: what's new since the last look, or the whole library when that's due. */
    suspend fun refresh(library: StoredSource) {
        val music = registry.music(library) as? MusicLibrary ?: return
        val state = state(library.id)
        val now = clock()
        val due = state == null || state.version != library.updatedAt
        if (!due) {
            // What's new since the last look (a little before, so nothing slips between two looks).
            val since = state!!.checkedAt - OVERLAP_MS
            val changed = keep(library) { cursor -> music.songsChangedSince(since, cursor) }
            if (changed != null && now - state.fullAt < FULL_EVERY_MS) {
                db.tx { update("UPDATE libraries SET checked_at = ? WHERE source_id = ?", now, library.id) }
                if (changed > 0) log.info("Indexed {} songs new or changed in {}", changed, library.name)
                return
            }
            // It can't say what's new: gone through whole, but not more often than that's worth.
            if (changed == null && now - state.fullAt < FULL_UNTRACKED_MS) return
        }
        val started = clock()
        val count = keep(library) { cursor -> music.songs(cursor) } ?: 0
        if (count == 0 && songCount(library.id) > 0) {
            // A library starting up, or rebuilding, may answer with nothing: not taken at its word.
            throw IOException("it listed no songs at all; keeping the ones known for now")
        }
        db.tx {
            // Songs not seen this time have gone from the library.
            update("DELETE FROM songs WHERE source_id = ? AND seen_at < ?", library.id, started)
            update(
                """INSERT INTO libraries (source_id, version, full_at, checked_at) VALUES (?, ?, ?, ?)
                   ON CONFLICT (source_id) DO UPDATE SET version = excluded.version, full_at = excluded.full_at, checked_at = excluded.checked_at""",
                library.id, library.updatedAt, started, started,
            )
        }
        log.info("Indexed {}: {} songs in {} ms", library.name, count, clock() - started)
    }

    /**
     * Goes through the pages [next] hands out, keeping each page's songs as [library]'s; how many
     * there were, or null when [next] can't say (the library can't list what's new). Only a page
     * at a time is held, however big the library.
     */
    private suspend fun keep(library: StoredSource, next: suspend (String?) -> LibraryPage?): Int? {
        var cursor: String? = null
        var count = 0
        var previous = emptySet<String>()
        while (true) {
            val page = next(cursor) ?: return if (cursor == null) null else count
            val ids = page.tracks.mapTo(HashSet()) { it.sourceId }
            // A server that hands out the same page again (ignoring where to start) has said all it will.
            if (ids.isNotEmpty() && ids == previous) break
            previous = ids
            if (page.tracks.isNotEmpty()) {
                val now = clock()
                db.tx {
                    batch(
                        """INSERT INTO songs (source_id, song_id, title_key, source, title, artist, album, duration_ms, artwork, seen_at)
                           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                           ON CONFLICT (source_id, song_id) DO UPDATE SET title_key = excluded.title_key, source = excluded.source,
                           title = excluded.title, artist = excluded.artist, album = excluded.album, duration_ms = excluded.duration_ms,
                           artwork = excluded.artwork, seen_at = excluded.seen_at""",
                        page.tracks.asSequence().map {
                            arrayOf<Any?>(
                                library.id, it.sourceId, TrackMatcher.normalizeTitle(it.title), it.source.name, it.title, it.artist,
                                it.album, it.durationMs, it.artworkUrl, now,
                            )
                        }.iterator(),
                    )
                }
            }
            count += page.tracks.size
            if (count > MAX_SONGS) break
            cursor = page.next ?: break
        }
        return count
    }

    private suspend fun songCount(id: String): Long = db.tx { long("SELECT COUNT(*) FROM songs WHERE source_id = ?", id) }

    private suspend fun state(id: String): State? = db.tx {
        one("SELECT * FROM libraries WHERE source_id = ?", id) { State(it.long("version"), it.long("full_at"), it.long("checked_at")) }
    }

    private companion object {
        val log = LoggerFactory.getLogger(LibraryIndex::class.java)

        /** Not at the very start: the server has other things to do first. */
        const val START_DELAY_MS = 15_000L

        /** How often what's new is looked for. */
        const val EVERY_MS = 10L * 60 * 1000

        /** How often a library is gone through whole (and songs gone from it let go of). */
        const val FULL_EVERY_MS = 24L * 60 * 60 * 1000

        /** The same, for a library that can't say what's new (so only this finds new songs). */
        const val FULL_UNTRACKED_MS = 2L * 60 * 60 * 1000

        /** Looks for what's new go back this much further than the last look. */
        const val OVERLAP_MS = 5L * 60 * 1000

        /**
         * An index not brought up to date for this long (its library unreachable, or the server
         * off a long time) isn't trusted: the library is asked instead. A song gone since only
         * costs a moment: it won't play from the library, and the next source is tried.
         */
        const val STALE_MS = 3L * 24 * 60 * 60 * 1000

        /** More than any music library has: a server that never stops paging is cut off here. */
        const val MAX_SONGS = 5_000_000
    }
}

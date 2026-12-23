package com.music.connect.data

import android.util.Log
import com.music.connect.net.ApiTrack
import com.music.connect.net.ServerApi
import com.music.connect.net.ServerException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Smart downloads: the phone keeps the top songs of the person's own stations (Radio, Rewind,
 * Discovery) to listen to with no connection, and swaps them as they change.
 *
 * Every few hours it asks the server for each chosen station's lineup (the songs it would put
 * first: they change as the person's listening does, and songs just heard make way), queues what
 * the phone doesn't have yet, round and round the stations, until the storage set aside is full,
 * and lets go of what it kept that's no longer wanted. A song that drops out of a lineup stays a
 * few days first, as favourites come and go as they're played. Only what the phone kept itself is
 * ever let go of: songs the person downloaded are theirs, and a song they take off isn't put back.
 */
class SmartDownloads(
    private val downloads: Downloads,
    private val api: ServerApi,
    private val prefs: Prefs,
    private val storage: DownloadStorage,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What one look at the stations did. */
    data class Result(
        /** Songs the stations want right now. */
        val wanted: Int = 0,
        /** New songs queued for download. */
        val queued: Int = 0,
        /** Songs let go of (no longer wanted, or over the limit). */
        val letGo: Int = 0,
        /** Songs wanted but not queued: the storage set aside is full, or the phone is short of room. */
        val noRoom: Int = 0,
        /** Smart downloads are off (or it's too soon to look again). */
        val skipped: Boolean = false,
    )

    private val running = Mutex()

    /**
     * Looks at the stations and brings the phone's songs in line. Unless [force] (the person asked,
     * or changed a setting), not again so soon after the last look. A connection that goes throws
     * (the caller tries again later); a station the server can't answer for keeps its songs.
     */
    suspend fun refresh(force: Boolean = true): Result = running.withLock {
        val settings = prefs.current()
        if (!settings.smartDownloads || !settings.signedIn) return@withLock Result(skipped = true)
        val now = clock()
        if (!force && now - settings.smartLastAt < EVERY_MS) return@withLock Result(skipped = true)

        val enabled = STATIONS.filter { it in settings.smartStations }
        val dismissed = settings.smartDismissed.toSet()
        val perStation = settings.smartSongsPerStation.coerceIn(1, MAX_PER_STATION)
        val lineups = LinkedHashMap<String, List<ApiTrack>>()
        val unanswered = mutableSetOf<String>()
        for (station in enabled) {
            try {
                // A few more, for any the person took off.
                val lineup = api.personalLineup(station, (perStation + dismissed.size).coerceAtMost(MAX_PER_STATION))
                lineups[station] = lineup.filter { it.isSong && !it.isMissing && it.key !in dismissed }.take(perStation)
            } catch (e: ServerException) {
                // Signed out: for the caller. Anything else: this station keeps what it has.
                if (e.code == 401) throw e
                Log.w(TAG, "No lineup for $station: ${e.message}")
                unanswered += station
            }
        }

        val rows = downloads.allRows().associateBy { it.key }
        val wanted = SmartPlan.interleave(lineups)
        val wantedKeys = wanted.map { it.track.key }.toSet()

        // What the phone keeps by itself costs: what's there, and what's queued (a guess).
        val smart = rows.values.filter { it.origin != null }
        val estimate = SmartPlan.estimate(settings.kbpsDownload, smart.filter { it.state == DownloadRow.STATE_DONE })
        val limit = if (settings.smartLimitMb <= 0) Long.MAX_VALUE else settings.smartLimitMb * MB
        // Songs that left the lineup are due to be let go (the stalest first, when room is short): they don't take a new song's place.
        val current = smart.filter { it.key in wantedKeys }
        var used = current.filter { it.state == DownloadRow.STATE_DONE }.sumOf { it.bytes } + current.count { it.state == DownloadRow.STATE_QUEUED } * estimate
        val volume = storage.volume(settings.downloadStorage)
        var free = volume?.freeBytes

        val toQueue = mutableMapOf<String, MutableList<ApiTrack>>()
        var noRoom = 0
        for (want in wanted) {
            val row = rows[want.track.key]
            // Kept already, or the person's own (never touched, failed or not), or failed lately: not asked for again yet.
            if (row != null && (row.origin == null || !(row.state == DownloadRow.STATE_FAILED && now - row.updatedAt > RETRY_FAILED_MS))) continue
            val fits = used + estimate <= limit && (free == null || free - estimate >= RESERVE)
            if (!fits) {
                noRoom++
                continue
            }
            used += estimate
            free = free?.minus(estimate)
            toQueue.getOrPut(want.station) { mutableListOf() } += want.track
        }
        for ((station, tracks) in toQueue) downloads.queue(tracks, Downloads.SMART + station)
        downloads.stillWanted(wantedKeys.filter { rows[it]?.origin != null })

        // Let go of what's no longer wanted: what isn't being fetched, what its station was turned
        // off for, and what's been out of the lineup for a few days. (Not for a station that couldn't be asked.)
        var letGo = 0
        for (row in smart) {
            if (row.key in wantedKeys) continue
            val station = row.origin!!.removePrefix(Downloads.SMART)
            if (station in unanswered) continue
            if (row.state != DownloadRow.STATE_DONE || station !in enabled || now - row.wantedAt > GRACE_MS) {
                downloads.letGo(row.key)
                letGo++
            }
        }

        // Over the limit (it was lowered): the least wanted go first.
        val order = wanted.mapIndexed { i, want -> want.track.key to i }.toMap()
        val kept = downloads.allRows().filter { it.origin != null && it.state == DownloadRow.STATE_DONE }
            .sortedWith(compareByDescending<DownloadRow> { order[it.key] ?: Int.MAX_VALUE }.thenBy { it.wantedAt })
        var total = kept.sumOf { it.bytes }
        for (row in kept) {
            if (total <= limit) break
            downloads.letGo(row.key)
            total -= row.bytes
            letGo++
        }

        prefs.update { it.copy(smartLastAt = now) }
        Result(wanted = wanted.size, queued = toQueue.values.sumOf { it.size }, letGo = letGo, noRoom = noRoom)
    }

    companion object {
        private const val TAG = "SmartDownloads"

        /** The person's stations, in the order they share the room. */
        val STATIONS = listOf("mine", "rewind", "discovery")

        /** How often the stations are looked at, unless asked. */
        const val EVERY_MS = 3L * 60 * 60 * 1000

        /** A song stays this long after it left the lineup. */
        const val GRACE_MS = 3L * 24 * 60 * 60 * 1000

        /** A failed download is tried again after this long. */
        private const val RETRY_FAILED_MS = 24L * 60 * 60 * 1000

        /** The phone keeps this much room free. */
        private const val RESERVE = 1_000L * 1_000_000

        private const val MB = 1_048_576L

        const val MAX_PER_STATION = 100
    }
}

/** What smart downloads work out, apart from the phone (so it can be tried plainly). */
object SmartPlan {
    /** A song a station wants. */
    data class Want(val track: ApiTrack, val station: String)

    /**
     * The songs to keep, round and round the stations: each one's best song, then each one's
     * second best, and so on, so every station gets its share when the room runs out. A song in
     * two lineups counts for the first.
     */
    fun interleave(lineups: Map<String, List<ApiTrack>>): List<Want> {
        val seen = HashSet<String>()
        val out = mutableListOf<Want>()
        val longest = lineups.values.maxOfOrNull { it.size } ?: 0
        for (rank in 0 until longest) {
            for ((station, tracks) in lineups) {
                val track = tracks.getOrNull(rank) ?: continue
                if (seen.add(track.key)) out += Want(track, station)
            }
        }
        return out
    }

    /** About how many bytes a song takes: from what's been downloaded, else from the quality (lossless is bigger). */
    fun estimate(kbps: Int, done: List<DownloadRow>): Long {
        val sizes = done.map { it.bytes }.filter { it > 100_000 }
        if (sizes.size >= 3) return sizes.average().toLong()
        return if (kbps > 0) kbps * 1000L / 8 * 210 else 20_000_000L
    }
}

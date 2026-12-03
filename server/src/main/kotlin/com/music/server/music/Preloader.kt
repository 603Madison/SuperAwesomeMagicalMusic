package com.music.server.music

import com.music.player.quality.StreamQuality
import com.music.server.auth.UserStore
import com.music.server.connect.PlayState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Looks up the songs coming next in everyone's queues before they're asked for, so each starts
 * at once: finding a song (the person's own copy, or YouTube's address for it) is most of the time
 * a song takes to start. Every web player and phone reports its queue as it plays (see
 * [com.music.server.connect.ConnectHub]); the next [AHEAD] songs of each are looked up the way a
 * player would ask for them ([Catalog.prepare]), and kept for when the player does.
 *
 * [workers] songs are looked up at once, so a busy server keeps them all going; when more is
 * waiting than they get through, the longest-waiting is let go (it's probably been played by
 * then). Each song is handed out once in a while for each person, however many reports mention it.
 */
class Preloader(
    private val catalog: Catalog,
    private val users: UserStore,
    private val scope: CoroutineScope,
    /** How many songs are looked up at once (0: none). */
    val workers: Int = defaultWorkers(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Job(val userId: String, val track: ApiTrack)

    /** Songs looked up lately, by person and song: when (each isn't looked up again for a while). */
    private val done = ConcurrentHashMap<String, Long>()
    private val jobs = Channel<Job>(capacity = MAX_WAITING, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Songs looked up so far (for the log and tests). */
    val looked = AtomicLong()

    fun start() {
        repeat(workers) {
            scope.launch {
                for (job in jobs) work(job)
            }
        }
        if (workers > 0) log.info("Looking up the songs coming next, {} at a time", workers)
    }

    /** A device's report: the songs after the one playing are looked up. */
    fun upcoming(userId: String, state: PlayState) {
        if (workers <= 0 || state.index < 0) return
        val now = clock()
        val next = state.queue.asSequence().drop(state.index + 1).filter(::preloadable).take(AHEAD)
        for (track in next) {
            val key = "$userId|${track.source}|${track.sourceId}"
            val last = done[key]
            if (last != null && now - last < AGAIN_MS) continue
            done[key] = now
            jobs.trySend(Job(userId, track))
        }
        if (done.size > MAX_DONE) done.entries.removeIf { now - it.value >= AGAIN_MS }
    }

    private suspend fun work(job: Job) {
        val user = users.byId(job.userId)?.takeIf { !it.disabled } ?: return
        try {
            // At the quality players ask for by default (the original), every service compared.
            catalog.prepare(user, job.track.toTrack(), job.track.via, StreamQuality.Original)
            looked.incrementAndGet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // It'll be looked up when it's played, and say why then.
            log.debug("Looking up {} ahead failed: {}", job.track.title, e.message)
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Preloader::class.java)

        /** Songs after the one playing that are looked up. */
        const val AHEAD = 3

        /** A song looked up for someone isn't handed to the workers again for them for this long. */
        const val AGAIN_MS = 4L * 60 * 1000

        private const val MAX_WAITING = 2_000
        private const val MAX_DONE = 50_000

        /** Looking a song up is mostly waiting on the network: a few for each processor. */
        fun defaultWorkers(): Int = (Runtime.getRuntime().availableProcessors() * 4).coerceIn(4, 64)

        /** Songs that are looked up to play (not live radio or Pandora stations' songs, whose streams are their own). */
        fun preloadable(track: ApiTrack): Boolean = track.toTrack().let { !it.isLive && !it.isMissing }
    }
}

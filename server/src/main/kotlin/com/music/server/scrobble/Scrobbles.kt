package com.music.server.scrobble

import com.music.player.CoreLog
import com.music.player.model.SourceType
import com.music.player.net.Http
import com.music.player.net.HttpException
import com.music.player.scrobble.ListenBrainzClient
import com.music.player.settings.ScrobbleSettings
import com.music.server.ApiError
import com.music.server.auth.User
import com.music.server.db.Database
import com.music.server.music.ApiTrack
import com.music.server.playlists.Listen
import com.music.server.playlists.PlaylistStore
import com.music.server.util.NetworkGuard
import com.music.server.util.SecretBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit
import com.music.player.scrobble.Listen as Scrobble

/** Someone's scrobbling, as their settings show it (the token itself is never given back). */
@Serializable
data class ScrobbleView(
    val connected: Boolean,
    val url: String = ScrobbleSettings.DEFAULT_LISTENBRAINZ_URL,
    val username: String = "",
    /** Songs heard on live radio are sent too. */
    val radio: Boolean = true,
    /** Listens not sent yet. */
    val waiting: Int = 0,
    val lastSentAt: Long? = null,
    /** Why listens aren't getting through, if they aren't. */
    val error: String? = null,
)

/** A token left out keeps the one there is (to change only [radio]). */
@Serializable
data class ScrobbleChange(val token: String? = null, val url: String? = null, val radio: Boolean? = null)

/**
 * Sends what each person listens to, on any of their devices, to their ListenBrainz (or a server
 * with its API: Maloja, Koito), if they've connected it. Each listen waits in the database until
 * it's been taken, so none is lost while the service is down or this server restarts.
 */
class Scrobbles(
    private val db: Database,
    private val box: SecretBox,
    http: OkHttpClient,
    private val scope: CoroutineScope,
    /** Whether this person may point the server at an address of its own machine. */
    private val local: (User) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // The token goes only where the person said: no redirects.
    private val anywhere = http.newBuilder().followRedirects(false).followSslRedirects(false).callTimeout(30, TimeUnit.SECONDS).build()
    private val guarded = anywhere.newBuilder().addNetworkInterceptor(NetworkGuard.interceptor(NetworkGuard.Reach.NO_LOOPBACK)).build()
    private val sending = Mutex()

    private data class Account(
        val userId: String,
        val url: String,
        val token: String?,
        val local: Boolean,
        val radio: Boolean,
        val failures: Int,
    )

    private fun client(local: Boolean) = ListenBrainzClient(if (local) anywhere else guarded)

    suspend fun view(userId: String): ScrobbleView = db.tx {
        val waiting = long("SELECT COUNT(*) FROM scrobbles WHERE user_id = ?", userId).toInt()
        one("SELECT * FROM scrobble_accounts WHERE user_id = ?", userId) {
            ScrobbleView(true, it.string("url"), it.string("username"), it.long("radio") == 1L, waiting, it.longOrNull("sent_at"), it.stringOrNull("error"))
        } ?: ScrobbleView(false)
    }

    /** Connects [user]'s ListenBrainz (checking the token with it first), or changes how it's used. */
    suspend fun change(user: User, change: ScrobbleChange, anyAddress: Boolean): ScrobbleView {
        val token = change.token?.trim()
        if (token.isNullOrEmpty()) {
            if (!view(user.id).connected) throw ApiError.badRequest("Paste your ListenBrainz token first")
            // Another address needs its token again: the one kept isn't sent anywhere new.
            if (change.url != null) throw ApiError.badRequest("Paste the token for that server too")
            change.radio?.let { db.tx { update("UPDATE scrobble_accounts SET radio = ? WHERE user_id = ?", it, user.id) } }
            return view(user.id)
        }
        // It goes into a header.
        if (token.length > 500 || token.any { it.code !in 33..126 }) throw ApiError.badRequest("That doesn't look like a token")
        val url = Http.normalizeBaseUrl(change.url.orEmpty()).ifEmpty { ScrobbleSettings.DEFAULT_LISTENBRAINZ_URL }
        val parsed = url.toHttpUrlOrNull() ?: throw ApiError.badRequest("That isn't a web address")
        if (parsed.username.isNotEmpty() || parsed.query != null) throw ApiError.badRequest("Enter just the server's address")
        if (url != ScrobbleSettings.DEFAULT_LISTENBRAINZ_URL && !anyAddress) throw ApiError.forbidden("Your admin has turned off adding your own servers; ListenBrainz itself works")
        val mayBeLocal = local(user)
        val username = try {
            client(mayBeLocal).validate(url, token)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpException) {
            throw ApiError.badRequest(if (e.code == 401 || e.code == 403) "It didn't accept that token" else "It answered with an error (${e.code})")
        } catch (e: Exception) {
            // (The answer itself isn't repeated: it may be from something else on the network.)
            CoreLog.w(TAG, "Couldn't connect ${user.username}'s scrobbling: ${e.message}")
            throw ApiError.badRequest("It didn't accept that token, or isn't answering as ListenBrainz does")
        }
        db.tx {
            update(
                """INSERT INTO scrobble_accounts (user_id, url, token, username, local, radio) VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT (user_id) DO UPDATE SET url = excluded.url, token = excluded.token, username = excluded.username,
                   local = excluded.local, radio = excluded.radio, error = NULL, failures = 0, next_at = 0""",
                user.id, url, box.seal(token, contextOf(user.id)), username.take(200), mayBeLocal, change.radio ?: true,
            )
        }
        sendSoon()
        return view(user.id)
    }

    /** Forgets the token, and the listens still waiting. */
    suspend fun disconnect(userId: String) = db.tx {
        update("DELETE FROM scrobble_accounts WHERE user_id = ?", userId)
        update("DELETE FROM scrobbles WHERE user_id = ?", userId)
    }

    /** [listens], new in [userId]'s history, go out if they scrobble. */
    suspend fun listened(userId: String, listens: List<Listen>) {
        val queued = db.tx {
            val radio = one("SELECT radio FROM scrobble_accounts WHERE user_id = ?", userId) { it.long("radio") == 1L } ?: return@tx 0
            val wanted = listens.filter { (radio || it.station == null) && isSong(it.track) && it.playedAt >= EARLIEST_MS }
            wanted.forEach {
                update(
                    "INSERT INTO scrobbles (user_id, track, played_at) VALUES (?, ?, ?)",
                    userId, PlaylistStore.TrackJson.encodeToString(ApiTrack.serializer(), it.track.copy(artworkUrl = null)), it.playedAt,
                )
            }
            wanted.size
        }
        if (queued > 0) sendSoon()
    }

    /** Sends what's waiting, now and then (what couldn't be sent when it was heard). */
    fun start() {
        scope.launch {
            while (isActive) {
                sendSafely()
                delay(EVERY_MS)
            }
        }
    }

    private fun sendSoon() {
        scope.launch { sendSafely() }
    }

    private suspend fun sendSafely() = try {
        send()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        CoreLog.w(TAG, "Couldn't send listens", e)
    }

    /** Sends everyone's waiting listens, oldest first. */
    suspend fun send() = sending.withLock {
        val due = db.tx {
            query(
                """SELECT * FROM scrobble_accounts a WHERE next_at <= ? AND EXISTS (SELECT 1 FROM scrobbles s WHERE s.user_id = a.user_id)""", clock(),
            ) { row ->
                val userId = row.string("user_id")
                Account(
                    userId, row.string("url"), runCatching { box.open(row.string("token"), contextOf(userId)) }.getOrNull(),
                    row.long("local") == 1L, row.long("radio") == 1L, row.long("failures").toInt(),
                )
            }
        }
        due.forEach { send(it) }
    }

    private suspend fun send(account: Account) {
        val token = account.token ?: return failed(account, "The token can't be read any more: connect again", RETRY_REFUSED_MS)
        val settings = ScrobbleSettings(listenBrainzToken = token, listenBrainzUrl = account.url)
        val client = client(account.local)
        while (true) {
            val batch = db.tx {
                query("SELECT id, track, played_at FROM scrobbles WHERE user_id = ? ORDER BY id LIMIT $BATCH", account.userId) {
                    it.long("id") to Scrobble(PlaylistStore.TrackJson.decodeFromString(ApiTrack.serializer(), it.string("track")).toTrack(), it.long("played_at"))
                }
            }
            if (batch.isEmpty()) return
            try {
                client.submit(settings, batch.map { it.second })
                done(account, batch.map { it.first })
            } catch (e: HttpException) {
                when {
                    e.code == 401 || e.code == 403 -> return failed(account, "It no longer accepts your token: connect again", RETRY_REFUSED_MS)
                    // One of them isn't to its liking: each goes by itself, and what's refused is let go.
                    e.code == 400 || e.code == 422 -> for ((id, listen) in batch) {
                        try {
                            if (batch.size > 1) client.submit(settings, listOf(listen)) else throw e
                        } catch (one: HttpException) {
                            if (one.code != 400 && one.code != 422) return failed(account, "It answered with an error (${one.code})")
                            CoreLog.w(TAG, "A listen of ${listen.track.title} was refused; leaving it out")
                        } catch (one: IOException) {
                            return failed(account, "It can't be reached")
                        }
                        done(account, listOf(id))
                    }
                    else -> return failed(account, "It answered with an error (${e.code})")
                }
            } catch (e: IOException) {
                return failed(account, "It can't be reached")
            }
        }
    }

    private suspend fun done(account: Account, ids: List<Long>) = db.tx {
        ids.forEach { update("DELETE FROM scrobbles WHERE id = ?", it) }
        update("UPDATE scrobble_accounts SET sent_at = ?, error = NULL, failures = 0, next_at = 0 WHERE user_id = ?", clock(), account.userId)
        Unit
    }

    /** Waits longer after each failure in a row, up to an hour (or [waitMs]). */
    private suspend fun failed(account: Account, why: String, waitMs: Long? = null) {
        val wait = waitMs ?: (EVERY_MS shl account.failures.coerceAtMost(6)).coerceAtMost(60 * 60_000L)
        CoreLog.i(TAG, "Listens are waiting to be sent to ${account.url}: $why")
        db.tx {
            // Only if it's still the same account: connected again meanwhile, it starts afresh.
            update("UPDATE scrobble_accounts SET error = ?, failures = failures + 1, next_at = ? WHERE user_id = ? AND url = ?", why, clock() + wait, account.userId, account.url)
            update(
                "DELETE FROM scrobbles WHERE user_id = ? AND id <= (SELECT id FROM scrobbles WHERE user_id = ? ORDER BY id DESC LIMIT 1 OFFSET $MAX_WAITING)",
                account.userId, account.userId,
            )
        }
    }

    private companion object {
        const val TAG = "Scrobbles"
        const val BATCH = 50
        const val EVERY_MS = 60_000L
        const val RETRY_REFUSED_MS = 6 * 60 * 60_000L

        /** The most listens kept for someone whose service is down for months. */
        const val MAX_WAITING = 20_000

        /** ListenBrainz takes nothing from before October 2002 (when Last.fm began). */
        const val EARLIEST_MS = 1_033_430_400_000L

        fun contextOf(userId: String) = "scrobble:$userId"

        /** A song, not a channel or station itself (kept in the history when the song isn't known). */
        fun isSong(track: ApiTrack) = track.title.isNotBlank() && track.artist.isNotBlank() &&
            track.source != SourceType.RADIO && !(track.source == SourceType.SIRIUSXM && track.sourceId.startsWith("channel:"))
    }
}

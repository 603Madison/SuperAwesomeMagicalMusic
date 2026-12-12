package com.music.connect

import android.content.Context
import androidx.room.Room
import com.music.connect.data.ConnectDb
import com.music.connect.data.DownloadRow
import com.music.connect.data.DownloadStorage
import com.music.connect.data.Downloads
import com.music.connect.data.Prefs
import com.music.connect.data.SmartDownloads
import com.music.connect.data.SmartPlan
import com.music.connect.net.ApiTrack
import com.music.connect.net.ServerApi
import com.music.player.model.SourceType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The plan smart downloads make from the stations' lineups, on its own and against the real server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SmartDownloadsTest {
    private fun song(n: Int) = ApiTrack(SourceType.JELLYFIN, "s$n", "Song $n", "Artist", via = "x")

    @Test
    fun `stations share the room round and round, and a song in two lineups is kept once`() {
        val wanted = SmartPlan.interleave(
            linkedMapOf(
                "mine" to listOf(song(1), song(2), song(3)),
                "rewind" to listOf(song(2), song(4)),
                "discovery" to listOf(song(5)),
            ),
        )
        assertEquals(listOf(1, 2, 5, 4, 3).map { "Song $it" }, wanted.map { it.track.title })
        assertEquals(listOf("mine", "rewind", "discovery", "rewind", "mine"), wanted.map { it.station })
        assertTrue(SmartPlan.interleave(emptyMap()).isEmpty())
    }

    @Test
    fun `a song is guessed at from the quality, or from what's been downloaded`() {
        assertEquals(20_000_000L, SmartPlan.estimate(0, emptyList()))
        assertEquals(320 * 1000L / 8 * 210, SmartPlan.estimate(320, emptyList()))
        val done = List(3) { DownloadRow(key = "k$it", track = "", state = DownloadRow.STATE_DONE, bytes = 4_000_000, updatedAt = 0) }
        assertEquals(4_000_000L, SmartPlan.estimate(0, done))
    }

    private lateinit var test: TestServer
    private var token: String? = null
    private val http = OkHttpClient()
    private lateinit var api: ServerApi
    private lateinit var db: ConnectDb
    private lateinit var context: Context

    @Before
    fun start() {
        test = TestServer()
        api = ServerApi(http, { test.base }, { token })
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ConnectDb::class.java).allowMainThreadQueries().build()
    }

    @After
    fun stop() {
        test.close()
        db.close()
    }

    @Test
    fun `the stations' top songs are kept, swapped as they change, and a song taken off isn't put back`() = runBlocking {
        val signedIn = api.login(test.base, "maddie", "correct horse", "Test phone")
        token = signedIn.token
        val prefs = Prefs(context)
        prefs.signIn(test.base, signedIn.token!!, signedIn.user, "Home music")
        prefs.update { it.copy(downloadStorage = DownloadStorage.PHONE, smartDownloads = true, smartStations = setOf("mine"), smartSongsPerStation = 25, smartLimitMb = 2048, smartLastAt = 0, smartDismissed = emptyList()) }
        try {
            val storage = DownloadStorage(context)
            val downloads = Downloads(context, db, api, http.newBuilder().addInterceptor(ServerApi.authInterceptor({ test.base }, { token })).build(), prefs, storage)
            var now = System.currentTimeMillis()
            val smart = SmartDownloads(downloads, api, prefs, storage) { now }

            // Songs the person has listened to, a good while ago.
            val maddie = test.services.users.byUsername("maddie")!!
            val found = api.search("neon").allSongs.single()
            val lanterns = found.copy(sourceId = "song2", title = "Paper Lanterns")
            val serverTrack = { t: ApiTrack -> com.music.server.music.ApiTrack(SourceType.JELLYFIN, t.sourceId, t.title, t.artist, t.album, t.durationMs, via = t.via) }
            test.services.history.add(
                maddie.id,
                listOf(found to 6, lanterns to 4).flatMap { (t, n) ->
                    (1..n).map { com.music.server.playlists.Listen(serverTrack(t), now - 4 * 24 * 3_600_000L - it * 60_000L, 200_000, "web") }
                },
            )

            // Off, or not signed in: nothing happens.
            prefs.update { it.copy(smartDownloads = false) }
            assertTrue(smart.refresh().skipped)
            prefs.update { it.copy(smartDownloads = true) }

            // The station's top songs are queued, and fetched.
            val first = smart.refresh(force = true)
            assertTrue(first.toString(), first.queued >= 1)
            assertTrue(downloads.runQueue())
            val kept = downloads.all.first().filter { it.smart }
            assertTrue(kept.isNotEmpty() && kept.all { it.done })
            assertArrayEquals(test.audio, downloads.fileFor(kept.first().track)!!.readBytes())

            // Again straight away (so soon, and not asked): nothing to do. Asked: the same, no more downloads.
            assertTrue(smart.refresh(force = false).skipped)
            assertEquals(0, smart.refresh(force = true).queued)

            // A song the person took off isn't put back.
            val taken = kept.first().track
            downloads.remove(taken)
            assertNull(downloads.fileFor(taken))
            smart.refresh(force = true)
            assertNull(downloads.fileFor(taken))
            assertTrue(prefs.current().smartDismissed.contains(taken.key))

            // The station turned off: what it kept goes, after the grace? No: its songs go at once.
            prefs.update { it.copy(smartStations = emptySet()) }
            val off = smart.refresh(force = true)
            assertEquals(0, off.wanted)
            assertTrue(downloads.all.first().none { it.smart })

            // Songs the person downloaded themselves are never let go.
            val own = lanterns
            downloads.queue(listOf(own))
            assertTrue(downloads.runQueue())
            prefs.update { it.copy(smartStations = setOf("mine"), smartDismissed = emptyList()) }
            now += 10 * 24 * 3_600_000L
            smart.refresh(force = true)
            assertTrue(downloads.all.first().any { it.track.key == own.key && !it.smart && it.done })

            // Turning smart downloads off keeps the songs, or removes them.
            assertTrue(downloads.all.first().any { it.smart })
            downloads.endSmart(keep = true)
            assertTrue(downloads.all.first().none { it.smart })
            assertNotNull(downloads.fileFor(own))
            assertFalse(downloads.all.first().isEmpty())
        } finally {
            prefs.update { it.copy(downloadStorage = DownloadStorage.PHONE, smartDownloads = false, smartDismissed = emptyList(), smartLastAt = 0) }
        }
    }
}

package com.music.connect

import android.content.Context
import androidx.room.Room
import com.music.connect.data.ConnectDb
import com.music.connect.data.DownloadStorage
import com.music.connect.data.Downloads
import com.music.connect.data.Library
import com.music.connect.data.Prefs
import com.music.connect.net.ApiTrack
import com.music.connect.net.ServerApi
import com.music.connect.net.SignIn
import com.music.player.model.SourceType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * The app's own code against the real server (in-process, with an in-memory database and a
 * stand-in Jellyfin): signing in both ways, searching, streaming, playlist changes made offline
 * reaching the server, and downloads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EndToEndTest {
    private lateinit var test: TestServer
    private val audio get() = test.audio
    private val services get() = test.services
    private val base get() = test.base
    private var token: String? = null
    private val http = OkHttpClient()
    private lateinit var api: ServerApi
    private lateinit var db: ConnectDb
    private lateinit var context: Context

    @Before
    fun start() {
        test = TestServer()
        api = ServerApi(http, { base }, { token })
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ConnectDb::class.java).allowMainThreadQueries().build()
    }

    @After
    fun stop() {
        test.close()
        db.close()
    }

    private fun signInWithPassword() = runBlocking {
        token = api.login(base, "maddie", "correct horse", "Test phone").token
        assertNotNull(token)
    }

    @Test
    fun `Listen sends what the microphone heard, and says when it can't tell`() = runBlocking {
        signInWithPassword()
        val status = api.listenStatus()
        assertTrue(status.libraries)
        // The server hears recordings through ffmpeg (as in its own image).
        org.junit.Assume.assumeTrue("ffmpeg isn't installed", runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor(10, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false))
        // A second of silence: too short to tell.
        val silence = com.music.connect.listen.MicRecorder.wavOf(ByteArray(com.music.connect.listen.MicRecorder.RATE * 2), com.music.connect.listen.MicRecorder.RATE)
        val answer = api.listen(silence, final = true, candidate = null)
        assertFalse(answer.found)
        assertEquals("That was too short to tell", answer.message)
        assertTrue(api.listenHeard().isEmpty())
    }

    @Test
    fun `the person's own stations are listed, and play as radio stations`() = runBlocking {
        signInWithPassword()
        val stations = api.personalStations()
        assertEquals(listOf("mine"), stations.map { it.kind })
        val mine = stations.first().track
        assertTrue(mine.isPersonal && mine.isLive)
        assertTrue(stations.first().name.endsWith("’s Radio"))
        // Its logo is the server's own picture; its stream is the station's broadcast, in this time zone.
        assertEquals("$base/api/radio/art?station=mine", com.music.connect.playback.MediaItems.artworkUri(base, mine.artworkUrl, 256).toString())
        val (path, hls) = com.music.connect.playback.MediaItems.livePath(mine)!!
        assertTrue(path, path.startsWith("/api/live/radio/personal/station/mine/stream?tz="))
        assertFalse(hls)
        // Not on the air yet: what's on is nothing, but the station is there.
        val now = api.personalNow("mine", "UTC")
        assertEquals(mine.title, now.station.title)
        assertNull(now.now)
        // A thumb is for the song on the air: with nothing on, it's refused, plainly.
        val refused = runCatching { api.personalThumb("mine", "velvet satellites|neon tidepool", "UP") }.exceptionOrNull()
        assertEquals("That station isn't on", refused?.message)
    }

    @Test
    fun `password sign-in, search and streaming`() = runBlocking {
        signInWithPassword()
        assertEquals("maddie", api.me().user.username)
        val found = api.search("neon").allSongs
        assertEquals("Neon Tidepool", found.single().title)
        val resolved = api.resolve(found.single(), 0, thorough = true)
        val bytes = http.newCall(Request.Builder().url(api.absolute(resolved.streamUrl)).header("Authorization", "Bearer $token").build())
            .execute().use { it.body.bytes() }
        assertArrayEquals(audio, bytes)
        // The interceptor adds the sign-in for the server only.
        val interceptor = ServerApi.authInterceptor({ base }, { token })
        val withAuth = OkHttpClient.Builder().addInterceptor(interceptor).build()
        assertEquals(200, withAuth.newCall(Request.Builder().url(api.absolute(resolved.streamUrl)).build()).execute().use { it.code })
    }

    @Test
    fun `an artist's name finds them, and their page and album open`() = runBlocking {
        signInWithPassword()
        val found = api.search("velvet satellites")
        assertEquals("artist", found.top?.kind)
        val artist = api.artist(found.top!!.artist!!.id)
        assertEquals("Velvet Satellites", artist.artist.name)
        assertEquals(listOf("Low Orbit"), artist.albums.map { it.title })
        val album = api.album(artist.albums.single().id)
        assertEquals(listOf("Neon Tidepool", "Paper Lanterns"), album.tracks.map { it.title })
        // From a song's menu: by name.
        assertEquals("Velvet Satellites", api.artist(null, name = "Velvet Satellites").artist.name)
        assertEquals(2, api.album(null, title = "Low Orbit", artist = "Velvet Satellites").tracks.size)
    }

    @Test
    fun `a typed list is imported as a playlist`() = runBlocking {
        signInWithPassword()
        val result = api.importPlaylist(null, "Velvet Satellites - Neon Tidepool\nNobody - Nothing", "Typed")
        assertEquals(1, result.found)
        assertEquals(listOf("Nobody – Nothing"), result.missing)
        val library = Library(db, api)
        library.sync()
        assertEquals("Typed", library.all.first().single().name)
    }

    @Test
    fun `a playlist made in the web player arrives on the phone`() = runBlocking {
        signInWithPassword()
        val library = Library(db, api)
        library.sync()
        assertTrue(library.all.first().isEmpty())
        // Made on the web: straight on the server.
        val maddie = services.users.byUsername("maddie")!!
        val song = api.search("neon").allSongs.single()
        val made = services.playlists.create(maddie.id, "From the web", "", listOf(com.music.server.music.ApiTrack(song.source, song.sourceId, song.title, song.artist, via = song.via)))
        library.sync()
        assertEquals(listOf("From the web"), library.all.first().map { it.name })
        assertEquals(listOf("Neon Tidepool"), library.entriesNow(made.summary.id).map { it.track.title })
    }

    @Test
    fun `favourite stations made on the web reach the phone, and the phone's reach the web`() = runBlocking {
        signInWithPassword()
        assertTrue(api.liveFavorites().isEmpty())
        // Favourited in the web player: straight on the server.
        val maddie = services.users.byUsername("maddie")!!
        val radio = api.search("neon").allSongs.single().via!!
        services.liveFavorites.set(maddie.id, com.music.server.music.ApiTrack(SourceType.RADIO, "station-1", "WFMU", "Jersey City", via = radio), true)
        assertEquals(listOf("WFMU"), api.liveFavorites().map { it.title })
        // Favourited on the phone: newest first, for the web player too.
        val channel = ApiTrack(SourceType.RADIO, "station-2", "KEXP", "Seattle", via = radio)
        assertEquals(listOf("KEXP", "WFMU"), api.setLiveFavorite(channel, true).map { it.title })
        assertEquals(listOf("KEXP", "WFMU"), services.liveFavorites.list(maddie.id).map { it.title })
        assertEquals(listOf("WFMU"), api.setLiveFavorite(channel, false).map { it.title })
    }

    @Test
    fun `the browser sign-in's code works only with this app's secret`() = runBlocking {
        // What the web page does once signed in: ask for a code for this app's challenge.
        val jar = mutableMapOf<String, String>()
        val browser = OkHttpClient.Builder().cookieJar(object : okhttp3.CookieJar {
            override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) = cookies.forEach { jar[it.name] = it.value }
            override fun loadForRequest(url: okhttp3.HttpUrl) = jar.map { (k, v) -> okhttp3.Cookie.Builder().name(k).value(v).domain(url.host).build() }
        }).build()
        val json = "application/json".toMediaType()
        browser.newCall(Request.Builder().url("$base/api/auth/login").post("""{"username":"maddie","password":"correct horse"}""".toRequestBody(json)).build()).execute().close()
        val verifier = SignIn.token(48)
        val code = browser.newCall(
            Request.Builder().url("$base/api/auth/app/code").header("X-SAMM", "1")
                .post("""{"challenge":"${SignIn.challenge(verifier)}"}""".toRequestBody(json)).build(),
        ).execute().use { Regex("\"code\":\"([^\"]+)\"").find(it.body.string())!!.groupValues[1] }
        val signedIn = api.exchangeCode(base, code, verifier, "Test phone")
        token = signedIn.token
        assertEquals("maddie", api.me().user.username)
    }

    @Test
    fun `signing in with a code allowed on another device`() = runBlocking {
        val prefs = Prefs(context)
        val signIn = SignIn(context, api, prefs)
        // Elsewhere, already signed in: a computer's browser, here with a token.
        val elsewhere = api.login(base, "maddie", "correct horse", "Laptop").token!!
        val json = "application/json".toMediaType()
        signIn.signInWithCode(base) { started ->
            assertTrue(started.verificationUri.endsWith("/link"))
            http.newCall(
                Request.Builder().url("$base/api/auth/device/decide").header("Authorization", "Bearer $elsewhere")
                    .post("""{"userCode":"${started.userCode}","allow":true}""".toRequestBody(json)).build(),
            ).execute().use { assertTrue(it.body.string(), it.isSuccessful) }
        }
        val settings = prefs.settings.first()
        assertTrue(settings.signedIn)
        token = settings.token
        assertEquals("maddie", api.me().user.username)
    }

    @Test
    fun `playlists are listed by when they were last played or changed, here or elsewhere`() = runBlocking {
        signInWithPassword()
        var now = 1_000L
        val library = Library(db, api, clock = { now })
        val winter = library.create("Winter")
        now = 2_000
        val autumn = library.create("Autumn")
        now = 3_000
        library.create("Zebra")
        suspend fun names() = library.all.first().map { it.name }
        assertEquals(listOf("Zebra", "Autumn", "Winter"), names())
        // Adding a song puts it first at once, offline too; so does playing it.
        now = 4_000
        library.add(winter, listOf(ApiTrack(SourceType.YOUTUBE_MUSIC, "abc", "Paper Lanterns", "Velvet Satellites")))
        assertEquals("Winter", names().first())
        now = 5_000
        library.played(autumn)
        assertEquals("Autumn", names().first())
        library.sync()
        // Played on another device: known here after a sync, though its songs didn't change.
        val maddie = services.users.byUsername("maddie")!!
        Thread.sleep(5)
        api.playlistPlayed(winter)
        library.sync()
        assertEquals("Winter", names().first())
        assertEquals("Winter", services.playlists.list(maddie.id).first().name)
    }

    @Test
    fun `Discover's playlists open, and a year finds its top hits`() = runBlocking {
        signInWithPassword()
        val sections = api.discover()
        assertTrue(sections.any { s -> s.playlists.any { it.id == "hits-1980s" } })
        val found = api.search("2014").curated
        assertEquals("hits-2014", found.first().id)
        val hits = api.curated("hits-2014")
        assertEquals("Happy", hits.tracks.first().title)
        // Plain songs: they go in playlists and are found in the person's own sources.
        assertTrue(hits.tracks.all { it.isSong && !it.isLive })
    }

    @Test
    fun `playlist changes made offline reach the server in order`() = runBlocking {
        signInWithPassword()
        val library = Library(db, api)
        val song = api.search("neon").allSongs.single()
        val other = ApiTrack(SourceType.YOUTUBE_MUSIC, "abc", "Paper Lanterns", "Velvet Satellites")

        // All of this happens with no server calls ("offline").
        val id = library.create("Road trip", listOf(song))
        library.add(id, listOf(other))
        val added = library.entriesNow(id).last()
        library.remove(id, listOf(added.entryId)) // never reaches the server
        library.rename(id, "Road trip 2026")
        assertEquals(listOf("Neon Tidepool"), library.entriesNow(id).map { it.track.title })

        library.sync()
        val maddie = services.users.byUsername("maddie")!!
        val onServer = services.playlists.list(maddie.id).single()
        assertEquals("Road trip 2026", onServer.name)
        assertEquals(1, onServer.count)
        // And the phone's copy now has the server's entry ids.
        assertTrue(library.entriesNow(id).none { it.entryId.startsWith("local-") })

        // A playlist deleted elsewhere: a change to it is dropped, not retried forever.
        services.playlists.delete(maddie.id, id)
        library.add(id, listOf(other))
        library.sync()
        assertTrue(library.entriesNow(id).isEmpty())
        assertEquals(0, db.pending().all().size)
    }

    @Test
    fun `downloads are fetched whole and play offline`() = runBlocking {
        signInWithPassword()
        val prefs = Prefs(context)
        // (The settings outlive a test: not what another one chose.)
        prefs.update { it.copy(downloadStorage = DownloadStorage.PHONE) }
        val downloads = Downloads(context, db, api, http.newBuilder().addInterceptor(ServerApi.authInterceptor({ base }, { token })).build(), prefs)
        val song = api.search("neon").allSongs.single()
        downloads.queue(listOf(song))
        assertTrue(downloads.runQueue())
        val file: File = downloads.fileFor(song)!!
        assertArrayEquals(audio, file.readBytes())
        downloads.remove(song)
        assertEquals(null, downloads.fileFor(song))
    }

    @Test
    fun `downloads can be kept on an SD card, wait while it's out, and move between storages`() = runBlocking {
        signInWithPassword()
        val prefs = Prefs(context)
        val cardRoot = java.nio.file.Files.createTempDirectory("card").toFile()
        var cardIn = true
        val storage = DownloadStorage(context, removable = { if (cardIn) listOf(DownloadStorage.Removable(cardRoot, "sd:1234-ABCD", "SD card")) else emptyList() })
        val downloads = Downloads(context, db, api, http.newBuilder().addInterceptor(ServerApi.authInterceptor({ base }, { token })).build(), prefs, storage)
        val song = api.search("neon").allSongs.single()
        val card = storage.volume("sd:1234-ABCD")!!
        val phone = storage.volume(DownloadStorage.PHONE)!!
        assertEquals(listOf(DownloadStorage.PHONE, "sd:1234-ABCD"), storage.volumes().map { it.id })

        // On the phone, as before, until the person chooses the card.
        prefs.update { it.copy(downloadStorage = card.id) }
        try {
            downloads.queue(listOf(song))
            assertTrue(downloads.runQueue())
            val onCard = downloads.fileFor(song)!!
            assertEquals(card.folder, onCard.parentFile)
            assertArrayEquals(audio, onCard.readBytes())
            assertEquals(setOf(song.key), downloads.doneKeys.first())

            // The card comes out: the song isn't playable, and is said to be on the card that isn't in.
            val aside = File(cardRoot.parentFile, cardRoot.name + "-out")
            assertTrue(cardRoot.renameTo(aside))
            cardIn = false
            downloads.storageChanged()
            assertEquals(emptySet<String>(), downloads.doneKeys.first())
            val away = downloads.all.first().single()
            assertTrue(away.away && !away.done)
            assertEquals(null, downloads.fileFor(song))

            // Downloads for the card wait for it (nothing lands on the phone behind the person's back).
            downloads.remove(song)
            downloads.queue(listOf(song))
            assertFalse(downloads.runQueue())
            assertEquals(null, downloads.fileFor(song))
            assertTrue(phone.folder.listFiles().orEmpty().none { it.extension != "" && it.length() > 0 })

            // The card goes back in: the song downloads to it.
            assertTrue(aside.renameTo(cardRoot))
            cardIn = true
            downloads.storageChanged()
            assertTrue(downloads.runQueue())
            assertEquals(card.folder, downloads.fileFor(song)!!.parentFile)

            // Moved to the phone: the song plays from there, and the card's copy is gone.
            assertEquals(1, downloads.move(phone))
            val onPhone = downloads.fileFor(song)!!
            assertEquals(phone.folder, onPhone.parentFile)
            assertArrayEquals(audio, onPhone.readBytes())
            assertTrue(card.folder.listFiles().orEmpty().isEmpty())
            // Nothing left to move.
            assertEquals(0, downloads.move(phone))

            // And back to the card.
            assertEquals(1, downloads.move(card))
            assertEquals(card.folder, downloads.fileFor(song)!!.parentFile)
            assertTrue(phone.folder.listFiles().orEmpty().none { it.name.endsWith(".moving") || it.length() == audio.size.toLong() })
            downloads.remove(song)
            assertEquals(null, downloads.fileFor(song))
        } finally {
            prefs.update { it.copy(downloadStorage = DownloadStorage.PHONE) }
        }
    }
}

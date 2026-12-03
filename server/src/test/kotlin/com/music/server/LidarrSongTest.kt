package com.music.server

import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.server.auth.User
import com.music.server.music.LidarrRequests
import com.music.server.sources.SourceKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Playing a song that isn't in the library gets that song from Lidarr: its album, monitored and searched for. */
class LidarrSongTest {
    /** A pretend Lidarr, which (like the real one) takes a moment to fetch a new artist's albums. */
    private inner class FakeLidarr {
        @Volatile var artists = "[]"
        /** How many times the albums are asked for before a new artist's albums are there. */
        @Volatile var albumsAfter = 0
        private var albumAsks = 0
        val monitored = CopyOnWriteArrayList<String>()
        val commands = CopyOnWriteArrayList<String>()
        val added = CopyOnWriteArrayList<String>()

        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path!!.substringBefore('?')
                    val url = request.requestUrl!!
                    return when {
                        request.getHeader("X-Api-Key") != "key" -> MockResponse().setResponseCode(401)
                        path == "/api/v1/artist" && request.method == "GET" -> MockResponse().setBody(artists)
                        path == "/api/v1/artist/lookup" -> MockResponse().setBody("""[{"artistName":"Radiohead","foreignArtistId":"a74b1b7f"}]""")
                        path == "/api/v1/rootfolder" -> MockResponse().setBody("""[{"id":1,"path":"/music","defaultQualityProfileId":2,"defaultMetadataProfileId":3}]""")
                        path == "/api/v1/qualityprofile" -> MockResponse().setBody("""[{"id":2,"name":"Lossless"}]""")
                        path == "/api/v1/metadataprofile" -> MockResponse().setBody("""[{"id":3,"name":"Standard"}]""")
                        path == "/api/v1/artist" && request.method == "POST" -> {
                            added += request.body.readUtf8()
                            artists = """[{"id":7,"artistName":"Radiohead"}]"""
                            MockResponse().setBody("""{"id":7,"artistName":"Radiohead"}""")
                        }
                        path == "/api/v1/album" && url.queryParameter("artistId") == "7" ->
                            MockResponse().setBody(if (albumAsks++ < albumsAfter) "[]" else ALBUMS)
                        path == "/api/v1/track" && url.queryParameter("artistId") == "7" -> MockResponse().setBody(TRACKS)
                        path == "/api/v1/album/monitor" && request.method == "PUT" -> {
                            monitored += request.body.readUtf8()
                            MockResponse().setResponseCode(202).setBody("[]")
                        }
                        path == "/api/v1/command" && request.method == "POST" -> {
                            commands += request.body.readUtf8()
                            MockResponse().setResponseCode(201).setBody("""{"id":1,"name":"AlbumSearch"}""")
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start()
        }
    }

    private val lidarr = FakeLidarr()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun stop() = lidarr.server.shutdown()

    private class Setup(val services: Services, val requests: LidarrRequests, val user: User)

    private fun setup(searchForMissingAlbums: Boolean = true): Setup = runBlocking {
        val services = testServices()
        val user = services.users.create("maddie", password = "correct horse")
        services.sources.create(
            ownerId = user.id, kind = SourceKind.LIDARR, name = "Lidarr",
            settings = buildJsonObject {
                put("serverUrl", lidarr.server.url("/").toString().trimEnd('/'))
                put("searchForMissingAlbums", searchForMissingAlbums)
            },
            secrets = buildJsonObject { put("apiKey", "key") },
        )
        val requests = LidarrRequests(services.db, services.sources, services.registry, OkHttpClient(), scope, services.clock, pollDelaysMs = List(5) { 10L })
        Setup(services, requests, user)
    }

    private fun Setup.play(title: String, album: String?) = runBlocking {
        requests.request(user, Track(SourceType.YOUTUBE_MUSIC, title, title, "Radiohead", album))?.join()
    }

    private fun albumIds(body: String) = Json.parseToJsonElement(body).jsonObject["albumIds"]!!.jsonArray.map { it.jsonPrimitive.int }

    private fun Setup.requestDetail(): String = runBlocking { requests.list(user).single().detail }

    @Test
    fun `a new artist's album with the song is searched for once Lidarr has fetched their albums`() {
        lidarr.albumsAfter = 2
        val setup = setup()
        setup.play("Paranoid Android", "OK Computer")

        assertEquals(1, lidarr.added.size)
        assertEquals(listOf(listOf(11)), lidarr.commands.map(::albumIds))
        assertTrue(lidarr.commands.single().contains("\"name\":\"AlbumSearch\""))
        // Albums the artist was added with are already monitored; this one isn't (say, by the metadata profile).
        assertEquals(listOf(listOf(11)), lidarr.monitored.map(::albumIds))
        assertTrue(lidarr.monitored.single().contains("\"monitored\":true"))
        val request = runBlocking { setup.requests.list(setup.user) }.single()
        assertEquals("added", request.status)
        assertEquals("Added to Lidarr as Radiohead · Searching for “OK Computer” in Lidarr, for “Paranoid Android”", request.detail)
    }

    @Test
    fun `an artist Lidarr already has still gets the song's album searched for`() {
        lidarr.artists = """[{"id":7,"artistName":"Radiohead"}]"""
        val setup = setup(searchForMissingAlbums = false)
        // Played from YouTube's "… - Single": the single it was played from is the one wanted
        // (already monitored, so it's only searched for).
        setup.play("Paranoid Android (Remastered)", "Paranoid Android - Single")

        assertTrue(lidarr.added.isEmpty())
        assertTrue(lidarr.monitored.isEmpty())
        assertEquals(listOf(listOf(13)), lidarr.commands.map(::albumIds))
        assertEquals("present", runBlocking { setup.requests.list(setup.user) }.single().status)
    }

    @Test
    fun `without the album played from, the studio album beats compilations and singles`() {
        lidarr.artists = """[{"id":7,"artistName":"Radiohead"}]"""
        val setup = setup()
        setup.play("Paranoid Android", null)
        assertEquals(listOf(listOf(11)), lidarr.commands.map(::albumIds))
    }

    @Test
    fun `songs from an album searched for lately don't search for it again`() {
        lidarr.artists = """[{"id":7,"artistName":"Radiohead"}]"""
        val setup = setup()
        setup.play("Paranoid Android", "OK Computer")
        setup.play("Airbag", "OK Computer")
        setup.play("Paranoid Android", "OK Computer")

        assertEquals(1, lidarr.commands.size)
        assertTrue(setup.requestDetail(), setup.requestDetail().endsWith("Lidarr is getting “OK Computer”, with “Airbag”"))
    }

    @Test
    fun `a song on no album in Lidarr is said so, and nothing is searched for`() {
        lidarr.artists = """[{"id":7,"artistName":"Radiohead"}]"""
        val setup = setup()
        setup.play("Lift", "Mystery Sessions")

        assertTrue(lidarr.commands.isEmpty())
        assertTrue(lidarr.monitored.isEmpty())
        assertEquals("Already in Lidarr · Lidarr has no album by Radiohead with “Lift”", setup.requestDetail())
        val status = runBlocking {
            setup.services.db.tx { one("SELECT status FROM lidarr_songs") { it.string("status") } }
        }
        assertEquals(LidarrRequests.SONG_NO_ALBUM, status)
    }

    @Test
    fun `a song Lidarr already has isn't searched for`() {
        lidarr.artists = """[{"id":7,"artistName":"Radiohead"}]"""
        val setup = setup()
        setup.play("Karma Police", "OK Computer")
        assertTrue(lidarr.commands.isEmpty())
        assertTrue(setup.requestDetail().endsWith("Lidarr already has “Karma Police”"))
    }

    @Test
    fun `a new artist with no album with the song is given up on after a while`() {
        lidarr.albumsAfter = 1
        val setup = setup()
        setup.play("Lift", null)
        assertEquals(1, lidarr.added.size)
        assertTrue(lidarr.commands.isEmpty())
        assertNull(runBlocking { setup.services.db.tx { one("SELECT lidarr_album_id FROM lidarr_songs") { it.intOrNull("lidarr_album_id") } } })
    }

    private companion object {
        val ALBUMS = """[
            {"id":11,"title":"OK Computer","artistId":7,"monitored":false,"releaseDate":"1997-05-21T00:00:00Z","albumType":"Album","secondaryTypes":[]},
            {"id":12,"title":"Radiohead: The Best Of","artistId":7,"monitored":true,"releaseDate":"1990-06-02T00:00:00Z","albumType":"Album","secondaryTypes":[{"id":1,"name":"Compilation"}]},
            {"id":13,"title":"Paranoid Android","artistId":7,"monitored":true,"releaseDate":"1997-05-26T00:00:00Z","albumType":"Single","secondaryTypes":[]},
            {"id":14,"title":"I Might Be Wrong","artistId":7,"monitored":true,"releaseDate":"2001-11-12T00:00:00Z","albumType":"Album","secondaryTypes":[{"id":3,"name":"Live"}]}
        ]"""
        val TRACKS = """[
            {"id":101,"title":"Airbag","albumId":11,"hasFile":false},
            {"id":102,"title":"Paranoid Android","albumId":11,"hasFile":false},
            {"id":103,"title":"Karma Police","albumId":11,"hasFile":true},
            {"id":121,"title":"Paranoid Android","albumId":12,"hasFile":false},
            {"id":131,"title":"Paranoid Android","albumId":13,"hasFile":false},
            {"id":141,"title":"Lift (Live)","albumId":14,"hasFile":false}
        ]"""
    }
}

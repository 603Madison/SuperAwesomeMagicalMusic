package com.music.server

import com.music.player.model.SourceType
import com.music.server.discover.ChartPage
import com.music.server.music.ApiTrack
import com.music.server.playlists.Listen
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.URLDecoder

/** The playlists the server makes, and playlists listed by when they were last used. */
class DiscoverTest {
    private suspend fun ApplicationTestBuilder.signIn(services: Services): Pair<HttpClient, String> {
        services.users.create("maddie", password = "correct horse")
        val client = createClient {}
        val token = client.post("/api/auth/login") { json("""{"username":"maddie","password":"correct horse","app":true,"deviceName":"Test"}""") }.obj().str("token")
        return client to "Bearer $token"
    }

    private suspend fun HttpClient.fetch(path: String, auth: String) = get(path) { header("Authorization", auth) }

    private fun JsonArray.names(key: String = "name") = map { it.jsonObject.str(key) }

    /** Wikipedia's tables come one cell to a line, or all on one; with links, notes and cells over several rows. */
    @Test
    fun `chart pages are read however their table is laid out`() {
        val lines = """
            Words before.
            {| class="wikitable sortable"
            ! № !! Title !! Artist(s)
            |-
            ! scope="row" | 1
            | "[[Happy (Pharrell Williams song)|Happy]]"
            | [[Pharrell Williams]]<ref name="a">Note | with a pipe</ref>
            |-
            ! scope="row" | 2
            | "[[Dark Horse (Katy Perry song)|Dark Horse]]"
            | rowspan="2" | [[Katy Perry]] featuring [[Juicy J]]
            |-
            ! scope="row" | 3
            | "Roar" / "Other Side"
            |}
        """.trimIndent()
        val songs = ChartPage.parse(2014, lines)
        assertEquals(listOf("Happy", "Dark Horse", "Roar"), songs.map { it.title })
        assertEquals(listOf("Pharrell Williams", "Katy Perry featuring Juicy J", "Katy Perry featuring Juicy J"), songs.map { it.artist })

        val oneLine = "{|\n! No. !! Title !! Artist\n|-\n|1 || \"[[Goodnight, Irene|Goodnight Irene]]\" || [[Gordon Jenkins]] & [[The Weavers]]\n|-\n|2 || \"\'\'[[Mona Lisa]]\'\'\" || {{sortname|Nat King|Cole}}\n|}"
        assertEquals(listOf("Goodnight Irene" to "Gordon Jenkins & The Weavers", "Mona Lisa" to "Nat King Cole"), ChartPage.parse(1950, oneLine).map { it.title to it.artist })
        assertEquals("Another page", ChartPage.redirect("#REDIRECT [[Another page#Section]]"))
    }

    @Test
    fun `every year since 1950 and every decade has its top hits`() {
        val charts = testServices().discover.charts
        assertTrue(charts.years.containsAll((1950..2025).toList()))
        for (year in charts.years) {
            val songs = charts.year(year)
            assertTrue("$year has ${songs.size}", songs.size >= 25)
            assertEquals("$year repeats a song's id", songs.size, songs.map { it.toTrack().sourceId }.distinct().size)
        }
        for (decade in 1950..2020 step 10) assertTrue(charts.decade(decade).size == 100)
        // A decade isn't all one year.
        assertEquals(10, charts.decade(1980).take(10).map { it.year }.distinct().size)
        // Songs by name: found in people's own sources when played, and kept in playlists like any other.
        assertTrue(charts.year(2014).all { it.toTrack().sourceId.startsWith("song:") && it.toTrack().via == null })
    }

    @Test
    fun `searching for a year or a decade finds its top hits, and a name finds one's own playlist`() = serverTest { services ->
        val (client, auth) = signIn(services)
        val maddie = services.users.byUsername("maddie")!!
        services.playlists.create(maddie.id, "Winter 2026-2027", "", emptyList())
        suspend fun curated(q: String) = client.fetch("/api/search?q=${q.replace(" ", "%20")}", auth).obj()["curated"]!!.jsonArray.map { it.jsonObject.str("id") }

        assertEquals(listOf("hits-2014", "hits-2010s"), curated("2014"))
        assertEquals("hits-2014", curated("top hits of 2014").first())
        assertEquals("hits-1980s", curated("80s").first())
        assertEquals("hits-1990s", curated("Nineties music").first())
        assertEquals("hits-1980s", curated("best of the 80's").first())
        assertTrue("hits-1950s" in curated("top hits"))
        // A year among other words, or one with no chart, isn't asking for them.
        assertEquals(emptyList<String>(), curated("Taylor Swift 1989"))
        assertEquals(emptyList<String>(), curated("1812"))
        assertEquals(listOf("new-artists"), curated("new artists"))

        val mine = client.fetch("/api/search?q=winter", auth).obj()["playlists"]!!.jsonArray
        assertEquals(listOf("Winter 2026-2027"), mine.names())
    }

    @Test
    fun `a chart opens with its songs, and unknown ones aren't there`() = serverTest { services ->
        val (client, auth) = signIn(services)
        val hits = client.fetch("/api/discover/hits-2014", auth).obj()
        assertEquals("2014 top hits", hits["summary"]!!.jsonObject.str("name"))
        assertEquals("Happy", hits["tracks"]!!.jsonArray.first().jsonObject.str("title"))
        for (id in listOf("hits-1812", "hits-1810s", "nope", "mix-")) assertEquals(id, HttpStatusCode.NotFound, client.fetch("/api/discover/$id", auth).status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/discover").status)
        // Nothing listened to yet: only the charts.
        val sections = client.fetch("/api/discover", auth).json().jsonArray
        assertEquals(listOf("Through the decades", "Year by year"), sections.names("title"))
        assertEquals("2020s top hits", sections[0].jsonObject["playlists"]!!.jsonArray.names().first())
        assertEquals("2000 top hits", sections[1].jsonObject["playlists"]!!.jsonArray.names().last())
    }

    @Test
    fun `playlists made for someone know what they love, and new artists are new to them`() {
        val deezer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val path = exchange.requestURI.path
                val q = exchange.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("q=") }?.let { URLDecoder.decode(it.drop(2), "UTF-8") }
                fun artist(id: Int) = """{"id":$id,"name":"${if (id <= 6) "Artist $id" else "Stranger $id"}"}"""
                val data = when {
                    path == "/search/artist" -> q!!.removePrefix("Artist ").toIntOrNull()?.let { listOf(artist(it)) }.orEmpty()
                    // Like them: another they already know, and some they don't.
                    path.endsWith("/related") -> listOf(1, 101, 102, 103).map(::artist)
                    path.endsWith("/top") -> path.split('/')[2].toInt().let { id ->
                        (1..4).map { """{"id":${id * 10 + it},"title":"Tune $id-$it","duration":200,"artist":${artist(id)},"album":{"title":"LP","md5_image":"${"a".repeat(32)}"}}""" }
                    }
                    else -> emptyList()
                }
                val body = """{"data":[${data.joinToString(",")}]}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            serverTest(testServices(deezerUrl = "http://127.0.0.1:${deezer.address.port}/")) { services ->
                val (client, auth) = signIn(services)
                val maddie = services.users.byUsername("maddie")!!
                val now = System.currentTimeMillis()
                val songs = (1..6).map { ApiTrack(SourceType.JELLYFIN, "id-$it", "Song $it", "Artist $it", "Album", 200_000, via = "x") }
                services.history.add(maddie.id, songs.flatMapIndexed { i, s -> (1..(8 - i)).map { Listen(s, now - 3 * 24 * 3_600_000L - it * 60_000L, 200_000, "web") } })

                val made = client.fetch("/api/discover", auth).json().jsonArray.first().jsonObject
                assertEquals("Made for you", made.str("title"))
                val names = made["playlists"]!!.jsonArray.names()
                assertTrue("$names", names.containsAll(listOf("Daily mix", "New artists for you", "Artist 1 mix")))

                val repeat = client.fetch("/api/discover/on-repeat", auth).obj()["tracks"]!!.jsonArray
                assertEquals("Song 1", repeat.first().jsonObject.str("title"))

                val new = client.fetch("/api/discover/new-artists", auth).obj()["tracks"]!!.jsonArray
                assertEquals(setOf("Stranger 101", "Stranger 102", "Stranger 103"), new.names("artist").toSet())
                assertTrue(new.first().jsonObject.str("sourceId").startsWith("song:dz-"))
                // The same all week.
                assertEquals(new, client.fetch("/api/discover/new-artists", auth).obj()["tracks"]!!.jsonArray)

                val mix = made["playlists"]!!.jsonArray.map { it.jsonObject }.first { it.str("name") == "Artist 1 mix" }.str("id")
                val mixed = client.fetch("/api/discover/$mix", auth).obj()["tracks"]!!.jsonArray.names("artist")
                assertTrue("Artist 1" in mixed && "Stranger 101" in mixed)
            }
        } finally {
            deezer.stop(0)
        }
    }

    @Test
    fun `playlists come by when they were last played or changed`() {
        var time = 1_000_000L
        serverTest(testServices(clock = { time })) { services ->
            services.users.create("maddie", password = "correct horse")
            val id = services.users.byUsername("maddie")!!.id
            suspend fun names() = services.playlists.list(id).map { it.name }
            val a = services.playlists.create(id, "Autumn", "", emptyList()).summary.id
            time += 1_000
            val b = services.playlists.create(id, "Birthday", "", emptyList()).summary.id
            time += 1_000
            services.playlists.create(id, "Winter", "", emptyList())
            assertEquals(listOf("Winter", "Birthday", "Autumn"), names())
            time += 1_000
            services.playlists.add(id, a, listOf(ApiTrack(SourceType.JELLYFIN, "1", "Song", "Artist", via = "x")))
            assertEquals("Autumn", names().first())
            time += 1_000
            services.playlists.played(id, b)
            assertEquals(listOf("Birthday", "Autumn", "Winter"), names())
            assertFalse(names().isEmpty())
        }
    }

    @Test
    fun `radio has one station of one's own`() = serverTest { services ->
        val (client, auth) = signIn(services)
        assertEquals(listOf("mine"), client.fetch("/api/radio/personal", auth).json().jsonArray.names("kind"))
        // Phones that kept another one's songs, or have it as a favourite, still get them.
        assertEquals(HttpStatusCode.OK, client.fetch("/api/radio/personal/rewind/lineup", auth).status)
    }
}

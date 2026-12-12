package com.music.server

import com.music.player.model.SourceType
import com.music.server.music.ApiTrack
import com.music.server.playlists.Listen
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The songs a personal station would put first, for a phone to keep (smart downloads). */
class LineupTest {
    @Test
    fun `a station's lineup is its top songs, for the person who asks`() = serverTest { services ->
        services.users.create("maddie", password = "correct horse")
        val maddie = services.users.byUsername("maddie")!!
        val now = System.currentTimeMillis()
        val songs = (1..6).map { ApiTrack(SourceType.JELLYFIN, "id-$it", "Song $it", "Artist $it", "Album", 200_000, via = "x") }
        services.history.add(maddie.id, songs.flatMapIndexed { i, s -> (1..(8 - i)).map { Listen(s, now - 3 * 24 * 3_600_000L - it * 60_000L, 200_000, "web") } })

        val client = createClient {}
        val token = client.post("/api/auth/login") { json("""{"username":"maddie","password":"correct horse","app":true,"deviceName":"Test"}""") }.obj().str("token")

        val response = client.get("/api/radio/personal/mine/lineup?count=4") { header("Authorization", "Bearer $token") }
        assertEquals(HttpStatusCode.OK, response.status)
        val titles = response.json().jsonArray.map { it.jsonObject["title"]!!.jsonPrimitive.content }
        assertEquals(4, titles.size)
        // Most played first, and the same again the next time asked.
        assertEquals("Song 1", titles.first())
        val again = client.get("/api/radio/personal/mine/lineup?count=4") { header("Authorization", "Bearer $token") }.json().jsonArray
            .map { it.jsonObject["title"]!!.jsonPrimitive.content }
        assertEquals(titles, again)
        // Every song says which source it's from (to be fetched again), and its art goes through the server.
        val first = response.json().jsonArray.first().jsonObject
        assertEquals("x", first["via"]!!.jsonPrimitive.content)

        // Not a station, and not signed in.
        assertEquals(HttpStatusCode.NotFound, client.get("/api/radio/personal/nope/lineup") { header("Authorization", "Bearer $token") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/radio/personal/mine/lineup").status)

        // Someone with no listening yet has nothing: an empty list, not an error.
        services.users.create("sam", password = "another one")
        val samToken = client.post("/api/auth/login") { json("""{"username":"sam","password":"another one","app":true,"deviceName":"Test"}""") }.obj().str("token")
        val empty = client.get("/api/radio/personal/mine/lineup") { header("Authorization", "Bearer $samToken") }
        assertEquals(HttpStatusCode.OK, empty.status)
        assertTrue(empty.bodyAsText().trim() == "[]")
    }
}

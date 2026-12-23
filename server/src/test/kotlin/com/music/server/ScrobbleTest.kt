package com.music.server

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** What people listen to, sent on to their ListenBrainz. */
class ScrobbleTest {
    private val sent = CopyOnWriteArrayList<String>()
    @Volatile private var answer = 200
    @Volatile private var now = 1_800_000_000_000

    private val listenBrainz = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Authorization") != "Token good-token") return MockResponse().setResponseCode(401)
                if (request.path == "/1/validate-token") return MockResponse().setBody("""{"valid":true,"user_name":"maddie-lb"}""")
                val body = request.body.readUtf8()
                if (answer == 200 && "Refused Song" in body) return MockResponse().setResponseCode(400)
                if (answer == 200) sent += Regex("\"track_name\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }
                // (Slow to answer, as over the internet: a listen has arrived before the server knows it has.)
                return MockResponse().setResponseCode(answer).setBody("{}").setHeadersDelay(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        start()
    }
    private val address get() = listenBrainz.url("/").toString().trimEnd('/')

    @After fun stop() = listenBrainz.shutdown()

    private fun services(local: Boolean = true) = testServices(
        config = ServerConfig(dataDir = java.nio.file.Files.createTempDirectory("samm-test").toFile(), adminPassword = "break-glass-pw", localSources = local),
        clock = { now },
    )

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.maddie(services: Services): HttpClient {
        services.users.create("maddie", password = "correct horse")
        return browser().also { it.post("/api/auth/login") { json("""{"username":"maddie","password":"correct horse"}""") } }
    }

    private suspend fun HttpClient.hear(title: String, at: Long = now, source: String = "JELLYFIN", id: String = title, station: String? = null) = post("/api/history") {
        csrf()
        json("""{"listens":[{"track":{"source":"$source","sourceId":"$id","title":"$title","artist":"Velvet Satellites"},"playedAt":$at,"listenedMs":200000,"client":"web"${station?.let { ",\"station\":\"$it\"" } ?: ""}}]}""")
    }

    private suspend fun HttpClient.scrobbling() = get("/api/me/scrobbling").obj()
    private suspend fun until(what: String, condition: suspend () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(20) }.also { check(what.isNotEmpty()) }

    @Test
    fun `listens go to ListenBrainz once, songs only, and wait while it's down`() {
        val services = services()
        serverTest(services) {
            val user = maddie(services)
            user.hear("Before Connecting")
            assertEquals("false", user.scrobbling().str("connected"))
            val connected = user.put("/api/me/scrobbling") { csrf(); json("""{"token":"good-token","url":"$address"}""") }
            assertEquals(connected.bodyAsText(), 200, connected.status.value)
            assertEquals("maddie-lb", connected.obj().str("username"))
            assertFalse("good-token" in user.get("/api/me/scrobbling").bodyAsText())

            user.hear("Neon Tidepool", at = now - 1000)
            user.hear("Neon Tidepool", at = now - 1000)
            user.hear("Alt Nation", source = "SIRIUSXM", id = "channel:x:altnation", station = "Alt Nation")
            user.hear("Radio Song", source = "SIRIUSXM", id = "song:1", station = "Alt Nation")
            until("both sent") { sent.size == 2 && user.scrobbling().str("waiting") == "0" }
            assertEquals(listOf("Neon Tidepool", "Radio Song"), sent.toList())

            // Without radio.
            user.put("/api/me/scrobbling") { csrf(); json("""{"radio":false}""") }
            user.hear("Another Radio Song", source = "SIRIUSXM", id = "song:2", station = "Alt Nation")
            assertEquals("0", user.scrobbling().str("waiting"))

            // Down for a while: kept, then sent.
            answer = 503
            user.hear("Paper Lanterns")
            until("the failure") { "error" in user.scrobbling() }
            assertEquals("1", user.scrobbling().str("waiting"))
            answer = 200
            services.scrobbles.send()
            assertEquals("not before its time", 2, sent.size)
            now += 2 * 60_000
            services.scrobbles.send()
            assertEquals("Paper Lanterns", sent.last())
            assertFalse("error" in user.scrobbling())

            // One it refuses doesn't hold up the rest.
            answer = 503
            user.hear("Refused Song")
            until("the failure") { "error" in user.scrobbling() }
            user.hear("Coastline Radio")
            answer = 200
            now += 2 * 60 * 60_000
            services.scrobbles.send()
            assertEquals("Coastline Radio", sent.last())
            assertEquals("0", user.scrobbling().str("waiting"))

            assertEquals("false", user.delete("/api/me/scrobbling") { csrf() }.obj().str("connected"))
            val before = sent.size
            user.hear("After Leaving")
            services.scrobbles.send()
            assertEquals(before, sent.size)
        }
    }

    @Test
    fun `a wrong token, and places people mustn't point the server at, are refused`() {
        val services = services(local = false)
        serverTest(services) {
            val user = maddie(services)
            suspend fun tryIt(token: String, at: String) = user.put("/api/me/scrobbling") { csrf(); json("""{"token":"$token","url":"$at"}""") }
            // The server's own machine isn't for anyone but an admin.
            assertEquals(400, tryIt("good-token", address).status.value)
            assertEquals(0, listenBrainz.requestCount)
            assertEquals(400, tryIt("good-token", "http://169.254.169.254").status.value)
            services.settings.update { it.copy(allowPersonalSources = false) }
            assertEquals(403, tryIt("good-token", "https://maloja.example.com").status.value)
            assertEquals("false", user.scrobbling().str("connected"))

            val admin = browser().also { it.post("/api/auth/login") { json("""{"username":"admin","password":"break-glass-pw"}""") } }
            val wrong = admin.put("/api/me/scrobbling") { csrf(); json("""{"token":"bad-token","url":"$address"}""") }
            assertEquals(400, wrong.status.value)
            assertTrue(wrong.bodyAsText(), "didn't accept" in wrong.bodyAsText())
            assertEquals(200, admin.put("/api/me/scrobbling") { csrf(); json("""{"token":"good-token","url":"$address"}""") }.status.value)
        }
    }
}

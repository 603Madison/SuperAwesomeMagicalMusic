package com.music.server

import com.music.player.model.SourceType
import com.music.player.quality.StreamQuality
import com.music.server.connect.PlayState
import com.music.server.music.ApiTrack
import com.music.server.sources.SourceKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The songs coming next in someone's queue are found before they're played. */
class PreloaderTest {
    private val titles = listOf("Neon Tidepool", "Paper Lanterns", "Fool's Gold", "Coastline Radio", "Glasshouse Summer", "Moth Light")
    private val asked = CopyOnWriteArrayList<String>()

    private fun item(i: Int) = """{"Id":"s$i","Name":"${titles[i]}","Artists":["Velvet Satellites"],"Album":"Low Orbit","RunTimeTicks":2000000000,
        "MediaSources":[{"Id":"ms","Container":"flac","MediaStreams":[{"Type":"Audio","Codec":"flac","BitRate":900000}]}]}"""

    private fun jellyfin() = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                asked += path
                return when {
                    path.startsWith("/Items") && "ids=" in path -> {
                        val id = Regex("ids=([^&]+)").find(path)!!.groupValues[1]
                        MockResponse().setBody("""{"Items":[${item(id.removePrefix("s").toInt())}],"TotalRecordCount":1}""")
                    }
                    path.startsWith("/Items") && "searchTerm=" in path -> {
                        val term = java.net.URLDecoder.decode(Regex("searchTerm=([^&]+)").find(path)!!.groupValues[1], "UTF-8").lowercase()
                        val found = titles.indices.filter { term in titles[it].lowercase() }
                        MockResponse().setBody("""{"Items":[${found.joinToString(",") { item(it) }}],"TotalRecordCount":${found.size}}""")
                    }
                    path.startsWith("/Items") || path.startsWith("/Artists") -> MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        start()
    }

    /** A song as a playlist made elsewhere names it: which source has it is worked out when it's played. */
    private fun song(i: Int) = ApiTrack(SourceType.YOUTUBE_MUSIC, "yt-$i", titles[i], "Velvet Satellites", durationMs = 200_000)

    @Test
    fun `the next songs in a queue are found ahead, and play without being looked for again`() = runBlocking {
        val server = jellyfin()
        try {
            val services = testServices()
            services.bootstrap()
            services.sources.create(
                ownerId = null, kind = SourceKind.JELLYFIN, name = "Jellyfin",
                settings = buildJsonObject {
                    put("serverUrl", server.url("/").toString().trimEnd('/'))
                    put("username", "u")
                    put("userId", "u1")
                },
                secrets = buildJsonObject { put("accessToken", "t") },
            )
            val admin = services.users.byUsername("admin")!!
            services.preloader.start()

            // Playing the first song; live radio in the queue is passed over.
            val radio = ApiTrack(SourceType.RADIO, "station-1", "Coast FM", "")
            val queue = listOf(song(0), song(1), radio, song(2), song(3), song(4), song(5))
            services.preloader.upcoming(admin.id, PlayState(track = queue[0], queue = queue, index = 0, playing = true))
            withTimeout(10_000) { while (services.preloader.looked.get() < 3) delay(20) }

            // The next three songs (not the radio station, nor anything further on) were found.
            for (i in 1..3) assertTrue(asked.toString(), asked.any { "ids=s$i" in it })
            assertFalse(asked.toString(), asked.any { "ids=s4" in it || "ids=s0" in it })

            // Playing one asks the library nothing: it was found already.
            asked.clear()
            val next = services.catalog.resolve(admin, song(1).toTrack(), via = null, StreamQuality.Original, thorough = false)
            assertEquals("s1", next.track.sourceId)
            assertTrue(asked.toString(), asked.isEmpty())

            // Asked again (it failed to play, say), it's looked for afresh.
            services.catalog.resolve(admin, song(1).toTrack(), via = null, StreamQuality.Original, thorough = false)
            assertTrue(asked.toString(), asked.any { "searchTerm=" in it })

            // Reports of the same queue don't look the same songs up again.
            val before = services.preloader.looked.get()
            repeat(5) { services.preloader.upcoming(admin.id, PlayState(track = queue[0], queue = queue, index = 0, playing = true, positionMs = it * 1000L)) }
            delay(300)
            assertEquals(before, services.preloader.looked.get())
        } finally {
            server.shutdown()
        }
    }
}

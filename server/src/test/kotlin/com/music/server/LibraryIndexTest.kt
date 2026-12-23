package com.music.server

import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.player.quality.StreamQuality
import com.music.server.music.LibraryIndex
import com.music.server.sources.SourceKind
import kotlinx.coroutines.runBlocking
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

/** The libraries' songs, indexed: a song's library copy is found without searching the library. */
class LibraryIndexTest {
    private val titles = mutableListOf("Neon Tidepool", "Paper Lanterns", "Fool's Gold", "Coastline Radio", "Glasshouse Summer")

    /** Songs from here on were added to the library lately (what Jellyfin lists as changed since a time). */
    @Volatile private var newFrom = Int.MAX_VALUE
    private val asked = CopyOnWriteArrayList<String>()

    private fun item(i: Int) = """{"Id":"s$i","Name":"${titles[i]}","Artists":["Velvet Satellites"],"Album":"Low Orbit","RunTimeTicks":2000000000,
        "MediaSources":[{"Id":"ms","Container":"flac","MediaStreams":[{"Type":"Audio","Codec":"flac","BitRate":900000}]}]}"""

    /** A Jellyfin with [titles], two songs a page; it notes every request. */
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
                    path.startsWith("/Items") && "minDateLastSaved=" in path -> {
                        val fresh = titles.indices.filter { it >= newFrom }
                        MockResponse().setBody("""{"Items":[${fresh.joinToString(",") { item(it) }}],"TotalRecordCount":${fresh.size}}""")
                    }
                    path.startsWith("/Items") -> {
                        val start = Regex("startIndex=(\\d+)").find(path)?.groupValues?.get(1)?.toInt() ?: 0
                        val page = titles.indices.drop(start).take(2)
                        MockResponse().setBody("""{"Items":[${page.joinToString(",") { item(it) }}],"TotalRecordCount":${titles.size}}""")
                    }
                    path.startsWith("/Artists") -> MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        start()
    }

    private fun fromYouTube(title: String) = Track(SourceType.YOUTUBE_MUSIC, "yt-$title", title, "Velvet Satellites", durationMs = 201_000)

    @Test
    fun `once indexed, a song's library copy is found without searching the library`() = runBlocking {
        val server = jellyfin()
        try {
            val services = testServices()
            services.bootstrap()
            val library = services.sources.create(
                ownerId = null, kind = SourceKind.JELLYFIN, name = "Jellyfin",
                settings = buildJsonObject {
                    put("serverUrl", server.url("/").toString().trimEnd('/'))
                    put("username", "u")
                    put("userId", "u1")
                },
                secrets = buildJsonObject { put("accessToken", "t") },
            )
            val admin = services.users.byUsername("admin")!!

            // Not indexed yet: the library is searched, as before.
            assertEquals(LibraryIndex.Answer.Unknown, services.libraryIndex.lookUp(library, fromYouTube("Paper Lanterns")))
            val before = services.catalog.resolve(admin, fromYouTube("Paper Lanterns"), via = null, StreamQuality.Original, thorough = false)
            assertEquals("s1", before.track.sourceId)
            assertTrue(asked.any { "searchTerm=" in it })

            // Indexed: every song, gone through two at a time, without each file's details (only
            // playing needs those, and Jellyfin is slow to work them out).
            services.libraryIndex.refreshAll()
            assertEquals(mapOf(library.id to titles.size), services.libraryIndex.sizes())
            assertTrue(asked.filter { "startIndex=" in it }.none { "MediaSources" in it })

            asked.clear()
            // "Fools Gold" from YouTube is the library's "Fool's Gold": found by the index alone.
            val found = services.catalog.resolve(admin, fromYouTube("Fools Gold"), via = null, StreamQuality.Original, thorough = false)
            assertEquals("s2", found.track.sourceId)
            assertEquals(SourceType.JELLYFIN, found.track.source)
            assertFalse(asked.toString(), asked.any { "searchTerm=" in it || it.startsWith("/Artists") })
            // Playing it asks for that one song's details.
            assertTrue(asked.any { "ids=s2" in it && "MediaSources" in it })

            // Not in the library: the index says so, and nothing is searched for.
            asked.clear()
            assertEquals(LibraryIndex.Answer.Missing, services.libraryIndex.lookUp(library, fromYouTube("Some Other Song")))
            runCatching { services.catalog.resolve(admin, fromYouTube("Some Other Song"), via = null, StreamQuality.Original, thorough = false) }
            assertFalse(asked.toString(), asked.any { "searchTerm=" in it || it.startsWith("/Artists") })

            // After a restart, the index kept on disk is ready at once: nothing is read from the library.
            asked.clear()
            val restarted = LibraryIndex(
                services.sources, services.registry, services.scope,
                db = com.music.server.db.Database.file(java.io.File(services.config.dataDir, "library-index.db").path),
            )
            assertEquals(mapOf(library.id to titles.size), restarted.sizes())
            assertEquals("s1", (restarted.lookUp(library, fromYouTube("Paper Lanterns")) as LibraryIndex.Answer.Found).track.sourceId)
            assertTrue(asked.toString(), asked.isEmpty())

            // A song added to the library: the next look asks only for what's new, not the whole library.
            titles += "Moth Light"
            newFrom = titles.lastIndex
            asked.clear()
            services.libraryIndex.refreshAll()
            assertTrue(asked.toString(), asked.all { "minDateLastSaved=" in it })
            assertEquals("s5", (services.libraryIndex.lookUp(library, fromYouTube("Moth Light")) as LibraryIndex.Answer.Found).track.sourceId)

            // A changed library isn't trusted to its old index until it's been gone through again.
            kotlinx.coroutines.delay(5) // A later time than it was indexed at.
            val changed = services.sources.update(library.id, name = "Home Jellyfin")
            assertEquals(LibraryIndex.Answer.Unknown, services.libraryIndex.lookUp(changed, fromYouTube("Paper Lanterns")))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a library that suddenly lists nothing doesn't empty its index`() = runBlocking {
        val server = jellyfin()
        try {
            var now = System.currentTimeMillis()
            val services = testServices(clock = { now })
            val library = services.sources.create(
                ownerId = null, kind = SourceKind.JELLYFIN, name = "Home",
                settings = buildJsonObject { put("serverUrl", server.url("/").toString().trimEnd('/')); put("username", "u"); put("userId", "u1") },
                secrets = buildJsonObject { put("accessToken", "t") },
            )
            services.libraryIndex.refreshAll()
            assertEquals(5, services.libraryIndex.sizes()[library.id])
            // A day on, Jellyfin is starting up again, and says it has nothing.
            titles.clear()
            now += 25L * 60 * 60 * 1000
            services.libraryIndex.refreshAll()
            assertEquals(5, services.libraryIndex.sizes()[library.id])
            assertTrue(services.libraryIndex.lookUp(library, fromYouTube("Paper Lanterns")) is LibraryIndex.Answer.Found)
        } finally {
            server.shutdown()
        }
    }
}

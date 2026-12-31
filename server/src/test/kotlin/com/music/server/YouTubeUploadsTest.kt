package com.music.server

import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.player.quality.StreamQuality
import com.music.player.sources.youtube.YouTubeMusicSource
import com.music.server.sources.SourceKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioStream
import java.net.Proxy

/** A YouTube Music song whose upload won't play is played from another upload of it. */
class YouTubeUploadsTest {
    private val media = MockWebServer().apply { start() }
    private val song = Track(SourceType.YOUTUBE_MUSIC, "upload-1", "Neon Tidepool", "Velvet Satellites", durationMs = 200_000)
    private var searches = 0

    @After
    fun stop() = media.shutdown()

    private fun youtube(failure: Exception) = object : YouTubeMusicSource(
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),
        lookUp = { id ->
            if (id == "upload-1") throw failure
            listOf(AudioStream.Builder().setId("251").setContent(media.url("/$id").toString(), true).setMediaFormat(MediaFormat.WEBMA_OPUS).setAverageBitrate(160).build())
        },
    ) {
        override suspend fun search(query: String, limit: Int): List<Track> {
            searches++
            return listOf(song, song.copy(sourceId = "karaoke", title = "Something Else"), song.copy(sourceId = "upload-2"))
        }
    }

    private suspend fun services(failure: Exception) = testServices().also { services ->
        services.bootstrap()
        services.registry.youtube = youtube(failure)
        services.sources.create(ownerId = null, kind = SourceKind.YOUTUBE_MUSIC, name = "YouTube Music", settings = JsonObject(emptyMap()), secrets = JsonObject(emptyMap()))
    }

    @Test
    fun `another upload plays when the song's own won't`() = runBlocking {
        media.enqueue(MockResponse().setResponseCode(206))
        val services = services(ContentNotAvailableException("This video is not available"))
        val found = services.catalog.resolve(services.users.byUsername("admin")!!, song, null, StreamQuality.Original, thorough = false)
        assertEquals("upload-2", found.track.sourceId)
        assertTrue(found.stream.url.endsWith("/upload-2"))
    }

    @Test
    fun `while YouTube turns everything away, nothing more is asked of it, and the person is told`() = runBlocking {
        val services = services(ReCaptchaException("Too many requests", "https://www.youtube.com"))
        val admin = services.users.byUsername("admin")!!
        val error = runCatching { services.catalog.resolve(admin, song, null, StreamQuality.Original, thorough = false) }.exceptionOrNull()
        assertTrue(error.toString(), "YouTube is refusing requests right now" in error?.message.orEmpty())
        assertEquals(0, searches)
        // Songs coming next aren't looked up ahead either.
        services.catalog.prepare(admin, song.copy(sourceId = "upload-3"), null, StreamQuality.Original)
        assertEquals(0, media.requestCount)
    }
}

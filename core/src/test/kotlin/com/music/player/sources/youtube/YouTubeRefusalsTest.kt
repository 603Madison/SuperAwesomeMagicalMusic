package com.music.player.sources.youtube

import com.music.player.quality.StreamQuality
import com.music.player.sources.SourceRefusingException
import com.music.player.sources.SourceUnavailableException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.stream.AudioStream
import java.net.Proxy

/** YouTube giving out addresses its own servers refuse, and turning requests away. */
class YouTubeRefusalsTest {
    private val media = MockWebServer().apply { start() }
    private var lookUps = 0
    private var failing: Exception? = null
    private val youtube = YouTubeMusicSource(OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(), lookUp = { id ->
        lookUps++
        failing?.let { throw it }
        listOf(
            AudioStream.Builder().setId("251").setContent(media.url("/$id/$lookUps").toString(), true)
                .setMediaFormat(MediaFormat.WEBMA_OPUS).setAverageBitrate(160).build(),
        )
    })

    @After
    fun stop() = media.shutdown()

    private fun answer(vararg codes: Int) = codes.forEach { media.enqueue(MockResponse().setResponseCode(it)) }

    private inline fun <reified T : Exception> fails(crossinline block: suspend () -> Unit): T = runBlocking {
        try {
            block()
        } catch (e: Exception) {
            assertTrue(e.toString(), e is T)
            return@runBlocking e as T
        }
        throw AssertionError("It should have failed")
    }

    @Test
    fun `an address that's refused is replaced before it's used, and a good one isn't tried again`() = runBlocking {
        answer(403, 206)
        assertEquals("/song/2", youtube.stream("song", StreamQuality.Original).url.substringAfter(media.port.toString()))
        assertEquals("/song/2", youtube.stream("song", StreamQuality.Original).url.substringAfter(media.port.toString()))
        assertEquals(2, media.requestCount)
    }

    @Test
    fun `refused twice, the song isn't available, and the next time asks afresh`() {
        answer(403, 403, 206)
        fails<SourceUnavailableException> { youtube.stream("song", StreamQuality.Original) }
        assertFalse(youtube.refusing)
        runBlocking { assertTrue(youtube.stream("song", StreamQuality.Original).url.endsWith("/song/3")) }
    }

    @Test
    fun `being turned away altogether is told apart from a song that won't play`() {
        failing = ContentNotAvailableException("This video is not available")
        assertFalse(fails<SourceUnavailableException> { youtube.stream("song", StreamQuality.Original) } is SourceRefusingException)
        assertFalse(youtube.refusing)
        failing = ReCaptchaException("Too many requests", "https://www.youtube.com")
        fails<SourceRefusingException> { youtube.stream("song", StreamQuality.Original) }
        assertTrue(youtube.refusing)
        // It answers again.
        failing = null
        answer(206)
        runBlocking { youtube.stream("song", StreamQuality.Original) }
        assertFalse(youtube.refusing)
    }
}

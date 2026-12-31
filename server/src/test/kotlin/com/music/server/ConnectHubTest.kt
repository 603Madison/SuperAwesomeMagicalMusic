package com.music.server

import com.music.server.connect.ConnectHub
import com.music.server.connect.PlayState
import com.music.server.connect.Outbound
import com.music.server.music.ApiTrack
import com.music.player.model.SourceType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Assert.assertEquals

class ConnectHubTest {
    private val song = PlayState(track = ApiTrack(SourceType.JELLYFIN, "s1", "Neon Tidepool", "Velvet Satellites"), playing = true)

    /** The list a device was told last, as "name playing". */
    private fun last(sent: List<String>) = ConnectHub.HubJson.decodeFromString(Outbound.serializer(), sent.last()).devices!!.map { it.id to (it.state?.playing == true) }.toMap()

    @Test
    fun `two changes at once leave every device with the newest list`() = runTest {
        val hub = ConnectHub()
        val slow = CompletableDeferred<Unit>()
        var holdOn = false
        val phone = mutableListOf<String>()
        val web = hub.join("u", "aaa-web-1", "Chrome", "web") { if (holdOn) { holdOn = false; slow.await() } }
        hub.join("u", "zzz-phone-1", "Pixel", "phone") { phone += it }
        holdOn = true
        // Telling everyone about the speaker is held up at the web player, and meanwhile it starts to play.
        launch { hub.join("u", "speaker-1", "Kitchen", "speaker") { } }
        runCurrent()
        launch { hub.report(web, song) }
        runCurrent()
        slow.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(mapOf("aaa-web-1" to true, "speaker-1" to false, "zzz-phone-1" to false), last(phone).toSortedMap().toMap())
    }

    @Test
    fun `a device that takes nothing in doesn't keep the others waiting`() = runTest {
        val hub = ConnectHub()
        var stuck = false
        val phone = mutableListOf<String>()
        val web = hub.join("u", "aaa-web-1", "Chrome", "web") { if (stuck) CompletableDeferred<Unit>().await() }
        hub.join("u", "zzz-phone-1", "Pixel", "phone") { phone += it }
        stuck = true
        hub.report(web, song)
        assertEquals(true, last(phone)["aaa-web-1"])
    }
}

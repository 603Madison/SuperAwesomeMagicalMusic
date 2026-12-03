package com.music.player.lidarr

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LidarrAlbumMatcherTest {
    private val studio = LidarrAlbum(1, "Folklore", releaseDate = "2020-07-24T00:00:00Z", albumType = "Album")
    private val deluxe = LidarrAlbum(2, "Folklore (Deluxe Edition)", releaseDate = "2020-08-18T00:00:00Z", albumType = "Album")
    private val live = LidarrAlbum(
        3, "Folklore: The Long Pond Studio Sessions", releaseDate = "2020-11-25T00:00:00Z", albumType = "Album",
        secondaryTypes = listOf(buildJsonObject { put("id", 3); put("name", "Live") }),
    )
    private val single = LidarrAlbum(4, "Cardigan", releaseDate = "2020-07-20T00:00:00Z", albumType = "Single")
    private val hits = LidarrAlbum(5, "Hits", releaseDate = "2019-01-01T00:00:00Z", albumType = "Album", secondaryTypes = listOf(JsonPrimitive("Compilation")))
    private val albums = listOf(studio, deluxe, live, single, hits)
    private val tracks = listOf(
        LidarrTrack(10, "cardigan", 1), LidarrTrack(11, "Cardigan", 2), LidarrTrack(12, "cardigan (live)", 3),
        LidarrTrack(13, "Cardigan", 4), LidarrTrack(14, "Cardigan", 5), LidarrTrack(15, "Exile (feat. Bon Iver)", 1, hasFile = true),
    )

    @Test
    fun `the album played from comes first, its title tidied up`() {
        assertEquals(5, LidarrAlbumMatcher.pick(albums, tracks, "Cardigan", "HITS")?.album?.id)
        // Editions count as the same album: the earlier one is had.
        assertEquals(1, LidarrAlbumMatcher.pick(albums, tracks, "Cardigan", "folklore (deluxe version)")?.album?.id)
        assertEquals(4, LidarrAlbumMatcher.pick(albums, tracks, "Cardigan", "Cardigan - Single")?.album?.id)
    }

    @Test
    fun `otherwise the earliest studio album, not a single, compilation or live album`() {
        val match = LidarrAlbumMatcher.pick(albums, tracks, "Cardigan", null)!!
        assertEquals(1, match.album.id)
        assertEquals(10, match.track?.id)
        // A live take is another recording.
        assertEquals(3, LidarrAlbumMatcher.pick(albums, tracks, "Cardigan (Live)", "Somewhere else")?.album?.id)
    }

    @Test
    fun `a song Lidarr has a file for is said to be had`() {
        assertTrue(LidarrAlbumMatcher.pick(albums, tracks, "exile", null)!!.alreadyHave)
    }

    @Test
    fun `with no track to go by, the album's title will do, and with neither nothing does`() {
        val byTitle = LidarrAlbumMatcher.pick(albums, emptyList(), "The 1", "Folklore")!!
        assertEquals(1, byTitle.album.id)
        assertNull(byTitle.track)
        assertNull(LidarrAlbumMatcher.pick(albums, tracks, "Willow", "Evermore"))
        assertNull(LidarrAlbumMatcher.pick(albums, tracks, "Willow", null))
    }
}

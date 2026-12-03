package com.music.player.sources.youtube

import com.music.player.browse.AlbumDetail
import com.music.player.browse.AlbumRef
import com.music.player.browse.ArtistDetail
import com.music.player.browse.ArtistRef
import com.music.player.browse.Browsable
import com.music.player.model.SourceType
import com.music.player.model.Track
import com.music.player.quality.StreamQuality
import com.music.player.quality.TierSelector
import com.music.player.sources.MusicSource
import com.music.player.sources.SourceStream
import com.music.player.sources.SourceUnavailableException
import com.music.player.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.playlist.PlaylistInfoItem
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.Locale

/**
 * YouTube Music via NewPipeExtractor. YouTube offers a handful of fixed audio-only formats
 * (roughly 48/50/70/128/160 kbps), so bitrate caps round down to the closest one.
 */
class YouTubeMusicSource(
    private val http: OkHttpClient,
    /** Whether YouTube Music is turned on. */
    private val enabled: suspend () -> Boolean = { true },
) : MusicSource, Browsable {
    override val type = SourceType.YOUTUBE_MUSIC

    private val service = ServiceList.YouTube

    @Volatile
    private var initialized = false

    override suspend fun isAvailable(): Boolean = enabled()

    override suspend fun search(query: String, limit: Int): List<Track> =
        searchFor(query, YoutubeSearchQueryHandlerFactory.MUSIC_SONGS).filterIsInstance<StreamInfoItem>().mapNotNull { it.toTrack() }.take(limit)

    override suspend fun searchArtists(query: String, limit: Int): List<ArtistRef> =
        searchFor(query, YoutubeSearchQueryHandlerFactory.MUSIC_ARTISTS).filterIsInstance<ChannelInfoItem>().map { it.toArtist() }.take(limit)

    override suspend fun searchAlbums(query: String, limit: Int): List<AlbumRef> =
        searchFor(query, YoutubeSearchQueryHandlerFactory.MUSIC_ALBUMS).filterIsInstance<PlaylistInfoItem>().map { it.toAlbum() }.take(limit)

    override suspend fun album(ref: AlbumRef): AlbumDetail {
        val (info, items) = playlistItems(ref.id, max = 300)
        val album = ref.copy(
            title = ref.title.ifBlank { info.name.orEmpty() },
            artist = ref.artist.ifBlank { TrackMatcher.cleanArtist(info.uploaderName.orEmpty()) },
            artworkUrl = ref.artworkUrl ?: info.thumbnails.largest(),
            trackCount = items.size,
        )
        // The songs are the album's, with its cover rather than their videos' stills.
        return AlbumDetail(album, items.mapNotNull { it.toTrack() }.map { it.copy(album = album.title, artworkUrl = album.artworkUrl ?: it.artworkUrl) })
    }

    /** YouTube Music's artist pages aren't open to NewPipe, so their songs and albums are searched for by name. */
    override suspend fun artist(ref: ArtistRef): ArtistDetail = coroutineScope {
        val songs = async { search(ref.name, 40).filter { TrackMatcher.isSameArtist(it.artist, ref.name) } }
        val albums = async { searchAlbums(ref.name, 40).filter { TrackMatcher.isSameArtist(it.artist, ref.name) } }
        ArtistDetail(ref, songs.await().take(10), albums.await())
    }

    private suspend fun searchFor(query: String, filter: String): List<InfoItem> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val handler = service.searchQHFactory.fromQuery(query, listOf(filter), "")
        SearchInfo.getInfo(service, handler).relatedItems
    }

    override suspend fun stream(sourceId: String, quality: StreamQuality): SourceStream = withContext(Dispatchers.IO) {
        val candidates = audioOf(sourceId)
        // Prefer Opus over AAC when both sit at the chosen bitrate: it sounds better per bit.
        val choice = TierSelector.choose(candidates.sortedBy { if (it.format.isOpus()) 1 else 0 }, quality) { it.kbps() }
            ?: throw SourceUnavailableException("YouTube Music has no playable audio for this song")
        choice.tier.toSourceStream(choice.withinCap)
    }

    /** Every copy of the song YouTube offers, best first (the server's stream test tries each). */
    suspend fun allStreams(sourceId: String): List<SourceStream> = withContext(Dispatchers.IO) {
        audioOf(sourceId).sortedByDescending { it.kbps() }.map { it.toSourceStream(withinCap = true) }
    }

    /**
     * The copies YouTube offers of [sourceId]. Finding them is most of the time a song takes to
     * start (about a second), and they're the same whatever quality is wanted, so they're kept
     * for a while: a song looked up ahead (or played again, or on another device) starts at once.
     * YouTube's addresses last some hours; these are kept well inside that.
     */
    private fun audioOf(sourceId: String): List<AudioStream> {
        val now = System.currentTimeMillis()
        audioCache[sourceId]?.let { (at, streams) -> if (now - at < AUDIO_CACHE_MS) return streams }
        ensureInitialized()
        val info = StreamInfo.getInfo(service, watchUrl(sourceId))
        val streams = info.audioStreams.filter {
            it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP && it.kbps() > 0
        }
        if (audioCache.size > AUDIO_CACHE_MAX) audioCache.entries.removeIf { now - it.value.first >= AUDIO_CACHE_MS }
        if (audioCache.size > AUDIO_CACHE_MAX) audioCache.clear()
        audioCache[sourceId] = now to streams
        return streams
    }

    override fun forget(sourceId: String) {
        audioCache.remove(sourceId)
    }

    private val audioCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<AudioStream>>>()

    private fun AudioStream.toSourceStream(withinCap: Boolean): SourceStream = SourceStream(
        url = content,
        headers = playbackHeaders(content),
        description = "${if (format.isOpus()) "Opus" else "AAC"} ${kbps()} kbps",
        withinCap = withinCap,
        fileExtension = format?.suffix ?: "m4a",
        kbps = kbps(),
        codec = if (format.isOpus()) "opus" else "aac",
    )

    /** The songs of a YouTube or YouTube Music playlist, and its name. */
    suspend fun playlist(url: String, max: Int = 1_000): Pair<String, List<Track>> {
        val (info, items) = playlistItems(url, max)
        return info.name.orEmpty() to items.mapNotNull { it.toTrack() }
    }

    private suspend fun playlistItems(url: String, max: Int): Pair<PlaylistInfo, List<StreamInfoItem>> = withContext(Dispatchers.IO) {
        ensureInitialized()
        val info = PlaylistInfo.getInfo(service, url)
        val items = info.relatedItems.toMutableList()
        var page = info.nextPage
        while (page != null && items.size < max) {
            val more = PlaylistInfo.getMoreItems(service, url, page)
            items += more.items
            page = more.nextPage
        }
        info to items.take(max)
    }

    override suspend fun findMatch(track: Track): Track? {
        if (track.source == type) return track
        return TrackMatcher.bestMatch(track, search(TrackMatcher.searchQuery(track), limit = 15))
    }

    private fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val locale = Locale.getDefault()
            NewPipe.init(
                NewPipeDownloader(http),
                Localization.fromLocale(locale),
                ContentCountry(locale.country.ifBlank { "US" }),
            )
            initialized = true
        }
    }

    private fun ChannelInfoItem.toArtist() = ArtistRef(SourceType.YOUTUBE_MUSIC, url, TrackMatcher.cleanArtist(name.orEmpty()), thumbnails.largest())

    private fun PlaylistInfoItem.toAlbum() = AlbumRef(
        source = SourceType.YOUTUBE_MUSIC,
        id = url,
        title = name.orEmpty(),
        artist = TrackMatcher.cleanArtist(uploaderName.orEmpty()).ifBlank { "Unknown artist" },
        artworkUrl = thumbnails.largest(),
        trackCount = streamCount.takeIf { it > 0 }?.toInt(),
    )

    private fun List<Image>.largest(): String? = maxByOrNull { it.width.coerceAtLeast(0) * it.height.coerceAtLeast(0) }?.url

    private fun StreamInfoItem.toTrack(): Track? {
        val id = videoId(url) ?: return null
        val artwork = thumbnails.largest()
        return Track(
            source = SourceType.YOUTUBE_MUSIC,
            sourceId = id,
            title = name,
            artist = TrackMatcher.cleanArtist(uploaderName.orEmpty()).ifBlank { "Unknown artist" },
            durationMs = duration.takeIf { it > 0 }?.times(1000),
            artworkUrl = artwork,
        )
    }

    /**
     * Streams must be fetched with the same kind of client YouTube issued them to. (YouTube's
     * Android and iOS clients stopped working in November 2026; NewPipe no longer uses them.)
     */
    private fun playbackHeaders(url: String): Map<String, String> {
        val localization = Localization.fromLocale(Locale.getDefault())
        return when {
            YoutubeParsingHelper.isVisionOsStreamingUrl(url) ->
                mapOf("User-Agent" to YoutubeParsingHelper.getVisionOsUserAgent(localization))
            else -> mapOf(
                "User-Agent" to NewPipeDownloader.BROWSER_USER_AGENT,
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/",
            )
        }
    }

    private fun AudioStream.kbps(): Int = when {
        averageBitrate > 0 -> averageBitrate
        bitrate > 0 -> bitrate / 1000
        else -> 0
    }

    private fun MediaFormat?.isOpus() = this == MediaFormat.WEBMA_OPUS || this == MediaFormat.OPUS

    companion object {
        private val VIDEO_ID = Regex("[?&]v=([A-Za-z0-9_-]{11})")

        fun videoId(url: String): String? = VIDEO_ID.find(url)?.groupValues?.get(1)

        fun watchUrl(videoId: String) = "https://www.youtube.com/watch?v=$videoId"

        /** How long the copies found of a song are kept (YouTube's addresses last some hours). */
        private const val AUDIO_CACHE_MS = 30L * 60 * 1000
        private const val AUDIO_CACHE_MAX = 5_000
    }
}

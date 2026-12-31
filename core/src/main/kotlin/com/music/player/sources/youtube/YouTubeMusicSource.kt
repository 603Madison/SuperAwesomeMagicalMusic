package com.music.player.sources.youtube

import com.music.player.CoreLog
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
import com.music.player.sources.SourceRefusingException
import com.music.player.sources.SourceStream
import com.music.player.sources.SourceUnavailableException
import com.music.player.sources.TrackMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.channel.ChannelInfoItem
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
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
import java.io.IOException
import java.util.Locale

/**
 * YouTube Music via NewPipeExtractor. YouTube offers a handful of fixed audio-only formats
 * (roughly 48/50/70/128/160 kbps), so bitrate caps round down to the closest one.
 */
open class YouTubeMusicSource(
    private val http: OkHttpClient,
    /** The audio YouTube offers of a song, by its id (NewPipe's answer, unless a test gives another). */
    private val lookUp: ((String) -> List<AudioStream>)? = null,
    /** Whether YouTube Music is turned on. */
    private val enabled: suspend () -> Boolean = { true },
) : MusicSource, Browsable {
    override val type = SourceType.YOUTUBE_MUSIC

    private val service = ServiceList.YouTube

    @Volatile
    private var initialized = false

    /** When YouTube last turned this app away altogether; 0 once it has answered again. */
    @Volatile
    private var refusedAt = 0L

    /** Whether YouTube has been turning requests away in the last few minutes. */
    val refusing: Boolean get() = refusedAt.let { it > 0 && System.currentTimeMillis() - it < REFUSING_MS }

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
        asking { SearchInfo.getInfo(service, handler).relatedItems }
    }

    /** Asks YouTube, and says plainly when it's turning this app away, or won't play an upload. */
    private fun <T> asking(ask: () -> T): T = try {
        ask().also { refusedAt = 0 }
    } catch (e: Exception) {
        val refused = generateSequence(e as Throwable) { it.cause }.take(5).any {
            it is SignInConfirmNotBotException || it is ReCaptchaException || "Got HTML document" in it.message.orEmpty()
        }
        when {
            refused -> {
                refusedAt = System.currentTimeMillis()
                throw SourceRefusingException("YouTube is refusing requests right now. Try again in a few minutes")
            }
            e is ContentNotAvailableException -> throw SourceUnavailableException("YouTube won't play this copy of the song (${e.message})")
            else -> throw e
        }
    }

    /** Another upload of [track], when the one with the id [not] won't play. */
    suspend fun another(track: Track, not: String): Track? =
        TrackMatcher.bestMatch(track, search(TrackMatcher.searchQuery(track), limit = 15).filter { it.sourceId != not })

    override suspend fun stream(sourceId: String, quality: StreamQuality): SourceStream = withContext(Dispatchers.IO) {
        val kept = audioCache[sourceId]?.let { System.currentTimeMillis() - it.first < AUDIO_CACHE_MS } == true
        val stream = pick(sourceId, quality)
        // YouTube gives out addresses that its own servers then refuse. A new one is tried out before
        // it's used: here another can still be asked for, or another copy of the song found.
        if (kept || answers(stream)) return@withContext stream
        CoreLog.w(TAG, "YouTube refused the address it gave for $sourceId; asking for another")
        forget(sourceId)
        delay(RETRY_MS)
        val second = pick(sourceId, quality)
        if (answers(second)) return@withContext second
        forget(sourceId)
        throw SourceUnavailableException("YouTube is refusing to send this song right now")
    }

    /** Whether YouTube's media server sends [stream]'s start (true as well when it can't be asked: playing it will tell). */
    private fun answers(stream: SourceStream): Boolean = try {
        val request = Request.Builder().url(stream.url).apply { stream.headers.forEach { (name, value) -> header(name, value) } }.header("Range", "bytes=0-1").build()
        http.newCall(request).execute().use { it.code !in REFUSED }
    } catch (e: IOException) {
        true
    }

    private fun pick(sourceId: String, quality: StreamQuality): SourceStream {
        val candidates = audioOf(sourceId)
        // Prefer Opus over AAC when both sit at the chosen bitrate: it sounds better per bit.
        val choice = TierSelector.choose(candidates.sortedBy { if (it.format.isOpus()) 1 else 0 }, quality) { it.kbps() }
            ?: throw SourceUnavailableException("YouTube Music has no playable audio for this song")
        return choice.tier.toSourceStream(choice.withinCap)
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
        val streams = asking { lookUp?.invoke(sourceId) ?: run { ensureInitialized(); StreamInfo.getInfo(service, watchUrl(sourceId)).audioStreams } }.filter {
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

        private const val TAG = "YouTube"
        private val REFUSED = setOf(401, 403, 404, 410)
        private const val RETRY_MS = 500L
        /** How long after being turned away YouTube counts as [refusing]. */
        private const val REFUSING_MS = 3L * 60 * 1000
    }
}

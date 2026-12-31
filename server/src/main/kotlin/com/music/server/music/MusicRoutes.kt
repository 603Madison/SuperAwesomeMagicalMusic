package com.music.server.music

import com.music.player.lyrics.LyricsRepository
import com.music.player.net.Http
import com.music.player.quality.StreamQuality
import com.music.player.settings.JellyfinConfig
import com.music.player.sources.TrackMatcher
import com.music.player.sources.jellyfin.JellyfinSource
import com.music.player.sources.youtube.YouTubeMusicSource
import com.music.server.sources.SourceKind
import com.music.server.sources.StoredSource
import com.music.server.ApiError
import com.music.server.Services
import com.music.server.discover.CuratedSummary
import com.music.server.discover.out
import com.music.server.playlists.PlaylistSummary
import com.music.server.playlists.out
import com.music.server.auth.requireUser
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

@Serializable
data class LyricLineView(val timeMs: Long? = null, val text: String)

@Serializable
data class LyricsView(val lines: List<LyricLineView>, val source: String = "", val synced: Boolean = false)

@Serializable
data class LyricsRequest(val track: ApiTrack)

/**
 * A search's results: [top], [songs], [artists] and [albums] across all the person's sources;
 * [groups] is each source's songs as it found them (for older apps).
 */
@Serializable
data class SearchResponse(
    val query: String,
    val groups: List<SearchGroup>,
    val top: TopView? = null,
    val songs: List<ApiTrack> = emptyList(),
    val artists: List<ArtistSummary> = emptyList(),
    val albums: List<AlbumSummary> = emptyList(),
    /** The person's own playlists with the words in their name. */
    val playlists: List<PlaylistSummary> = emptyList(),
    /** Playlists the server makes that it could mean ("2014": 2014's top hits). */
    val curated: List<CuratedSummary> = emptyList(),
)

@Serializable
data class ResolveRequest(
    val track: ApiTrack,
    /** Bitrate cap in kbps; 0 for the original quality. */
    val kbps: Int = 0,
    /** The codecs the player can play (flac, mp3, aac, opus…); empty means the usual ones. */
    val codecs: List<String> = emptyList(),
    /** Compare every service for the best copy (slower; for downloads and fast connections). */
    val thorough: Boolean = false,
)

@Serializable
data class ResolvedStream(
    /** The copy that will play, which may be another service's copy of the song asked for. */
    val track: ApiTrack,
    val streamUrl: String,
    val description: String,
    val kbps: Int? = null,
    val withinCap: Boolean = true,
    val gainDb: Float? = null,
    /** Whether the player can seek in it by itself; if not, it asks again with `start`. */
    val seekable: Boolean,
    val transcoded: Boolean,
    /** The file extension to save it under. */
    val extension: String,
)

fun Route.musicRoutes(services: Services) {
    get("/api/search") {
        val user = call.requireUser(services)
        val query = call.request.queryParameters["q"]?.trim().orEmpty()
        if (query.isEmpty()) return@get call.respond(SearchResponse(query, emptyList()))
        if (query.length > 200) throw ApiError.badRequest("That search is too long")
        val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 50) ?: 25
        val (groups, results) = services.browser.search(user, query, limit)
        val playlists = services.playlists.named(user.id, query)
        val curated = services.discover.search(user, query)
        val views = services.views
        call.respond(
            SearchResponse(
                query = query,
                groups = groups.map { group -> group.copy(tracks = group.tracks.map(services.artwork::outgoing)) },
                top = views.top(results.top),
                songs = results.songs.map(views::track),
                artists = results.artists.map(views::artist),
                albums = results.albums.map(views::album),
                playlists = playlists.map { it.out(services) },
                curated = curated.map { it.out(services.artwork) },
            ),
        )
    }

    // An artist's page: by the id a search gave, or by name (a song's artist).
    get("/api/artist") {
        val user = call.requireUser(services)
        val params = call.request.queryParameters
        val key = params["id"]?.let(BrowseKey::decode)
            ?: params["name"]?.trim()?.takeIf { it.isNotEmpty() && it.length < 300 }?.let { BrowseKey.artist(TrackMatcher.primaryArtist(it)) }
            ?: throw ApiError.badRequest("Which artist?")
        call.respond(services.views.artistPage(services.browser.artist(user, key)))
    }

    // An album: by the id a search gave, or by title and artist (a song's album).
    get("/api/album") {
        val user = call.requireUser(services)
        val params = call.request.queryParameters
        val key = params["id"]?.let(BrowseKey::decode)
            ?: params["title"]?.trim()?.takeIf { it.isNotEmpty() && it.length < 300 }?.let { BrowseKey.album(it, params["artist"]?.trim().orEmpty()) }
            ?: throw ApiError.badRequest("Which album?")
        call.respond(services.views.albumPage(services.browser.album(user, key)))
    }

    post("/api/play/resolve") {
        val user = call.requireUser(services)
        call.respond(resolveStream(services, user, call.receive<ResolveRequest>()))
    }

    get("/api/stream") {
        val user = call.requireUser(services)
        val params = call.request.queryParameters
        val source = services.sources.accessible(user, params["via"].orEmpty())?.takeIf { it.enabled }
            ?: throw ApiError.notFound("That source isn't available")
        val id = params["id"]?.takeIf { it.isNotBlank() && it.length < 500 } ?: throw ApiError.badRequest("Which song?")
        val quality = qualityOf(params["kbps"]?.toIntOrNull() ?: 0)
        val codecs = codecsOf(params["codecs"])
        val start = params["start"]?.toDoubleOrNull()?.coerceIn(0.0, 24.0 * 3600) ?: 0.0
        val stream = services.catalog.streamOf(source, id, quality)
        val plan = services.streamer.plan(stream, quality, codecs, start)
        services.streamer.respond(call, stream, plan, start) { services.catalog.streamOf(source, id, quality, fresh = true) }
    }

    // What the server sees when it fetches a song: finding it on the service, then the first
    // part of the audio (the details window links here, to tell a blocked service from a slow one).
    get("/api/diagnostics/stream") {
        val user = call.requireUser(services)
        val params = call.request.queryParameters
        val source = services.sources.accessible(user, params["via"].orEmpty())?.takeIf { it.enabled }
            ?: throw ApiError.notFound("That source isn't available")
        val id = params["id"]?.takeIf { it.isNotBlank() && it.length < 500 } ?: throw ApiError.badRequest("Which song?")
        val lines = streamTest(services, source, id, qualityOf(params["kbps"]?.toIntOrNull() ?: 0))
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respondText(lines.joinToString("\n", postfix = "\n"), ContentType.Text.Plain)
    }

    // ffmpeg's way in to a stream it's converting; only from the server itself.
    get("/internal/relay/{id}") {
        val address = call.request.local.remoteAddress
        val loopback = runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)
        if (!loopback) throw ApiError.notFound()
        services.streamer.relay(call, call.parameters["id"].orEmpty())
    }

    // Artwork is small and many images load at once (a page of radio stations' logos): an image
    // server that hangs mustn't hold the browser's few connections, so time limits are short and
    // addresses that failed aren't tried again for a while.
    val artHttp = services.http.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    // Images from anywhere else may not reach the server's own machine (see artworkTrusted).
    val guardedArtHttp = artHttp.newBuilder()
        .addNetworkInterceptor(com.music.server.util.NetworkGuard.interceptor(com.music.server.util.NetworkGuard.Reach.NO_LOOPBACK))
        .build()
    val artFailures = ConcurrentHashMap<String, Long>()
    get(Artwork.PATH) {
        val params = call.request.queryParameters
        val upstream = params["u"].orEmpty()
        if (upstream.isEmpty() || !services.artwork.verify(upstream, params["s"].orEmpty())) throw ApiError.notFound()
        val px = params["px"]?.toIntOrNull()?.coerceIn(32, 2048)
        val sized = Artwork.sized(upstream, px)
        artFailures[sized]?.let { if (services.clock() - it < ART_RETRY_MS) throw ApiError.notFound() }
        // A Subsonic server's covers need its credentials, which their addresses leave out.
        val fetched = services.registry.authorizeArtwork(sized) ?: sized
        val (type, bytes) = withContext(Dispatchers.IO) {
            try {
                val client = if (services.registry.artworkTrusted(sized)) artHttp else guardedArtHttp
                client.newCall(Request.Builder().url(fetched).build()).execute().use { response ->
                    val type = response.header(HttpHeaders.ContentType).orEmpty()
                    val body = response.body
                    // Only images: anything else from our address could be used against the web player.
                    if (!response.isSuccessful || !type.startsWith("image/") || type.contains("svg")) {
                        throw ApiError.notFound()
                    }
                    if (body.contentLength() > MAX_ART_BYTES) throw ApiError.notFound()
                    val bytes = body.byteStream().use { it.readNBytes(MAX_ART_BYTES + 1) }
                    if (bytes.size > MAX_ART_BYTES) throw ApiError.notFound()
                    type to bytes
                }
            } catch (e: IOException) {
                if (artFailures.size > 5_000) artFailures.clear()
                artFailures[sized] = services.clock()
                throw ApiError.notFound()
            } catch (e: ApiError) {
                artFailures[sized] = services.clock()
                throw e
            }
        }
        call.response.header(HttpHeaders.CacheControl, "public, max-age=604800, immutable")
        call.response.header("Content-Security-Policy", "default-src 'none'; sandbox")
        call.respondBytes(bytes, ContentType.parse(type))
    }

    // Lyrics for the song playing: from its Jellyfin library if it has them, else LRCLIB.
    val lyricsByLibrary = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, LyricsRepository>>()
    post("/api/lyrics") {
        val user = call.requireUser(services)
        val track = services.artwork.incoming(call.receive<LyricsRequest>().track)
        val library = track.via?.let { services.sources.accessible(user, it) }?.takeIf { it.kind == SourceKind.JELLYFIN }
        val key = library?.id ?: ""
        val repository = lyricsByLibrary[key]?.takeIf { it.first == (library?.updatedAt ?: 0) }?.second
            ?: LyricsRepository(
                services.http,
                library?.let { services.registry.jellyfin(it) } ?: JellyfinSource(services.http, config = { JellyfinConfig() }, deviceId = { "samm-server" }),
                Http.USER_AGENT,
            ).also { lyricsByLibrary[key] = (library?.updatedAt ?: 0L) to it }
        val found = try {
            repository.find(track.toTrack())
        } catch (e: IOException) {
            null
        }
        call.respond(
            found?.let { lyrics -> LyricsView(lyrics.lines.map { LyricLineView(it.timeMs, it.text) }, lyrics.source, lyrics.synced) }
                ?: LyricsView(emptyList()),
        )
    }

    get("/api/lidarr/requests") {
        val user = call.requireUser(services)
        call.respond(services.lidarr.list(user))
    }
}

/** Where [request]'s song plays from for [user]: the copy picked, and the server's address for it. */
internal suspend fun resolveStream(services: Services, user: com.music.server.auth.User, request: ResolveRequest): ResolvedStream {
    val wanted = services.artwork.incoming(request.track)
    val quality = qualityOf(request.kbps)
    val codecs = codecsOf(request.codecs.joinToString(","))
    val resolution = services.catalog.resolve(user, wanted.toTrack(), wanted.via, quality, request.thorough)
    val plan = services.streamer.plan(resolution.stream, quality, codecs, start = 0.0)
    val url = buildString {
        append("/api/stream?via=").append(resolution.source.id.encodeURLParameter())
        append("&id=").append(resolution.track.sourceId.encodeURLParameter())
        append("&kbps=").append(quality.toStored())
        if (codecs != null) append("&codecs=").append(codecs.sorted().joinToString(",").encodeURLParameter())
    }
    return ResolvedStream(
        track = services.artwork.outgoing(ApiTrack.of(resolution.track, resolution.source.id)),
        streamUrl = url,
        description = plan.format?.let { format ->
            "${resolution.stream.description} → ${format.name}${plan.kbps?.let { " $it kbps" } ?: ""}"
        } ?: resolution.stream.description,
        kbps = plan.kbps ?: resolution.stream.kbps,
        withinCap = resolution.stream.withinCap || plan.transcoded,
        gainDb = resolution.stream.gainDb,
        seekable = !plan.transcoded && resolution.stream.supportsRangeRequests,
        transcoded = plan.transcoded,
        extension = plan.format?.extension ?: resolution.stream.fileExtension,
    )
}

private const val MAX_ART_BYTES = 10 * 1024 * 1024
private const val ART_RETRY_MS = 30L * 60 * 1000

fun qualityOf(kbps: Int): StreamQuality = StreamQuality.fromStored(kbps)

/** The codecs named in [raw] that the server knows, or null to assume the usual ones play. */
fun codecsOf(raw: String?): Set<String>? =
    raw?.split(',')?.map { it.trim().lowercase() }?.filter { it in Streamer.KNOWN_CODECS }?.toSet()?.takeIf { it.isNotEmpty() }

/**
 * What the server sees when it fetches a song: finding it on the service, then the first part of
 * the audio, the way a player asks (a blocked service, or a slow one?). YouTube offers a handful
 * of copies; one can trickle while another flies, so each is tried.
 */
suspend fun streamTest(services: Services, source: StoredSource, id: String, quality: StreamQuality): List<String> {
    val lines = mutableListOf("Stream test: $id on ${source.name}, ${quality.toStored().takeIf { it > 0 }?.let { "up to $it kbps" } ?: "original quality"}")
    val started = System.nanoTime()
    val stream = try {
        services.catalog.streamOf(source, id, quality, fresh = true)
    } catch (e: Exception) {
        lines += "Finding the song failed after ${(System.nanoTime() - started) / 1_000_000} ms: ${e.message ?: e}"
        return lines
    }
    lines += "Found it in ${(System.nanoTime() - started) / 1_000_000} ms: ${stream.description}"
    lines += services.streamer.probe(stream)
    val youtube = services.registry.music(source) as? YouTubeMusicSource ?: return lines
    val others = runCatching { youtube.allStreams(id) }.getOrElse { emptyList() }.filter { it.description != stream.description }
    for (other in others) {
        lines += ""
        lines += "Also offered: ${other.description}"
        lines += services.streamer.probe(other, maxBytes = 512 * 1024L, maxMs = 6_000L)
    }
    return lines
}

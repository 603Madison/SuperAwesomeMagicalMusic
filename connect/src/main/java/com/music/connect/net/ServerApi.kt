package com.music.connect.net

import com.music.player.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

// The server's API (server/src/main/kotlin), as the app uses it.

@Serializable
data class ApiTrack(
    val source: SourceType,
    val sourceId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val artworkUrl: String? = null,
    val isrc: String? = null,
    /** The saved source on the server the song came from. */
    val via: String? = null,
) {
    /** Identifies the song (and the source it came from) everywhere in the app. */
    val key: String get() = "${via.orEmpty()}|${source.name}:$sourceId"

    val isChannel: Boolean get() = source == SourceType.SIRIUSXM && sourceId.startsWith("channel:")
    val isStationTrack: Boolean get() = source == SourceType.SIRIUSXM && sourceId.startsWith("stationtrack:")
    val isRadio: Boolean get() = source == SourceType.RADIO

    /** One of the person's own stations (their Radio, Rewind or Discovery), made by the server. */
    val isPersonal: Boolean get() = source == SourceType.RADIO && via == PERSONAL

    /** A Pandora artist station itself (kept as a favourite; played by starting the station). */
    val isPandoraStation: Boolean get() = source == SourceType.SIRIUSXM && sourceId.startsWith(PANDORA_STATION)

    /** The Pandora station a station track, or a station, is. */
    val pandoraStationId: String? get() = when {
        isPandoraStation -> sourceId.removePrefix(PANDORA_STATION)
        isStationTrack -> sourceId.removePrefix("stationtrack:").substringBefore(':')
        else -> null
    }

    companion object {
        const val PANDORA_STATION = "channel:artist-station:"
        const val PERSONAL = "personal"
    }

    /** Live: no end and no seeking (SiriusXM channels, radio stations). */
    val isLive: Boolean get() = isChannel || isRadio

    /** Can be downloaded and kept in playlists (live radio and station tracks can't). */
    val isSong: Boolean get() = !isLive && !isStationTrack

    /** A song a playlist names that wasn't found in any source: shown greyed out, never played. */
    val isMissing: Boolean get() = sourceId.startsWith("missing:")
}

@Serializable
data class User(
    val id: String,
    val username: String,
    val displayName: String,
    val role: String,
    val oidc: Boolean = false,
    val hasPassword: Boolean = false,
)

@Serializable
data class OidcButton(val label: String)

@Serializable
data class AuthConfig(val serverName: String, val version: String, val localLogin: Boolean, val oidc: OidcButton? = null)

@Serializable
data class SignedIn(val user: User, val token: String? = null)

@Serializable
data class Me(val user: User)

/** A code sign-in, started: show [userCode] and [verificationUri]; ask every [interval] seconds. */
@Serializable
data class DeviceStart(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val verificationUriComplete: String = verificationUri,
    val interval: Int = 5,
    val expiresIn: Int = 600,
)

/** How a code sign-in is going: pending, slow_down, approved (with a token), denied or expired. */
@Serializable
data class DevicePoll(val status: String, val interval: Int? = null, val user: User? = null, val token: String? = null, val message: String? = null)

@Serializable
data class SearchGroup(val sourceId: String, val sourceName: String, val kind: String, val tracks: List<ApiTrack>, val error: String? = null)

/** An artist, wherever they were found; [id] opens their page. */
@Serializable
data class ArtistSummary(val id: String, val name: String, val artworkUrl: String? = null)

/** An album, wherever it was found; [id] opens it, [artistId] its artist. */
@Serializable
data class AlbumSummary(
    val id: String,
    val title: String,
    val artist: String,
    val artistId: String,
    val year: Int? = null,
    val artworkUrl: String? = null,
    val trackCount: Int? = null,
)

/** The likeliest match: an artist, an album or a song, as [kind] says. */
@Serializable
data class TopResult(val kind: String, val artist: ArtistSummary? = null, val album: AlbumSummary? = null, val track: ApiTrack? = null)

/** One set of results across all the person's sources ([groups] is each source's songs, from older servers). */
@Serializable
data class SearchResponse(
    val query: String,
    val groups: List<SearchGroup> = emptyList(),
    val top: TopResult? = null,
    val songs: List<ApiTrack> = emptyList(),
    val artists: List<ArtistSummary> = emptyList(),
    val albums: List<AlbumSummary> = emptyList(),
    /** The person's own playlists with the words in their name. */
    val playlists: List<PlaylistSummary> = emptyList(),
    /** Playlists the server makes that it could mean ("2014": 2014's top hits). */
    val curated: List<CuratedSummary> = emptyList(),
) {
    /** The songs found, from any server version. */
    val allSongs: List<ApiTrack> get() = songs.ifEmpty { groups.sortedByDescending { it.kind == "JELLYFIN" || it.kind == "SUBSONIC" }.flatMap { it.tracks } }
}

/** A playlist the server makes. Its cover is its songs', or its [badge] ("80s") on its [colors]. */
@Serializable
data class CuratedSummary(
    val id: String,
    val name: String,
    val description: String = "",
    /** personal, decade or year. */
    val kind: String = "personal",
    /** Null while its songs are being picked. */
    val count: Int? = null,
    val artwork: List<String> = emptyList(),
    val badge: String? = null,
    val colors: List<String> = emptyList(),
)

@Serializable
data class CuratedSection(val title: String, val playlists: List<CuratedSummary>)

@Serializable
data class CuratedPlaylist(val summary: CuratedSummary, val tracks: List<ApiTrack>)

@Serializable
data class ArtistPage(val artist: ArtistSummary, val topSongs: List<ApiTrack>, val albums: List<AlbumSummary> = emptyList(), val singles: List<AlbumSummary> = emptyList())

@Serializable
data class AlbumPage(val album: AlbumSummary, val tracks: List<ApiTrack>)

@Serializable
data class FoundAgain(val playlist: Playlist, val found: Int, val stillMissing: Int)

@Serializable
data class ImportResult(val playlist: Playlist, val found: Int, val missing: List<String> = emptyList(), val note: String? = null)

@Serializable
data class ResolvedStream(
    val track: ApiTrack,
    val streamUrl: String,
    val description: String,
    val kbps: Int? = null,
    val withinCap: Boolean = true,
    val gainDb: Float? = null,
    val seekable: Boolean = true,
    val transcoded: Boolean = false,
    val extension: String = "",
)

@Serializable
data class PlaylistSummary(
    val id: String,
    val name: String,
    val description: String = "",
    val count: Int = 0,
    val durationMs: Long = 0,
    val createdAt: Long = 0,
    val updatedAt: Long = 0,
    val revision: Long = 0,
    val artwork: List<String> = emptyList(),
    /** Whether it's this person's own (false: someone shared it with them). */
    val mine: Boolean = true,
    /** Whose it is, when it's someone else's. */
    val owner: PlaylistPerson? = null,
    /** The people it's shared with (besides its owner). */
    val members: List<PlaylistPerson> = emptyList(),
    /** When it was last played, on any of the person's devices. */
    val playedAt: Long? = null,
)

/** Someone on the server: a playlist's owner, someone it's shared with, or who added a song. */
@Serializable
data class PlaylistPerson(val id: String, val username: String = "", val name: String = "") {
    /** What to call them. */
    val label: String get() = name.ifBlank { username }
}

/** A song in a playlist; [addedBy] says who put it there, on a shared playlist. */
@Serializable
data class PlaylistEntry(val entryId: String, val track: ApiTrack, val addedAt: Long = 0, val addedBy: PlaylistPerson? = null)

@Serializable
data class Playlist(val summary: PlaylistSummary, val entries: List<PlaylistEntry>)

/** A song listened to; [station] is the live channel or station it was heard on, if it was. */
@Serializable
data class Listen(val track: ApiTrack, val playedAt: Long, val listenedMs: Long = 0, val client: String = "android", val station: String? = null)

/** A year of listening, from the server (see its Wrapped). Minutes are listened time. */
@Serializable
data class Wrapped(
    val year: Int,
    val years: List<Int> = emptyList(),
    val soFar: Boolean = false,
    val listens: Int = 0,
    val minutes: Long = 0,
    val songs: Int = 0,
    val artists: Int = 0,
    val albums: Int = 0,
    val days: Int = 0,
    val topSongs: List<WrappedSong> = emptyList(),
    val topArtists: List<WrappedArtist> = emptyList(),
    val topAlbums: List<WrappedAlbum> = emptyList(),
    val topStations: List<WrappedShare> = emptyList(),
    val sources: List<WrappedShare> = emptyList(),
    val devices: List<WrappedShare> = emptyList(),
    val months: List<Long> = emptyList(),
    val hours: List<Long> = emptyList(),
    val weekdays: List<Long> = emptyList(),
    val biggestDay: WrappedDay? = null,
    val longestStreak: Int = 0,
    val firstSong: WrappedSong? = null,
    val onRepeat: WrappedRepeat? = null,
    val discoveries: List<WrappedArtist> = emptyList(),
    val newArtists: Int = 0,
    val personality: WrappedPersonality = WrappedPersonality("", ""),
)

@Serializable
data class WrappedSong(val track: ApiTrack, val plays: Int, val minutes: Long, val firstPlayedAt: Long? = null)

@Serializable
data class WrappedArtist(val name: String, val plays: Int, val minutes: Long, val artworkUrl: String? = null, val topSong: String? = null)

@Serializable
data class WrappedAlbum(val title: String, val artist: String, val plays: Int, val minutes: Long, val artworkUrl: String? = null)

@Serializable
data class WrappedShare(val name: String, val minutes: Long)

@Serializable
data class WrappedDay(val date: String, val minutes: Long, val listens: Int)

@Serializable
data class WrappedRepeat(val track: ApiTrack, val plays: Int, val date: String)

@Serializable
data class WrappedPersonality(val name: String, val description: String)

@Serializable
data class SourceView(val id: String, val kind: String, val name: String, val scope: String, val enabled: Boolean, val hidden: Boolean = false)

@Serializable
data class ChannelView(val track: ApiTrack, val number: Int? = null, val category: String = "", val locked: Boolean = false)

@Serializable
data class NowView(
    val title: String,
    val artist: String,
    val album: String? = null,
    val artworkUrl: String? = null,
    val startMs: Long = 0,
    val durationMs: Long = 0,
    val song: ApiTrack? = null,
)

@Serializable
data class ArtistView(val id: String, val name: String, val artworkUrl: String? = null, val stationId: String? = null, val entityType: String = "talent")

@Serializable
data class StationTracks(val station: ApiTrack, val tracks: List<ApiTrack>)

@Serializable
data class RadioNow(
    val title: String? = null,
    /** The song in full, where the station says (your FM tuner's stations): its cover, and the song for lyrics. */
    val now: NowView? = null,
)

/** One of the person's own stations, as the Radio tab lists it. */
@Serializable
data class PersonalStation(
    val track: ApiTrack,
    val kind: String,
    val name: String,
    val tagline: String,
    val ready: Boolean = true,
    val onAir: NowView? = null,
)

@Serializable
data class DjLine(val id: String, val text: String, val atMs: Long)

/** What Listen heard. */
@Serializable
data class ListenResult(
    val found: Boolean,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val artworkUrl: String? = null,
    /** A copy that plays, from the person's sources. */
    val song: ApiTrack? = null,
    /** Where the song was when the recording ended. */
    val positionMs: Long? = null,
    /** "library" or "audd". */
    val via: String? = null,
    val link: String? = null,
    val message: String? = null,
    val heardId: String? = null,
    /** Not sure yet: sent back with the next, longer try. */
    val candidate: String? = null,
)

/** A song Listen recognised (Recently heard). */
@Serializable
data class Heard(
    val id: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val artworkUrl: String? = null,
    val song: ApiTrack? = null,
    val via: String = "library",
    val link: String? = null,
    val at: Long = 0,
)

@Serializable
data class ListenStatus(
    val learned: Int = 0,
    val total: Int = 0,
    val learning: Boolean = false,
    val enabled: Boolean = true,
    val libraries: Boolean = false,
    val audd: Boolean = false,
)

/** What's on one of the person's stations, what's coming up, and what its DJ says. */
@Serializable
data class PersonalNow(
    val station: ApiTrack,
    val now: NowView? = null,
    val songKey: String? = null,
    val thumb: String? = null,
    val next: List<NowView> = emptyList(),
    val recent: List<NowView> = emptyList(),
    val dj: DjLine? = null,
    val welcome: String? = null,
    /** The server's clock, and how far behind it the station is heard. */
    val serverTime: Long = 0,
    val heardDelayMs: Long = 3_000,
    /** How far behind the station this phone's stream is (when it said where it is). */
    val behindMs: Long? = null,
    /** When this phone got it (its own clock), to work out where the song is since. */
    @kotlinx.serialization.Transient val receivedAt: Long = 0,
) {
    /** How far into the song heard now this phone is. */
    fun songPositionMs(now: Long = System.currentTimeMillis()): Long? =
        this.now?.let { song -> (serverTime + (now - receivedAt) - heardDelayMs - song.startMs).coerceAtLeast(0) }
}

@Serializable
data class SkipResult(val ok: Boolean = true, val retune: Boolean = false)

@Serializable
private data class StationThumbBody(val key: String, val thumb: String)

@Serializable
data class LyricLine(val timeMs: Long? = null, val text: String)

@Serializable
data class LyricsView(val lines: List<LyricLine> = emptyList(), val source: String = "", val synced: Boolean = false)

@Serializable
private data class ErrorBody(val error: String)

/** An error the server explained, fit to show. */
class ServerException(val code: Int, message: String) : IOException(message)

val ApiJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    coerceInputValues = true
}

/**
 * Calls to the person's server. [base] is the server's address and [token] the app's sign-in;
 * both are read at each call, so signing in or out takes effect at once.
 */
class ServerApi(
    private val http: OkHttpClient,
    private val base: () -> String,
    private val token: () -> String?,
) {
    suspend fun authConfig(server: String = base()): AuthConfig = get("$server/api/auth/config", AuthConfig.serializer(), auth = false)

    suspend fun login(server: String, username: String, password: String, deviceName: String): SignedIn =
        post("$server/api/auth/login", ApiJson.encodeToString(LoginBody.serializer(), LoginBody(username, password, true, deviceName)), SignedIn.serializer(), auth = false)

    suspend fun exchangeCode(server: String, code: String, verifier: String, deviceName: String): SignedIn =
        post("$server/api/auth/app/token", ApiJson.encodeToString(TokenBody.serializer(), TokenBody(code, verifier, deviceName)), SignedIn.serializer(), auth = false)

    /** Hands a sign-in ticket from SuperAwesomeMagicalOrchestrator to the server at [server], for the app's own token. */
    suspend fun orchestratorSignIn(server: String, ticket: String, deviceName: String): SignedIn =
        post("$server/api/auth/orchestrator", ApiJson.encodeToString(TicketBody.serializer(), TicketBody(ticket, deviceName)), SignedIn.serializer(), auth = false)

    /** Starts signing in with a code typed on another device (the server's /link page). */
    suspend fun startCodeSignIn(server: String, deviceName: String): DeviceStart =
        post("$server/api/auth/device/start", ApiJson.encodeToString(DeviceNameBody.serializer(), DeviceNameBody(deviceName)), DeviceStart.serializer(), auth = false)

    suspend fun pollCodeSignIn(server: String, deviceCode: String): DevicePoll =
        post("$server/api/auth/device/poll", ApiJson.encodeToString(DeviceCodeBody.serializer(), DeviceCodeBody(deviceCode)), DevicePoll.serializer(), auth = false)

    suspend fun logout() = runCatching { post("${base()}/api/auth/logout", "{}", Unit.serializer()) }

    suspend fun me(): Me = get("${base()}/api/me", Me.serializer())

    suspend fun search(query: String): SearchResponse =
        get("${base()}/api/search?q=${enc(query)}&limit=25", SearchResponse.serializer())

    /** An artist's page: by a search's [id], or by [name]. */
    suspend fun artist(id: String?, name: String? = null): ArtistPage =
        get("${base()}/api/artist?" + if (id != null) "id=${enc(id)}" else "name=${enc(name.orEmpty())}", ArtistPage.serializer())

    /** An album: by a search's [id], or by [title] and [artist]. */
    suspend fun album(id: String?, title: String? = null, artist: String? = null): AlbumPage =
        get("${base()}/api/album?" + if (id != null) "id=${enc(id)}" else "title=${enc(title.orEmpty())}&artist=${enc(artist.orEmpty())}", AlbumPage.serializer())

    /** Brings in a playlist from a link, or from a typed [text] list; finding every song takes a while. */
    suspend fun importPlaylist(url: String?, text: String?, name: String?): ImportResult = withContext(Dispatchers.IO) {
        val body = ApiJson.encodeToString(ImportBody.serializer(), ImportBody(url.orEmpty(), text.orEmpty(), name.orEmpty()))
        val slow = http.newBuilder().readTimeout(10, java.util.concurrent.TimeUnit.MINUTES).callTimeout(10, java.util.concurrent.TimeUnit.MINUTES).build()
        slow.newCall(request("POST", "${base()}/api/playlists/import", body, true)).execute().use { parse(it, ImportResult.serializer()) }
    }

    /** Where [track] streams from, as a player that plays [codecs] gets it (the phone plays them all). */
    suspend fun resolve(track: ApiTrack, kbps: Int, thorough: Boolean, codecs: List<String> = CODECS): ResolvedStream =
        post(
            "${base()}/api/play/resolve",
            ApiJson.encodeToString(ResolveBody.serializer(), ResolveBody(track, kbps, codecs, thorough)),
            ResolvedStream.serializer(),
        )

    suspend fun lyrics(track: ApiTrack): LyricsView =
        post("${base()}/api/lyrics", ApiJson.encodeToString(LyricsBody.serializer(), LyricsBody(track)), LyricsView.serializer())

    /** The playlists the server makes, by section. */
    suspend fun discover(): List<CuratedSection> = get("${base()}/api/discover", ListSerializer(CuratedSection.serializer()))

    suspend fun curated(id: String): CuratedPlaylist = get("${base()}/api/discover/${enc(id)}", CuratedPlaylist.serializer())

    /** The channels and stations listened to most lately. */
    suspend fun liveTop(limit: Int): List<ApiTrack> = get("${base()}/api/live/top?limit=$limit", ListSerializer(ApiTrack.serializer()))

    suspend fun playlists(): List<PlaylistSummary> = get("${base()}/api/playlists", ListSerializer(PlaylistSummary.serializer()))

    suspend fun playlist(id: String): Playlist = get("${base()}/api/playlists/${enc(id)}", Playlist.serializer())

    suspend fun createPlaylist(id: String, name: String, tracks: List<ApiTrack>): Playlist =
        post("${base()}/api/playlists", ApiJson.encodeToString(NewPlaylistBody.serializer(), NewPlaylistBody(name, tracks, id)), Playlist.serializer())

    suspend fun renamePlaylist(id: String, name: String) =
        send("PATCH", "${base()}/api/playlists/${enc(id)}", ApiJson.encodeToString(RenameBody.serializer(), RenameBody(name)), PlaylistSummary.serializer())

    suspend fun deletePlaylist(id: String) = send("DELETE", "${base()}/api/playlists/${enc(id)}", null, Unit.serializer())

    /** Everyone else on the server, to share playlists with. */
    suspend fun people(): List<PlaylistPerson> = get("${base()}/api/people", ListSerializer(PlaylistPerson.serializer()))

    /** Shares a playlist with someone (its owner only); answers with the playlist's summary. */
    suspend fun sharePlaylist(id: String, userId: String): PlaylistSummary =
        post("${base()}/api/playlists/${enc(id)}/members", ApiJson.encodeToString(ShareBody.serializer(), ShareBody(userId)), PlaylistSummary.serializer())

    /** Stops sharing a playlist with someone (its owner), or leaves it (anyone, with their own id). */
    suspend fun unsharePlaylist(id: String, userId: String) =
        send("DELETE", "${base()}/api/playlists/${enc(id)}/members/${enc(userId)}", null, Unit.serializer())

    suspend fun addToPlaylist(id: String, tracks: List<ApiTrack>): Playlist =
        post("${base()}/api/playlists/${enc(id)}/tracks", ApiJson.encodeToString(AddBody.serializer(), AddBody(tracks)), Playlist.serializer())

    suspend fun removeFromPlaylist(id: String, entryIds: List<String>): Playlist =
        post("${base()}/api/playlists/${enc(id)}/remove", ApiJson.encodeToString(RemoveBody.serializer(), RemoveBody(entryIds)), Playlist.serializer())

    suspend fun reorderPlaylist(id: String, revision: Long, entryIds: List<String>): Playlist =
        send("PUT", "${base()}/api/playlists/${enc(id)}/order", ApiJson.encodeToString(OrderBody.serializer(), OrderBody(revision, entryIds)), Playlist.serializer())

    suspend fun addListens(listens: List<Listen>) =
        post("${base()}/api/history", ApiJson.encodeToString(ListensBody.serializer(), ListensBody(listens)), Unit.serializer())

    suspend fun history(): List<Listen> = get("${base()}/api/history?limit=200", ListSerializer(Listen.serializer()))

    /** Wrapped for [year] (this year when null), in the phone's time zone. */
    suspend fun wrapped(year: Int?, timeZone: String): Wrapped =
        get("${base()}/api/wrapped?tz=${enc(timeZone)}${year?.let { "&year=$it" }.orEmpty()}", Wrapped.serializer())

    suspend fun sources(): List<SourceView> = get("${base()}/api/sources", ListSerializer(SourceView.serializer()))

    suspend fun channels(src: String): List<ChannelView> = get("${base()}/api/live/sxm/${enc(src)}/channels", ListSerializer(ChannelView.serializer()))

    suspend fun channelNow(src: String, type: String, id: String, atMs: Long): NowView? =
        getOrNull("${base()}/api/live/sxm/${enc(src)}/now?type=${enc(type)}&id=${enc(id)}&at=$atMs", NowView.serializer())

    suspend fun artists(src: String, query: String): List<ArtistView> =
        get("${base()}/api/live/sxm/${enc(src)}/artists?q=${enc(query)}", ListSerializer(ArtistView.serializer()))

    suspend fun station(src: String, artist: ArtistView?, stationId: String?, name: String?, more: Boolean): StationTracks =
        post(
            "${base()}/api/live/sxm/${enc(src)}/station",
            ApiJson.encodeToString(StationBody.serializer(), StationBody(artist, stationId, name, more)),
            StationTracks.serializer(),
        )

    suspend fun stationProgress(src: String, stationId: String, trackId: String, elapsedMs: Long, start: Boolean) = post(
        "${base()}/api/live/sxm/${enc(src)}/station-track/${enc(stationId)}/${enc(trackId)}/progress",
        ApiJson.encodeToString(ProgressBody.serializer(), ProgressBody(elapsedMs, start)),
        Unit.serializer(),
    )

    suspend fun stationThumb(src: String, stationId: String, trackId: String, thumb: String, elapsedMs: Long) = post(
        "${base()}/api/live/sxm/${enc(src)}/station-track/${enc(stationId)}/${enc(trackId)}/thumb",
        ApiJson.encodeToString(ThumbBody.serializer(), ThumbBody(thumb, elapsedMs)),
        Unit.serializer(),
    )

    suspend fun radioSearch(src: String, query: String, country: String?): List<ApiTrack> =
        get("${base()}/api/live/radio/${enc(src)}/search?q=${enc(query)}${country?.let { "&country=${enc(it)}" }.orEmpty()}", ListSerializer(ApiTrack.serializer()))

    suspend fun radioNearby(src: String, lat: Double, lon: Double): List<ApiTrack> =
        get("${base()}/api/live/radio/${enc(src)}/nearby?lat=$lat&lon=$lon", ListSerializer(ApiTrack.serializer()))

    /** Notes that a playlist started playing (the web player's sidebar lists them by it). */
    suspend fun playlistPlayed(id: String) = post("${base()}/api/playlists/${enc(id)}/played", "{}", Unit.serializer())

    /** Looks again for a playlist's songs that weren't found; those found now take their places. */
    suspend fun findMissing(id: String): FoundAgain = post("${base()}/api/playlists/${enc(id)}/find-missing", "{}", FoundAgain.serializer())

    /** Notes that a channel, station or Pandora station started playing (for "Your radio"). */
    suspend fun livePlayed(track: ApiTrack) =
        post("${base()}/api/live/played", ApiJson.encodeToString(LivePlayedBody.serializer(), LivePlayedBody(track)), Unit.serializer())

    /** The person's favourite channels and stations (shared with the web player), newest first. */
    suspend fun liveFavorites(): List<ApiTrack> = get("${base()}/api/live/favorites", ListSerializer(ApiTrack.serializer()))

    /** Adds or removes a favourite; the list as it is now. */
    suspend fun setLiveFavorite(track: ApiTrack, favorite: Boolean): List<ApiTrack> =
        send("PUT", "${base()}/api/live/favorites", ApiJson.encodeToString(FavoriteChange.serializer(), FavoriteChange(track, favorite)), ListSerializer(ApiTrack.serializer()))

    suspend fun listenStatus(): ListenStatus = get("${base()}/api/listen/status", ListenStatus.serializer())

    /** A recording ([wav], what's been heard so far) to recognise; [final] on the last try. */
    suspend fun listen(wav: ByteArray, final: Boolean, candidate: String?): ListenResult = withContext(Dispatchers.IO) {
        val url = "${base()}/api/listen?final=$final" + (candidate?.let { "&candidate=${enc(it)}" } ?: "")
        val request = Request.Builder().url(url).post(wav.toRequestBody("audio/wav".toMediaType())).apply {
            token()?.let { header("Authorization", "Bearer $it") }
        }.build()
        http.newCall(request).execute().use { parse(it, ListenResult.serializer()) }
    }

    /**
     * Fingerprints the phone worked out itself (Now Playing, listening in the background: no
     * sound leaves the phone), of [heardMs] of sound; [candidate] is the song it heard last.
     */
    suspend fun listenHashes(hashes: LongArray, heardMs: Long, candidate: String?): ListenResult = withContext(Dispatchers.IO) {
        val body = java.nio.ByteBuffer.allocate(hashes.size * 8).apply { hashes.forEach(::putLong) }.array()
        val url = "${base()}/api/listen/hashes?ms=$heardMs" + (candidate?.let { "&candidate=${enc(it)}" } ?: "")
        val request = Request.Builder().url(url).post(body.toRequestBody("application/octet-stream".toMediaType())).apply {
            token()?.let { header("Authorization", "Bearer $it") }
        }.build()
        http.newCall(request).execute().use { parse(it, ListenResult.serializer()) }
    }

    suspend fun listenHeard(): List<Heard> = get("${base()}/api/listen/heard", ListSerializer(Heard.serializer()))

    suspend fun forgetHeard(id: String) = send("DELETE", "${base()}/api/listen/heard/${enc(id)}", null, Unit.serializer())

    suspend fun personalStations(): List<PersonalStation> = get("${base()}/api/radio/personal", ListSerializer(PersonalStation.serializer()))

    /** The songs a personal station would put first, best first (for smart downloads). */
    suspend fun personalLineup(id: String, count: Int): List<ApiTrack> =
        get("${base()}/api/radio/personal/${enc(id)}/lineup?count=$count", ListSerializer(ApiTrack.serializer()))

    /** What's on, as heard by the stream tuned in as [listener] that has played [positionMs] of it. */
    suspend fun personalNow(id: String, zone: String, listener: String? = null, positionMs: Long = 0): PersonalNow =
        get(
            "${base()}/api/radio/personal/${enc(id)}/now?tz=${enc(zone)}" + (listener?.let { "&listener=${enc(it)}&pos=$positionMs" } ?: ""),
            PersonalNow.serializer(),
        ).copy(receivedAt = System.currentTimeMillis())

    /** Skips what's on ([heard]: the song this phone hears; behind the station, it's told to tune in again). */
    suspend fun personalSkip(id: String, heard: String? = null): SkipResult =
        post("${base()}/api/radio/personal/${enc(id)}/skip" + (heard?.let { "?key=${enc(it)}" } ?: ""), "{}", SkipResult.serializer())

    suspend fun personalThumb(id: String, key: String, thumb: String) = post(
        "${base()}/api/radio/personal/${enc(id)}/thumb",
        ApiJson.encodeToString(StationThumbBody.serializer(), StationThumbBody(key, thumb)),
        Unit.serializer(),
    )

    suspend fun radioNow(src: String, id: String): RadioNow = get("${base()}/api/live/radio/${enc(src)}/station/${enc(id)}/now", RadioNow.serializer())

    /** The full address of a server path (artwork and stream paths come back relative). */
    fun absolute(path: String): String = if (path.startsWith("http://") || path.startsWith("https://")) path else base() + path

    // ---- plumbing ----

    private suspend fun <T> get(url: String, serializer: KSerializer<T>, auth: Boolean = true): T = send("GET", url, null, serializer, auth)

    private suspend fun <T> getOrNull(url: String, serializer: KSerializer<T>): T? = withContext(Dispatchers.IO) {
        http.newCall(request("GET", url, null, true)).execute().use { response ->
            if (response.code == 204) return@withContext null
            parse(response, serializer)
        }
    }

    private suspend fun <T> post(url: String, body: String, serializer: KSerializer<T>, auth: Boolean = true): T = send("POST", url, body, serializer, auth)

    private suspend fun <T> send(method: String, url: String, body: String?, serializer: KSerializer<T>, auth: Boolean = true): T =
        withContext(Dispatchers.IO) {
            http.newCall(request(method, url, body, auth)).execute().use { parse(it, serializer) }
        }

    private fun request(method: String, url: String, body: String?, auth: Boolean): Request {
        val requestBody = body?.toRequestBody(JSON) ?: if (method == "GET" || method == "DELETE") null else "{}".toRequestBody(JSON)
        return Request.Builder().url(url).method(method, requestBody).apply {
            if (auth) token()?.let { header("Authorization", "Bearer $it") }
        }.build()
    }

    private fun <T> parse(response: okhttp3.Response, serializer: KSerializer<T>): T {
        val text = response.body.string()
        if (!response.isSuccessful) {
            val message = runCatching { ApiJson.decodeFromString(ErrorBody.serializer(), text).error }.getOrNull()
            throw ServerException(response.code, message ?: "The server answered HTTP ${response.code}")
        }
        @Suppress("UNCHECKED_CAST")
        if (serializer == Unit.serializer()) return Unit as T
        return ApiJson.decodeFromString(serializer, text)
    }

    private fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    @Serializable private data class LoginBody(val username: String, val password: String, val app: Boolean, val deviceName: String)
    @Serializable private data class TokenBody(val code: String, val verifier: String, val deviceName: String)
    @Serializable private data class DeviceNameBody(val deviceName: String)
    @Serializable private data class TicketBody(val ticket: String, val deviceName: String)
    @Serializable private data class DeviceCodeBody(val deviceCode: String)
    @Serializable private data class FavoriteChange(val track: ApiTrack, val favorite: Boolean)
    @Serializable private data class LivePlayedBody(val track: ApiTrack)
    @Serializable private data class ResolveBody(val track: ApiTrack, val kbps: Int, val codecs: List<String>, val thorough: Boolean)
    @Serializable private data class LyricsBody(val track: ApiTrack)
    @Serializable private data class NewPlaylistBody(val name: String, val tracks: List<ApiTrack>, val id: String)
    @Serializable private data class RenameBody(val name: String)
    @Serializable private data class ShareBody(val userId: String)
    @Serializable private data class ImportBody(val url: String, val text: String, val name: String)
    @Serializable private data class AddBody(val tracks: List<ApiTrack>)
    @Serializable private data class RemoveBody(val entryIds: List<String>)
    @Serializable private data class OrderBody(val revision: Long, val entryIds: List<String>)
    @Serializable private data class ListensBody(val listens: List<Listen>)
    @Serializable private data class StationBody(val artist: ArtistView?, val stationId: String?, val name: String?, val more: Boolean)
    @Serializable private data class ProgressBody(val elapsedMs: Long, val start: Boolean)
    @Serializable private data class ThumbBody(val thumb: String, val elapsedMs: Long)

    companion object {
        private val JSON = "application/json".toMediaType()

        /** What ExoPlayer plays, so the server only converts what's over the bitrate cap. */
        val CODECS = listOf("flac", "alac", "mp3", "aac", "opus", "vorbis", "wav")

        /** Accepts "music.example.com", "http://host:8080/" and the like. */
        fun normalize(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) trimmed else "https://$trimmed"
            return withScheme.toHttpUrlOrNull()?.let { withScheme }
        }

        /**
         * Adds the app's sign-in to requests for the server (and nothing else): the same scheme,
         * name and port, so it's never sent unencrypted to a server reached over HTTPS.
         */
        fun authInterceptor(base: () -> String, token: () -> String?) = Interceptor { chain ->
            val request = chain.request()
            val server = base().toHttpUrlOrNull()
            val sameServer = server != null && request.url.scheme == server.scheme && request.url.host.equals(server.host, ignoreCase = true) &&
                request.url.port == server.port
            val tokenValue = token()
            if (sameServer && tokenValue != null && request.header("Authorization") == null) {
                chain.proceed(request.newBuilder().header("Authorization", "Bearer $tokenValue").build())
            } else {
                chain.proceed(request)
            }
        }
    }
}

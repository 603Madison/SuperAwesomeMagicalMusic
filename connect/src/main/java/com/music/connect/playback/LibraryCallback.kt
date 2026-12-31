package com.music.connect.playback

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.music.connect.Container
import com.music.connect.net.ApiTrack
import com.music.connect.net.CuratedSummary
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What Android Auto (and other media browsers) can browse: playlists (which work offline), your
 * downloads, radio (SiriusXM channels and radio stations, online) and Discover's playlists. Choosing a song in a list
 * plays the whole list from it. Search goes to the server, or to your downloads offline.
 */
@OptIn(UnstableApi::class)
class LibraryCallback(
    private val c: Container,
    private val queueStore: QueueStore,
    private val scope: CoroutineScope,
) : MediaLibrarySession.Callback {
    private val searches = ConcurrentHashMap<String, List<ApiTrack>>()

    private val server: String get() = c.settings.value.server
    private fun art(url: String?) = MediaItems.artworkUri(server, url, 256)

    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (mayBrowse(controller)) return acceptedWithDefaults().build()
        // Any app can connect to a media service. Others get play/pause/skip, as for any media
        // app, but can't read the library, search with your account or queue things.
        return acceptedWithDefaults()
            .setAvailableSessionCommands(SessionCommands.EMPTY)
            .setAvailablePlayerCommands(
                MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
                    .build(),
            )
            .build()
    }

    /** This app, the system, and the car, Assistant and watch apps (only names Android vouches for). */
    internal fun mayBrowse(controller: MediaSession.ControllerInfo): Boolean =
        controller.isTrusted || (controller.isPackageNameVerified && controller.packageName in MEDIA_CLIENTS)

    // Android Auto's older connection waits for this on the main thread: answer at once.
    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
        Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "SuperAwesomeMagicalMusic"), params))

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> =
        scope.future {
            val track = MediaItems.track(mediaId)
            if (track != null) LibraryResult.ofItem(MediaItems.playable(track, server, ::art), null)
            else LibraryResult.ofItem(folder(mediaId, mediaId), null)
        }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future(Dispatchers.IO) {
        val items: List<MediaItem> = when {
            parentId == ROOT -> listOf(
                folder(PLAYLISTS, "Playlists"),
                folder(DOWNLOADS, "Downloads"),
                folder(RADIO, "Radio"),
                folder(DISCOVER, "Discover"),
            )
            // Made for the person first; the decades and years in folders of their own.
            parentId == DISCOVER -> online {
                c.api.discover().flatMap { section ->
                    if (section.playlists.any { it.kind == "personal" }) section.playlists.map(::curatedFolder) else listOf(folder("$SECTION${section.title}", section.title))
                }
            }
            parentId.startsWith(SECTION) -> online {
                c.api.discover().firstOrNull { it.title == parentId.removePrefix(SECTION) }?.playlists.orEmpty().map(::curatedFolder)
            }
            parentId.startsWith(CURATED) -> online {
                val id = parentId.removePrefix(CURATED)
                c.api.curated(id).tracks.mapIndexed { i, t -> browseItem("$IN_CURATED$id:$i", t) }
            }
            parentId == PLAYLISTS -> c.library.all.first().map { folder("$PLAYLIST${it.id}", it.name, "${it.count} songs") }
            parentId.startsWith(PLAYLIST) -> {
                val id = parentId.removePrefix(PLAYLIST)
                // Songs that weren't found aren't offered (they can't play).
                c.library.entriesNow(id).withIndex().filter { !it.value.track.isMissing }.map { (i, e) -> browseItem("$IN_PLAYLIST$id:$i", e.track) }
            }
            parentId == DOWNLOADS -> c.downloads.all.first().filter { it.done }.mapIndexed { i, d -> browseItem("$IN_DOWNLOADS$i", d.track) }
            parentId == RADIO -> radioFolders()
            parentId == FAVORITES -> online {
                c.refreshFavorites()
                c.favorites.value.map { browseItem(MediaItems.id(it), it) }
            }
            parentId.startsWith(SXM) -> online { c.api.channels(parentId.removePrefix(SXM)).filter { !it.locked }.map { browseItem(MediaItems.id(it.track), it.track) } }
            parentId.startsWith(LOCAL_RADIO) -> online {
                val country = java.util.Locale.getDefault().country.ifBlank { null }
                c.api.radioSearch(parentId.removePrefix(LOCAL_RADIO), "", country).map { browseItem(MediaItems.id(it), it) }
            }
            else -> emptyList()
        }
        val from = (page * pageSize).coerceAtMost(items.size)
        LibraryResult.ofItemList(ImmutableList.copyOf(items.subList(from, (from + pageSize).coerceAtMost(items.size))), params)
    }

    private suspend fun radioFolders(): List<MediaItem> = online {
        c.refreshFavorites()
        val favorites = if (c.favorites.value.isNotEmpty()) listOf(folder(FAVORITES, "Favourites", "Your channels and stations")) else emptyList()
        // The person's own stations first: one tap to tune in.
        val mine = runCatching { c.api.personalStations().filter { it.ready }.map { browseItem(MediaItems.id(it.track), it.track) } }.getOrDefault(emptyList())
        mine + favorites + c.api.sources().filter { it.enabled && !it.hidden }.mapNotNull { source ->
            when (source.kind) {
                "SIRIUSXM" -> folder("$SXM${source.id}", source.name, "Channels")
                "RADIO" -> folder("$LOCAL_RADIO${source.id}", "Popular radio", "Stations near you")
                else -> null
            }
        }
    }

    /** Asks the server when there's a connection, else shows nothing (rather than waiting). */
    private suspend fun online(block: suspend () -> List<MediaItem>): List<MediaItem> =
        if (!c.network.state.value.isOnline) emptyList() else withTimeoutOrNull(20_000) { runCatching { block() }.getOrNull() } ?: emptyList()

    override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> =
        scope.future(Dispatchers.IO) {
            val results = search(query)
            searches[query] = results
            session.notifySearchResultChanged(browser, query, results.size, params)
            LibraryResult.ofVoid()
        }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: MediaSession.ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future(Dispatchers.IO) {
        val results = searches[query] ?: search(query)
        val items = results.map { browseItem(MediaItems.id(it), it) }
        val from = (page * pageSize).coerceAtMost(items.size)
        LibraryResult.ofItemList(ImmutableList.copyOf(items.subList(from, (from + pageSize).coerceAtMost(items.size))), params)
    }

    /** The server's search when online (library first), else the downloads that match. */
    private suspend fun search(query: String): List<ApiTrack> {
        if (c.network.state.value.isOnline) {
            val found = runCatching { c.api.search(query) }.getOrNull()
            if (found != null) return found.allSongs.take(50)
        }
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        return c.downloads.all.first().filter { it.done }.map { it.track }
            .filter { t -> words.all { w -> "${t.title} ${t.artist} ${t.album.orEmpty()}".lowercase().contains(w) } }
    }

    /** A playlist, a year's top hits, or an artist's best-known songs or an album, when the search's top result is one. */
    private suspend fun spoken(query: String): List<ApiTrack>? {
        if (!c.network.state.value.isOnline) return null
        return runCatching {
            val found = c.api.search(query)
            // One of their playlists by its name, or a year's or decade's top hits.
            found.playlists.firstOrNull { it.name.equals(query.trim(), ignoreCase = true) }?.let { p ->
                c.library.played(p.id)
                return@runCatching c.library.entriesNow(p.id).map { it.track }.filter { !it.isMissing }
            }
            found.curated.firstOrNull { it.kind != "personal" || it.name.equals(query.trim(), ignoreCase = true) }?.let { return@runCatching c.api.curated(it.id).tracks }
            val top = found.top ?: return null
            when {
                top.artist != null -> c.api.artist(top.artist.id).topSongs
                top.album != null -> c.api.album(top.album.id).tracks
                else -> null
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
        scope.future(Dispatchers.IO) { mediaItems.flatMap { expand(it).first }.toMutableList() }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future(Dispatchers.IO) {
        // A song chosen in a list plays the whole list from there.
        if (mediaItems.size == 1) {
            val (items, start) = expand(mediaItems[0])
            return@future MediaSession.MediaItemsWithStartPosition(items, start, startPositionMs)
        }
        MediaSession.MediaItemsWithStartPosition(mediaItems.flatMap { expand(it).first }, startIndex, startPositionMs)
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: MediaSession.ControllerInfo,
        isForPlayback: Boolean,
    ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        scope.future(Dispatchers.IO) {
            val saved = queueStore.load() ?: return@future MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0)
            val items = saved.ids.mapNotNull { MediaItems.track(it) }.map { MediaItems.playable(it, server, ::art) }
            MediaSession.MediaItemsWithStartPosition(items, saved.index.coerceIn(0, (items.size - 1).coerceAtLeast(0)), saved.positionMs)
        }

    /** The playable items an item stands for (a voice search, a song in a list…), and which to start with. */
    private suspend fun expand(item: MediaItem): Pair<List<MediaItem>, Int> {
        val query = item.requestMetadata.searchQuery
        if (item.mediaId.isEmpty() && query != null) {
            // "Play … on SuperAwesomeMagicalMusic": an artist's songs or an album when that's what was
            // asked for, else the best matching songs (or the downloads, for "play music").
            val found = when {
                query.isBlank() -> c.downloads.all.first().filter { it.done }.map { it.track }.shuffled()
                else -> spoken(query) ?: search(query)
            }
            return found.map { MediaItems.playable(it, server, ::art) } to 0
        }
        return expand(item.mediaId)
    }

    private suspend fun expand(mediaId: String): Pair<List<MediaItem>, Int> {
        MediaItems.track(mediaId)?.let { track ->
            // A favourite Pandora station: started, rather than tuned in like a channel.
            if (track.isPandoraStation) return c.tracksOf(track).map { MediaItems.playable(it, server, ::art) } to 0
            return listOf(MediaItems.playable(track, server, ::art)) to 0
        }
        if (mediaId.startsWith(IN_PLAYLIST)) {
            val (id, index) = mediaId.removePrefix(IN_PLAYLIST).let { it.substringBeforeLast(':') to (it.substringAfterLast(':').toIntOrNull() ?: 0) }
            val entries = c.library.entriesNow(id)
            val start = entries.getOrNull(index)?.track
            val playable = entries.map { it.track }.filter { !it.isMissing }
            c.scope.launch { c.library.played(id) }
            return playable.map { MediaItems.playable(it, server, ::art) } to playable.indexOf(start).coerceAtLeast(0)
        }
        if (mediaId.startsWith(IN_CURATED)) {
            val (id, index) = mediaId.removePrefix(IN_CURATED).let { it.substringBeforeLast(':') to (it.substringAfterLast(':').toIntOrNull() ?: 0) }
            return c.api.curated(id).tracks.map { MediaItems.playable(it, server, ::art) } to index
        }
        if (mediaId.startsWith(IN_DOWNLOADS)) {
            val index = mediaId.removePrefix(IN_DOWNLOADS).toIntOrNull() ?: 0
            return c.downloads.all.first().filter { it.done }.map { MediaItems.playable(it.track, server, ::art) } to index
        }
        return emptyList<MediaItem>() to 0
    }

    private fun browseItem(id: String, track: ApiTrack): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaItems.metadata(track, ::art)).build()

    private fun curatedFolder(p: CuratedSummary) = folder("$CURATED${p.id}", p.name, p.count?.let { "$it songs" })

    private fun folder(id: String, title: String, subtitle: String? = null): MediaItem = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setSubtitle(subtitle)
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .setExtras(Bundle())
                .build(),
        )
        .build()

    companion object {
        /** Android Auto, Android Automotive's media app, the Assistant and Wear OS. */
        val MEDIA_CLIENTS = setOf(
            "com.google.android.projection.gearhead",
            "com.android.car.media",
            "com.google.android.carassistant",
            "com.google.android.googlequicksearchbox",
            "com.google.android.wearable.app",
        )

        const val ROOT = "root"
        const val PLAYLISTS = "playlists"
        const val PLAYLIST = "playlist:"
        const val IN_PLAYLIST = "inpl:"
        const val DOWNLOADS = "downloads"
        const val IN_DOWNLOADS = "indl:"
        const val RADIO = "radio"
        const val FAVORITES = "favorites"
        const val DISCOVER = "discover"
        const val CURATED = "curated:"
        const val IN_CURATED = "incur:"
        private const val SECTION = "discover-section:"
        private const val SXM = "sxm:"
        private const val LOCAL_RADIO = "localradio:"
    }
}

/**
 * What Media3's old one-argument AcceptedResultBuilder started with: a library session's own
 * commands and every player command. The two-argument one gives less to controllers Android
 * doesn't count as trusted, which Android Auto isn't on every phone, so it's set out here.
 */
@OptIn(UnstableApi::class)
private fun acceptedWithDefaults() = MediaSession.ConnectionResult.AcceptedResultBuilder()
    .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS)
    .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)

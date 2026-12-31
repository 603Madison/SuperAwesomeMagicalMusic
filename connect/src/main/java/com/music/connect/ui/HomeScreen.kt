package com.music.connect.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.music.connect.data.PlaylistInfo
import com.music.connect.net.ApiTrack
import kotlinx.coroutines.launch
import java.time.LocalTime

private const val PLAYLISTS_SHOWN = 6
private const val SONGS_SHOWN = 5

/**
 * The first screen: the playlists used last, the radio listened to, and the last few songs.
 * Playlists are on the phone, so they're there offline too.
 */
@Composable
fun HomeScreen(onOpenPlaylist: (String) -> Unit, onTab: (String) -> Unit, onSettings: () -> Unit) {
    val c = appContainer()
    val player = LocalPlayer.current
    val browse = LocalBrowse.current
    val online by c.online.collectAsState()
    val name = c.settings.collectAsState().value.user?.displayName?.substringBefore(' ').orEmpty()
    val playlists by c.library.all.collectAsState(initial = null)
    val favorites by c.favorites.collectAsState()
    val downloaded by c.downloads.doneKeys.collectAsState(initial = emptySet())
    val playing by player.state.collectAsState()
    // Kept while the app runs, so coming back here doesn't blink.
    val top by c.homeStations.collectAsState()
    val recent by c.homeRecent.collectAsState()
    LaunchedEffect(online) { if (online) c.refreshHome() }
    val stations = (top + favorites).distinctBy { it.key }.take(12)

    LazyColumn(Modifier.fillMaxSize().testTag("home")) {
        item(key = "title") {
            ScreenTitle(greeting() + if (name.isBlank()) "" else ", $name") {
                if (online) IconButton(onClick = { browse?.listen() }) { Icon(Icons.Rounded.GraphicEq, "Listen: what's playing around you?") }
                IconButton(onClick = onSettings) { Icon(Icons.Rounded.Settings, "Settings") }
            }
        }
        val mine = playlists.orEmpty()
        if (mine.isNotEmpty()) item(key = "playlists") {
            HomeSection("Your playlists") { onTab("playlists") }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                mine.take(PLAYLISTS_SHOWN).chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { p -> PlaylistTile(p, Modifier.weight(1f)) { onOpenPlaylist(p.id) } }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        if (online && stations.isNotEmpty()) item(key = "radio") {
            HomeSection("Your radio") { onTab("radio") }
            StationRow(stations)
        }
        val songs = recent
        if (online && songs.isNotEmpty()) {
            item(key = "recent") { SectionTitle("Recently played") }
            itemsIndexed(songs.take(SONGS_SHOWN), key = { i, t -> "r-$i-${t.key}" }) { i, track ->
                CardItem(i, minOf(songs.size, SONGS_SHOWN)) {
                    TrackRow(track, onClick = { player.play(songs, i) }, current = playing.track?.key == track.key, downloaded = track.key in downloaded)
                }
            }
        }
        if (playlists != null && mine.isEmpty() && stations.isEmpty() && songs.isEmpty()) item(key = "empty") {
            Empty("Nothing here yet", "Your playlists, radio stations and last songs show here once you've listened to something.", Icons.AutoMirrored.Rounded.QueueMusic) {
                Button(onClick = { onTab("search") }) { Text("Find something to play") }
            }
        }
        item(key = "end") { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun HomeSection(title: String, onMore: () -> Unit) {
    SectionTitle(title) { TextButton(onClick = onMore, modifier = Modifier.height(36.dp)) { Text("See all") } }
}

@Composable
private fun PlaylistTile(playlist: PlaylistInfo, modifier: Modifier, onOpen: () -> Unit) {
    Surface(onClick = onOpen, shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = modifier.height(60.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Artwork(playlist.artwork.firstOrNull(), 60.dp, corner = 0.dp)
            Text(
                playlist.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            )
        }
    }
}

/** Channels and stations in a row: one tap to play. */
@Composable
private fun StationRow(stations: List<ApiTrack>) {
    val c = appContainer()
    val player = LocalPlayer.current
    val scope = rememberCoroutineScope()
    val playing by player.state.collectAsState()
    val current = c.favoriteOf(playing.track)?.key ?: playing.track?.key
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(stations, key = { it.key }) { track ->
            Column(
                Modifier.width(104.dp).clickable(onClickLabel = "Play") {
                    scope.launch {
                        runCatching { c.tracksOf(track) }
                            .onSuccess { if (it.isNotEmpty()) player.play(it) else c.tell("SiriusXM sent nothing for this station") }
                            .onFailure { c.tell(it.message ?: "Couldn't start ${track.title}") }
                    }
                },
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Artwork(track.artworkUrl, 104.dp, corner = 18.dp)
                Text(
                    track.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (current == track.key) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private fun greeting(): String = when (LocalTime.now().hour) {
    in 0..4 -> "Good night"
    in 5..11 -> "Good morning"
    in 12..17 -> "Good afternoon"
    else -> "Good evening"
}

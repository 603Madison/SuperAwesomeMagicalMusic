package com.music.connect.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.music.connect.net.CuratedSection
import com.music.connect.net.CuratedSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Playlists the server makes: for this person, and every decade's and year's top hits. */
@Composable
fun DiscoverScreen() {
    val c = appContainer()
    val online by c.online.collectAsState()
    var sections by remember { mutableStateOf<List<CuratedSection>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(online) {
        if (!online) return@LaunchedEffect
        // Lists being picked fill in by themselves: looked at again a few times.
        repeat(8) {
            runCatching { c.api.discover() }.onSuccess { sections = it; error = null }.onFailure { error = it.message ?: "Try again in a moment" }
            if (sections.orEmpty().none { s -> s.playlists.any { it.count == null } }) return@LaunchedEffect
            delay(4_000)
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { ScreenTitle("Discover", "Made from what you love, and the biggest songs of every year") }
        val shown = sections
        when {
            shown == null && !online -> item { Empty("Discover needs a connection", "Your playlists and downloads still play.", Icons.Rounded.CloudOff) }
            shown == null && error != null -> item { Empty("Couldn't open Discover", error) }
            shown == null -> item { Row(Modifier.fillMaxWidth().padding(32.dp), horizontalArrangement = Arrangement.Center) { CircularProgressIndicator() } }
            else -> {
                if (shown.none { s -> s.playlists.any { it.kind == "personal" } }) item {
                    Empty("Yours are on the way", "Listen to some music, and playlists made for you show up here.", Icons.Rounded.Explore)
                }
                items(shown, key = { it.title }) { section ->
                    SectionTitle(section.title)
                    LazyRow(contentPadding = PaddingValues(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(section.playlists, key = { it.id }) { CuratedTile(it) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
internal fun CuratedTile(playlist: CuratedSummary, size: Dp = 136.dp) {
    val browse = LocalBrowse.current
    Column(Modifier.width(size + 16.dp).clickable { browse?.curated(playlist.id) }.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CuratedCover(playlist, size, 16.dp)
        Text(playlist.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(
            if (playlist.kind == "personal") "Made for you" else "${playlist.count ?: 0} songs",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
        )
    }
}

/** Its songs' covers, or for a year or a decade, that large on its colours. */
@Composable
internal fun CuratedCover(playlist: CuratedSummary, size: Dp, corner: Dp) {
    val badge = playlist.badge
    if (badge == null && playlist.artwork.isNotEmpty()) {
        val covers = playlist.artwork
        if (covers.size < 4) return Artwork(covers.first(), size, corner = corner)
        Column(Modifier.size(size).clip(RoundedCornerShape(corner))) {
            covers.take(4).chunked(2).forEach { row -> Row { row.forEach { Artwork(it, size / 2, corner = 0.dp) } } }
        }
        return
    }
    val colors = playlist.colors.mapNotNull { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
        .let { if (it.size >= 2) it else listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary) }
    Box(Modifier.size(size).clip(RoundedCornerShape(corner)).background(Brush.linearGradient(colors)), contentAlignment = Alignment.Center) {
        if (badge == null) Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(size * 0.32f), tint = Color.White)
        else Text(
            badge,
            color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1,
            // As big as the cover allows, whatever the phone's text size.
            fontSize = with(LocalDensity.current) { (size * if (badge.length > 4) 0.27f else 0.32f).toSp() },
        )
    }
}

@Composable
fun CuratedScreen(id: String) {
    val c = appContainer()
    val player = LocalPlayer.current
    val scope = rememberCoroutineScope()
    val downloaded by c.downloads.doneKeys.collectAsState(initial = emptySet())
    val playing by player.state.collectAsState()
    val (page, error) = rememberPage(id) { c.api.curated(id) }
    var saved by remember { mutableStateOf(false) }
    if (page == null) {
        Loading(error, "Couldn't open this playlist")
        return
    }
    val list = page.summary
    val tracks = page.tracks
    LazyColumn(Modifier.fillMaxSize()) {
        item { BackBar(LocalBack.current) }
        item {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CuratedCover(list, 180.dp, 24.dp)
                Spacer(Modifier.height(4.dp))
                Text(list.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                Text(list.description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                PlayRow(tracks)
                OutlinedButton(
                    enabled = tracks.isNotEmpty() && !saved,
                    onClick = {
                        saved = true
                        scope.launch { c.library.create(list.name, tracks); c.tell("Saved “${list.name}” to your playlists") }
                    },
                ) {
                    Icon(Icons.AutoMirrored.Rounded.PlaylistAdd, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (saved) "Saved" else "Save to my playlists")
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
        if (tracks.isEmpty()) item { Empty("Nothing to put here yet", "It fills up as you listen to more music.") }
        itemsIndexed(tracks, key = { i, t -> "c-$i-${t.key}" }) { i, track ->
            CardItem(i, tracks.size) {
                TrackRow(track, onClick = { player.play(tracks, i) }, current = playing.track?.key == track.key, downloaded = track.key in downloaded)
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

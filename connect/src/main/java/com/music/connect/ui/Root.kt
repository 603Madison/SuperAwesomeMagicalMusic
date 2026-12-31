package com.music.connect.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Explore
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radio
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("home", "Home", Icons.Rounded.Home),
    Tab("search", "Search", Icons.Rounded.Search),
    Tab("radio", "Radio", Icons.Rounded.Radio),
    Tab("playlists", "Library", Icons.AutoMirrored.Rounded.QueueMusic),
    Tab("discover", "Discover", Icons.Rounded.Explore),
)

/** Which tab [route] is part of; null when it's opened from anywhere (an artist, an album). */
private fun tabOf(route: String?): String? = when (route?.substringBefore('/')?.substringBefore('?')) {
    "home", "settings" -> "home"
    "search" -> "search"
    "radio" -> "radio"
    "playlists", "playlist", "downloads", "wrapped" -> "playlists"
    "discover" -> "discover"
    else -> null
}

/** Goes to a tab, as it was left; the tab one's already on goes back to its start. */
private fun NavHostController.toTab(tab: String) {
    if (tabOf(currentDestination?.route) == tab) {
        if (popBackStack(tab, inclusive = false)) return
    }
    navigate(tab) {
        popUpTo("home") { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}

@Composable
fun MainScaffold() {
    val c = appContainer()
    val nav = rememberNavController()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { c.messages.collect { snackbar.showSnackbar(it) } }
    // A notification asked for a screen (Now Playing's, say).
    val open by c.openRoute.collectAsState()
    LaunchedEffect(open) {
        open?.let {
            nav.navigate(it) { launchSingleTop = true }
            c.openRoute.value = null
        }
    }
    // Whether songs' menus can offer a station (it takes a SiriusXM account).
    val online by c.online.collectAsState()
    val token = c.settings.collectAsState().value.token
    LaunchedEffect(online, token) { if (online) c.findStationSource() }
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val browse = remember(nav) { Browse(nav) }
    val back = remember(nav) { { nav.popBackStack(); Unit } }
    CompositionLocalProvider(LocalBrowse provides browse, LocalBack provides back) { Shell(nav, route, snackbar) }
}

@Composable
private fun Shell(nav: NavHostController, route: String?, snackbar: SnackbarHostState) {
    // The backdrop's gradient behind every screen; bars and cards sit on it, as in the other apps.
    Backdrop {
    Scaffold(
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (route != "player") {
                Column {
                    MiniPlayer { nav.navigate("player") }
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.97f),
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        tabs.forEach { tab ->
                            NavigationBarItem(
                                selected = tabOf(route) == tab.route,
                                onClick = { nav.toTab(tab.route) },
                                icon = { Icon(tab.icon, null) },
                                label = { Text(tab.label) },
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            NetworkBanner()
            Box(Modifier.weight(1f)) { Routes(nav) }
        }
    }
    }
}

@Composable
private fun Routes(nav: NavHostController) {
    NavHost(nav, startDestination = "home") {
        composable("home") { HomeScreen(onOpenPlaylist = { nav.navigate("playlist/$it") }, onTab = { nav.toTab(it) }, onSettings = { nav.navigate("settings") }) }
        composable("discover") { DiscoverScreen() }
        composable("discover/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { back -> CuratedScreen(back.arguments?.getString("id").orEmpty()) }
        composable("search") { SearchScreen() }
        composable("radio") { RadioScreen() }
        composable("playlists") { PlaylistsScreen(onOpen = { nav.navigate("playlist/$it") }) }
        composable("playlist/{id}", arguments = listOf(navArgument("id") { type = NavType.StringType })) { back ->
            PlaylistScreen(back.arguments?.getString("id").orEmpty(), onGone = { nav.popBackStack() })
        }
        composable(
            "artist?id={id}&name={name}",
            arguments = listOf(optional("id"), optional("name")),
        ) { back -> ArtistScreen(back.arguments?.getString("id"), back.arguments?.getString("name")) }
        composable(
            "album?id={id}&title={title}&artist={artist}",
            arguments = listOf(optional("id"), optional("title"), optional("artist")),
        ) { back -> AlbumScreen(back.arguments?.getString("id"), back.arguments?.getString("title"), back.arguments?.getString("artist")) }
        composable("downloads") { DownloadsScreen() }
        composable("wrapped") { WrappedScreen() }
        composable("listen?start={start}", arguments = listOf(optional("start"))) { back ->
            ListenScreen(onBack = { nav.popBackStack() }, startNow = back.arguments?.getString("start") == "1")
        }
        composable("settings") { SettingsScreen() }
        composable("player") { PlayerScreen(onClose = { nav.popBackStack() }) }
    }
}

private fun optional(name: String) = navArgument(name) {
    type = NavType.StringType
    nullable = true
    defaultValue = null
}

@Composable
private fun MiniPlayer(onOpen: () -> Unit) {
    val player = LocalPlayer.current
    val state by player.state.collectAsState()
    val c = appContainer()
    val live by c.liveNow.collectAsState()
    val devices by c.devices.devices.collectAsState()
    // Another device playing (or the last to play) while this phone isn't: the bar controls that one.
    c.devices.remote(devices)?.takeIf { !state.playing }?.let { remote ->
        RemoteMiniPlayer(remote)
        return
    }
    val track = state.track ?: return
    val title = if (state.live && live != null) live!!.title else track.title
    val subtitle = if (state.live && live != null) "${live!!.artist} · ${track.title}" else track.artist
    // A floating card above the tabs, as the web player's bar sits under its pages.
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(CARD_CORNER),
        shadowElevation = 6.dp,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        Column {
            Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(if (state.live) live?.artworkUrl ?: track.artworkUrl else track.artworkUrl, 44.dp, corner = 12.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                    Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                DevicesButton()
                IconButton(onClick = { player.toggle() }) { Icon(if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (state.playing) "Pause" else "Play") }
                if (!state.live) IconButton(onClick = { player.next() }) { Icon(Icons.Rounded.SkipNext, "Next") }
            }
            if (!state.live && state.durationMs > 0) {
                LinearProgressIndicator(
                    progress = { (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f) },
                    drawStopIndicator = {},
                    gapSize = 0.dp,
                    trackColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 6.dp).height(3.dp).clip(RoundedCornerShape(50)),
                )
            }
        }
    }
}

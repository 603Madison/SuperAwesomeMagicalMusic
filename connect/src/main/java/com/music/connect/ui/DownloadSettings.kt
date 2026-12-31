package com.music.connect.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.music.connect.data.DownloadStorage
import com.music.connect.data.Settings
import com.music.connect.data.StorageVolume
import kotlinx.coroutines.launch

/** "1.4 GB", "230 MB". */
internal fun sizeLabel(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "%.1f GB".format(bytes / 1_000_000_000.0) else "${bytes / 1_000_000} MB"

/**
 * Where downloads are kept: the phone, or an SD card that's in. Changing it offers to move what's
 * already downloaded; songs left behind still play.
 */
@Composable
internal fun DownloadStorageSettings(settings: Settings) {
    val c = appContainer()
    val scope = rememberCoroutineScope()
    val changes by c.downloads.storageChanges.collectAsState()
    val volumes = remember(changes) { c.storage.volumes() }
    val downloads by c.downloads.all.collectAsState(initial = emptyList())
    val moving by c.downloads.moving.collectAsState()
    var offerMove by remember { mutableStateOf<StorageVolume?>(null) }
    val chosen = settings.downloadStorage
    val chosenIsIn = volumes.any { it.id == chosen }

    fun choose(volume: StorageVolume) {
        if (volume.id == chosen) return
        scope.launch {
            c.prefs.update { it.copy(downloadStorage = volume.id) }
            // Songs waiting for the card go on.
            c.downloads.storageChanged()
        }
        if (downloads.any { it.done && it.file?.parentFile != volume.folder }) offerMove = volume
    }

    Text("Keep downloads on", style = MaterialTheme.typography.bodyLarge)
    Column(Modifier.selectableGroup()) {
        volumes.forEach { volume ->
            val here = downloads.filter { it.done && it.file?.parentFile == volume.folder }
            val detail = buildString {
                append("${sizeLabel(volume.freeBytes)} free of ${sizeLabel(volume.totalBytes)}")
                if (here.isNotEmpty()) append(" · ${here.size} songs, ${sizeLabel(here.sumOf { it.bytes })}")
            }
            StorageRow(chosen == volume.id, volume.label, detail, if (volume.removable) "storage-card" else "storage-phone") { choose(volume) }
        }
        // The card the person chose is out: what's kept on it waits, and so do new downloads.
        if (!chosenIsIn) StorageRow(true, "SD card (not in)", "Put it back in: downloads wait for it, and songs on it can't play until then.", "storage-out") {}
    }
    if (volumes.size == 1 && chosenIsIn) {
        Text(
            "Put an SD card in the phone to keep downloads on it instead of the phone's own storage.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    moving?.let { progress ->
        Text("Moving song ${(progress.done + 1).coerceAtMost(progress.total)} of ${progress.total}…", style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(progress = { progress.done / progress.total.coerceAtLeast(1).toFloat() }, modifier = Modifier.fillMaxWidth())
    }
    Text(
        "Downloads on an SD card play from it like any other, but go if the app is uninstalled, and can't be played while the card is out.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    offerMove?.let { target ->
        val elsewhere = downloads.filter { it.done && it.file?.parentFile != target.folder }
        AlertDialog(
            onDismissRequest = { offerMove = null },
            title = { Text("Move your downloads to ${target.label}?") },
            text = {
                Text(
                    "${elsewhere.size} songs (${sizeLabel(elsewhere.sumOf { it.bytes })}) are kept somewhere else. Move them now, or leave them: " +
                        "they still play, and new downloads go to ${target.label}.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    offerMove = null
                    // The app's own scope: it carries on if the screen is left.
                    c.scope.launch {
                        runCatching { c.downloads.move(target) }
                            .onSuccess { c.tell("Moved $it songs to ${target.label}") }
                            .onFailure { c.tell(it.message ?: "Couldn't move the downloads") }
                    }
                }) { Text("Move them") }
            },
            dismissButton = { TextButton(onClick = { offerMove = null }) { Text("Leave them") } },
        )
    }
}

@Composable
private fun StorageRow(selected: Boolean, title: String, detail: String, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).selectable(selected, onClick = onClick, role = Role.RadioButton).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val SONG_STEPS = listOf(10, 25, 50, 100)
private val LIMIT_STEPS = listOf(1024, 2048, 5120, 10240, 0)

private fun limitLabel(mb: Int) = if (mb <= 0) "No limit" else "${mb / 1024} GB"

/**
 * Smart downloads: the phone keeps the top songs of the person's own stations, so they play with
 * no connection, and swaps them as the stations change. Songs the person downloaded are left alone.
 */
@Composable
internal fun SmartDownloadSettings(settings: Settings) {
    val c = appContainer()
    val scope = rememberCoroutineScope()
    val downloads by c.downloads.all.collectAsState(initial = emptyList())
    var names by remember { mutableStateOf(mapOf("mine" to "Your station", "rewind" to "Rewind: loved, not played lately", "discovery" to "New songs by artists you love")) }
    var confirmOff by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val mine = downloads.filter { it.smart }

    androidx.compose.runtime.LaunchedEffect(settings.smartDownloads, settings.server) {
        if (!settings.smartDownloads) return@LaunchedEffect
        runCatching { c.api.personalStations() }.getOrNull()?.let { stations ->
            names = names + stations.associate { it.kind to it.name }
        }
    }

    fun refresh() {
        // The app's own scope: it carries on if the screen is left.
        working = true
        c.scope.launch {
            val result = runCatching { c.refreshSmartDownloads(force = true) }
            working = false
            status = result.fold(
                onSuccess = {
                    when {
                        it.skipped -> null
                        it.wanted == 0 -> "There are no songs to keep yet: they come from what you listen to."
                        else -> buildString {
                            append("${it.queued} new")
                            if (it.letGo > 0) append(", ${it.letGo} let go")
                            if (it.noRoom > 0) append(", ${it.noRoom} without room")
                        }
                    }
                },
                onFailure = { "Couldn't reach the server: ${it.message ?: "try again"}" },
            )
        }
    }

    ToggleRow(
        "Smart downloads",
        "Keeps the songs picked for you on the phone to play with no connection, and swaps them as your listening changes.",
        settings.smartDownloads,
    ) { on ->
        if (on) {
            scope.launch {
                c.prefs.update { it.copy(smartDownloads = true) }
                refresh()
            }
        } else if (mine.isNotEmpty()) {
            confirmOff = true
        } else {
            scope.launch { c.prefs.update { it.copy(smartDownloads = false) } }
        }
    }

    if (settings.smartDownloads) {
        Text("Songs from", style = MaterialTheme.typography.bodyLarge)
        com.music.connect.data.SmartDownloads.STATIONS.forEach { id ->
            val on = id in settings.smartStations
            ToggleRow(names[id] ?: id, "${mine.count { it.origin == Downloads_SMART + id }} songs kept", on) { v ->
                scope.launch {
                    c.prefs.update { it.copy(smartStations = if (v) it.smartStations + id else it.smartStations - id) }
                    refresh()
                }
            }
        }
        ChoiceRow("Songs from each", "${settings.smartSongsPerStation}", SONG_STEPS.map { it to "$it" }) { v ->
            scope.launch { c.prefs.update { it.copy(smartSongsPerStation = v) }; refresh() }
        }
        ChoiceRow("Room to use", limitLabel(settings.smartLimitMb), LIMIT_STEPS.map { it to limitLabel(it) }) { v ->
            scope.launch { c.prefs.update { it.copy(smartLimitMb = v) }; refresh() }
        }
        val done = mine.filter { it.done }
        Text(
            "Kept now: ${done.size} songs, ${sizeLabel(done.sumOf { it.bytes })}" + (mine.size - done.size).let { if (it > 0) " · $it on the way" else "" },
            style = MaterialTheme.typography.bodyMedium,
        )
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        androidx.compose.material3.FilledTonalButton(onClick = { refresh() }, enabled = !working) {
            Text(if (working) "Looking…" else "Update now")
        }
        Text(
            "Uses the download quality and Wi-Fi setting above, and the storage you chose. It looks again every few hours, and a song that's no longer picked stays a few days first. Songs you download yourself, or take off, are never swapped.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (confirmOff) {
        AlertDialog(
            onDismissRequest = { confirmOff = false },
            title = { Text("Turn off smart downloads?") },
            text = { Text("${mine.size} songs picked for you are on the phone. Keep them as your own downloads, or remove them?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmOff = false
                    scope.launch { c.prefs.update { it.copy(smartDownloads = false) }; c.downloads.endSmart(keep = true) }
                }) { Text("Keep them") }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirmOff = false
                    scope.launch { c.prefs.update { it.copy(smartDownloads = false) }; c.downloads.endSmart(keep = false) }
                }) { Text("Remove them") }
            },
        )
    }
}

private const val Downloads_SMART = com.music.connect.data.Downloads.SMART

@Composable
private fun ChoiceRow(label: String, current: String, steps: List<Pair<Int, String>>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        androidx.compose.foundation.layout.Box {
            androidx.compose.material3.FilledTonalButton(onClick = { open = true }) { Text(current) }
            androidx.compose.material3.DropdownMenu(open, onDismissRequest = { open = false }) {
                steps.forEach { (value, text) ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text(text) }, onClick = { open = false; onPick(value) })
                }
            }
        }
    }
}

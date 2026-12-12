package com.music.player.ui.settings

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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.music.player.data.DownloadStatus
import com.music.player.downloads.StorageVolume
import com.music.player.settings.AppSettings

/** "1.4 GB", "230 MB". */
internal fun sizeLabel(bytes: Long): String =
    if (bytes >= 1_000_000_000L) "%.1f GB".format(bytes / 1_000_000_000.0) else "${bytes / 1_000_000} MB"

/**
 * Where downloads are kept: the phone, or an SD card that's in. Changing it offers to move what's
 * already downloaded; songs left behind still play.
 */
@Composable
internal fun DownloadStorageSettings(settings: AppSettings, viewModel: SettingsViewModel) {
    val changes by viewModel.storageChanges.collectAsState()
    val volumes = remember(changes) { viewModel.storageVolumes() }
    val downloads by viewModel.downloaded.collectAsState(initial = emptyList())
    val moving by viewModel.moving.collectAsState()
    val moveStatus by viewModel.moveStatus.collectAsState()
    var offerMove by remember { mutableStateOf<StorageVolume?>(null) }
    val chosen = settings.downloads.storage
    val chosenIsIn = volumes.any { it.id == chosen }
    val done = downloads.filter { it.status == DownloadStatus.COMPLETED && it.filePath != null }

    fun choose(volume: StorageVolume) {
        if (volume.id == chosen) return
        viewModel.chooseStorage(volume)
        if (done.any { java.io.File(it.filePath!!).parentFile != volume.folder }) offerMove = volume
    }

    Text("Keep downloads on", style = MaterialTheme.typography.bodyLarge)
    Column(Modifier.selectableGroup()) {
        volumes.forEach { volume ->
            val here = done.filter { java.io.File(it.filePath!!).parentFile == volume.folder }
            val detail = buildString {
                append("${sizeLabel(volume.freeBytes)} free of ${sizeLabel(volume.totalBytes)}")
                if (here.isNotEmpty()) append(" · ${here.size} songs, ${sizeLabel(here.sumOf { it.sizeBytes })}")
            }
            StorageRow(chosen == volume.id, volume.label, detail, if (volume.removable) "storage-card" else "storage-phone") { choose(volume) }
        }
        // The card the person chose is out: what's kept on it waits (and plays from the services meanwhile).
        if (!chosenIsIn) StorageRow(true, "SD card (not in)", "Put it back in: downloads wait for it, and songs on it stream instead until then.", "storage-out") {}
    }
    if (volumes.size == 1 && chosenIsIn) {
        Text(
            "Put an SD card in the phone to keep downloads on it instead of the phone's own storage.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    moving?.let { (finished, total) ->
        Text("Moving song ${(finished + 1).coerceAtMost(total)} of $total…", style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(progress = { finished / total.coerceAtLeast(1).toFloat() }, modifier = Modifier.fillMaxWidth())
    }
    moveStatus?.message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = if (moveStatus?.isError == true) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Text(
        "Downloads on an SD card play from it like any other, but go if the app is uninstalled.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )

    offerMove?.let { target ->
        val elsewhere = done.filter { java.io.File(it.filePath!!).parentFile != target.folder }
        AlertDialog(
            onDismissRequest = { offerMove = null },
            title = { Text("Move your downloads to ${target.label}?") },
            text = {
                Text(
                    "${elsewhere.size} songs (${sizeLabel(elsewhere.sumOf { it.sizeBytes })}) are kept somewhere else. Move them now, or leave them: " +
                        "they still play, and new downloads go to ${target.label}.",
                )
            },
            confirmButton = { TextButton(onClick = { offerMove = null; viewModel.moveDownloads(target) }) { Text("Move them") } },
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

package com.music.connect.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.music.connect.data.Settings
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal fun bassLabel(strength: Int): String = when {
    strength <= 0 -> "off"
    strength < 400 -> "light"
    strength < 750 -> "medium"
    else -> "strong"
}

/** The phone's own equalizer presets, and a bass boost, for what plays on this phone. */
@Composable
internal fun SoundSettings(settings: Settings) {
    val c = appContainer()
    val scope = rememberCoroutineScope()
    fun update(change: (Settings) -> Settings) {
        scope.launch { c.prefs.update(change) }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Equalizer", style = MaterialTheme.typography.bodyLarge)
        if (settings.equalizerPresets.isEmpty()) {
            Text("Play something once to load your phone's equalizer presets.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(settings.equalizerPreset < 0, onClick = { update { it.copy(equalizerPreset = -1) } }, label = { Text("Off") })
                settings.equalizerPresets.forEachIndexed { i, name ->
                    FilterChip(settings.equalizerPreset == i, onClick = { update { it.copy(equalizerPreset = i) } }, label = { Text(name) })
                }
            }
        }
        var boost by remember(settings.bassBoost) { mutableFloatStateOf(settings.bassBoost.toFloat()) }
        Text("Bass boost: ${bassLabel(boost.roundToInt())}", style = MaterialTheme.typography.bodyLarge)
        ValueSlider(
            value = boost,
            onValueChange = { boost = it },
            onValueChangeFinished = { update { it.copy(bassBoost = boost.roundToInt()) } },
            valueRange = 0f..1000f,
            steps = 9,
        )
        Text(
            "For what plays on this phone, not on speakers. Equalizer apps (such as Wavelet) can work on this app's sound too.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

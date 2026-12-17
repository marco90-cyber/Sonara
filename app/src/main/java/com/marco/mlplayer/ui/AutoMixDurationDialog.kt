package com.marco.mlplayer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlin.math.roundToInt

fun autoMixDurationLabel(seconds: Int): String = if (seconds < 12) "Auto" else "$seconds s"

/** Durata del passaggio di AutoMix: tutto a sinistra è automatica (a frasi), poi da 12 a 30 secondi. */
@Composable
fun AutoMixDurationDialog(env: AppEnv) {
    var value by remember { mutableFloatStateOf(env.settings.autoMixSeconds.coerceIn(11, 30).toFloat()) }
    val seconds = value.roundToInt()
    AlertDialog(
        onDismissRequest = { env.autoMixDurationDialog = false },
        confirmButton = { TextButton(onClick = { env.autoMixDurationDialog = false }) { Text("Chiudi") } },
        title = { Text("Durata del passaggio") },
        text = {
            Column {
                Text(
                    if (seconds < 12) "Auto · segue le frasi musicali" else "$seconds s · durata scelta da te",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = value,
                    onValueChange = { value = it; env.settings.autoMixSeconds = it.roundToInt() },
                    valueRange = 11f..30f,
                    steps = 18,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Auto", style = MaterialTheme.typography.labelSmall)
                    Text("20 s", style = MaterialTheme.typography.labelSmall)
                    Text("30 s", style = MaterialTheme.typography.labelSmall)
                }
            }
        },
    )
}

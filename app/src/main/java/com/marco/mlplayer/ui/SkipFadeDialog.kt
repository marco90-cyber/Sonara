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

/** Quanto dura la discesa del volume quando cambi brano a mano: da 0 a 15 secondi. */
@Composable
fun SkipFadeDialog(env: AppEnv) {
    var value by remember { mutableFloatStateOf(env.settings.skipFadeSec.coerceIn(0, 15).toFloat()) }
    val seconds = value.roundToInt()
    AlertDialog(
        onDismissRequest = { env.skipFadeDialog = false },
        confirmButton = { TextButton(onClick = { env.skipFadeDialog = false }) { Text("Chiudi") } },
        title = { Text("Dissolvenza al cambio brano") },
        text = {
            Column {
                Text(
                    if (seconds == 0) "Nessuna: il brano si ferma subito" else "Il brano cala piano in $seconds s, poi parte il nuovo",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Slider(
                    value = value,
                    onValueChange = { value = it; env.settings.skipFadeSec = it.roundToInt() },
                    valueRange = 0f..15f,
                    steps = 14,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("0 s", style = MaterialTheme.typography.labelSmall)
                    Text("15 s", style = MaterialTheme.typography.labelSmall)
                }
            }
        },
    )
}

package com.marco.mlplayer.ui.eq

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.marco.mlplayer.audio.DeviceEq
import com.marco.mlplayer.ui.AppEnv

/** Riga con l'uscita di cui si sta modificando l'equalizzatore; toccandola si apre l'elenco. */
@Composable
internal fun DeviceProfileRow(env: AppEnv) {
    val profiles = env.settings.eqProfiles
    val active = profiles.active ?: return
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Ml.panel)
            .clickable { env.feedback.tapScreen(); open = true }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("EQ di questo dispositivo", color = Ml.textDim, fontSize = 11.sp)
            Text(active.title, color = Ml.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("Profili", color = Ml.primary, fontSize = 13.sp)
    }
    if (open) DeviceProfilesDialog(env) { open = false }
}

@Composable
private fun DeviceProfilesDialog(env: AppEnv, onDismiss: () -> Unit) {
    val profiles = env.settings.eqProfiles
    var renaming by remember { mutableStateOf<DeviceEq?>(null) }
    var deleting by remember { mutableStateOf<DeviceEq?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.text,
        title = { Text("Profili dei dispositivi") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                for (p in profiles.all.sortedByDescending { it.key == profiles.activeKey }) {
                    val inUse = p.key == profiles.activeKey
                    Column {
                        Text(p.title, color = Ml.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            (if (inUse) "In uso · " else "") + (if (p.name.isNotBlank()) "${p.label} · " else "") +
                                if (p.dsp.master) p.dsp.eqLabel() else "DSP spento",
                            color = if (inUse) Ml.primary else Ml.textDim, fontSize = 12.sp,
                        )
                        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Pill("Rinomina", selected = false) { renaming = p }
                            if (!inUse) {
                                // copia sull'uscita in uso: diventa il suo equalizzatore
                                Pill("Usa qui", selected = false, accent = true) { env.settings.updateDsp { p.dsp }; onDismiss() }
                                Pill("Elimina", selected = false) { deleting = p }
                            }
                        }
                    }
                }
                Text(
                    "Ogni modifica resta sul dispositivo in uso. Un dispositivo nuovo parte dall'equalizzatore del momento.",
                    color = Ml.textDim, fontSize = 12.sp,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
    renaming?.let { p ->
        var name by remember(p.key) { mutableStateOf(p.title.take(40)) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.text,
            title = { Text("Rinomina profilo") },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it.take(40) }, singleLine = true, label = { Text("Nome") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Ml.text, unfocusedTextColor = Ml.text, focusedBorderColor = Ml.primary,
                        unfocusedBorderColor = Ml.outlineVariant, focusedLabelColor = Ml.primary, unfocusedLabelColor = Ml.textDim, cursorColor = Ml.primary,
                    ),
                )
            },
            confirmButton = { TextButton(onClick = { profiles.rename(p.key, name); renaming = null }) { Text("Salva") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Annulla") } },
        )
    }
    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.textDim,
            title = { Text("Eliminare il profilo?") },
            text = { Text("«${p.title}»: al prossimo collegamento ripartirà dall'equalizzatore del momento.") },
            confirmButton = { TextButton(onClick = { profiles.delete(p.key); deleting = null }) { Text("Elimina") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Annulla") } },
        )
    }
}

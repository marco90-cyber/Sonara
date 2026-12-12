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
import com.marco.mlplayer.audio.DspSettings
import com.marco.mlplayer.audio.EqProfile
import com.marco.mlplayer.audio.EqTarget
import com.marco.mlplayer.ui.AppEnv

/** Riga con il dispositivo (o il profilo) che si sta modificando; toccandola si apre l'elenco. */
@Composable
internal fun DeviceProfileRow(env: AppEnv) {
    val profiles = env.settings.eqProfiles
    val active = profiles.active ?: return
    val editing = profiles.editingTitle
    var open by remember { mutableStateOf(false) }
    val assigned = profiles.custom(active.profile)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (editing != null) Ml.primaryContainer else Ml.panel)
            .clickable { env.feedback.tapScreen(); open = true }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(if (editing != null) "Stai modificando (anteprima)" else "EQ di questo dispositivo", color = Ml.textDim, fontSize = 11.sp)
            Text(
                editing ?: (active.title + (assigned?.let { " · ${it.name}" } ?: "")),
                color = Ml.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (editing != null) Pill("Fine", selected = true) { env.settings.applyDsp(profiles.stopEditing()) }
        else Text("Profili", color = Ml.primary, fontSize = 13.sp)
    }
    if (open) DeviceProfilesDialog(env) { open = false }
}

/** Finestra aperta sopra l'elenco. */
private sealed interface Ask {
    object New : Ask
    class Rename(val title: String, val apply: (String) -> Unit) : Ask
    class Delete(val text: String, val apply: () -> Unit) : Ask
    class Pick(val device: DeviceEq) : Ask
}

private fun summary(d: DspSettings) = if (d.master) d.eqLabel() else "DSP spento"

@Composable
private fun DeviceProfilesDialog(env: AppEnv, onDismiss: () -> Unit) {
    val st = env.settings
    val profiles = st.eqProfiles
    var ask by remember { mutableStateOf<Ask?>(null) }
    fun edit(target: EqTarget) {
        st.applyDsp(profiles.edit(target))
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.text,
        title = { Text("Profili EQ") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Section("Creati da te")
                for (p in profiles.customs.sortedBy { it.name.lowercase() }) CustomItem(env, p, { edit(EqTarget(true, p.id)) }) { ask = it }
                Pill("+ Nuovo profilo", selected = false, accent = true) { ask = Ask.New }
                Section("Dispositivi")
                for (d in profiles.devices.sortedByDescending { it.key == profiles.activeKey }) {
                    DeviceItem(env, d, { edit(if (d.profile.isEmpty()) EqTarget(false, d.key) else EqTarget(true, d.profile)) }) { ask = it }
                }
                Text(
                    "Ogni dispositivo usa il suo EQ o il profilo che gli assegni. Un profilo assegnato a più dispositivi si modifica per tutti.",
                    color = Ml.textDim, fontSize = 12.sp,
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
    when (val a = ask) {
        Ask.New -> NameDialog("Nuovo profilo", "", onDismiss = { ask = null }) { name ->
            Text("Parte da:", color = Ml.textDim, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // si apre subito in modifica
                Pill("EQ in uso", selected = false, accent = true) { ask = null; edit(EqTarget(true, profiles.create(name, st.dsp))) }
                Pill("Piatto", selected = false, accent = true) { ask = null; edit(EqTarget(true, profiles.create(name, DspSettings(master = true)))) }
            }
        }
        is Ask.Rename -> NameDialog("Rinomina", a.title, onDismiss = { ask = null }, onSave = { a.apply(it); ask = null })
        is Ask.Delete -> AlertDialog(
            onDismissRequest = { ask = null },
            containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.textDim,
            title = { Text("Eliminare il profilo?") },
            text = { Text(a.text) },
            confirmButton = { TextButton(onClick = { a.apply(); ask = null }) { Text("Elimina") } },
            dismissButton = { TextButton(onClick = { ask = null }) { Text("Annulla") } },
        )
        is Ask.Pick -> AlertDialog(
            onDismissRequest = { ask = null },
            containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.text,
            title = { Text("Profilo per ${a.device.title}") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for ((id, name) in listOf("" to "Il suo EQ") + profiles.customs.sortedBy { it.name.lowercase() }.map { it.id to it.name }) {
                        Text(
                            (if (a.device.profile == id) "● " else "○ ") + name,
                            color = if (a.device.profile == id) Ml.primary else Ml.text, fontSize = 15.sp,
                            modifier = Modifier.fillMaxWidth().clickable { st.applyDsp(profiles.assign(a.device.key, id)); ask = null }
                                .padding(vertical = 10.dp),
                        )
                    }
                    if (profiles.customs.isEmpty()) Text("Crea prima un profilo con «+ Nuovo profilo».", color = Ml.textDim, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { ask = null }) { Text("Chiudi") } },
        )
        null -> {}
    }
}

@Composable
private fun Section(title: String) = Text(title, color = Ml.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

@Composable
private fun CustomItem(env: AppEnv, p: EqProfile, onEdit: () -> Unit, ask: (Ask) -> Unit) {
    val profiles = env.settings.eqProfiles
    val used = profiles.devices.count { it.profile == p.id }
    Column {
        Text(p.name, color = Ml.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(
            summary(p.dsp) + if (used == 1) " · su 1 dispositivo" else if (used > 1) " · su $used dispositivi" else "",
            color = Ml.textDim, fontSize = 12.sp,
        )
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("Modifica", selected = false, accent = true, onClick = onEdit)
            Pill("Rinomina", selected = false) { ask(Ask.Rename(p.name) { profiles.renameCustom(p.id, it) }) }
            Pill("Elimina", selected = false) {
                ask(Ask.Delete("«${p.name}»: i dispositivi che lo usano tornano al proprio EQ.") { env.settings.applyDsp(profiles.deleteCustom(p.id)) })
            }
        }
    }
}

@Composable
private fun DeviceItem(env: AppEnv, d: DeviceEq, onEdit: () -> Unit, ask: (Ask) -> Unit) {
    val profiles = env.settings.eqProfiles
    val inUse = d.key == profiles.activeKey
    val assigned = profiles.custom(d.profile)
    Column {
        Text(d.title, color = Ml.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(
            (if (inUse) "In uso · " else "") + (if (d.name.isNotBlank()) "${d.label} · " else "") +
                (assigned?.let { "Profilo «${it.name}»" } ?: summary(d.dsp)),
            color = if (inUse) Ml.primary else Ml.textDim, fontSize = 12.sp,
        )
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("Profilo", selected = false, accent = true) { ask(Ask.Pick(d)) }
            Pill("Modifica", selected = false, onClick = onEdit)
        }
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Pill("Rinomina", selected = false) { ask(Ask.Rename(d.title) { profiles.rename(d.key, it) }) }
            if (!inUse) Pill("Elimina", selected = false) {
                ask(Ask.Delete("«${d.title}»: al prossimo collegamento ripartirà dall'equalizzatore del momento.") { env.settings.applyDsp(profiles.delete(d.key)) })
            }
        }
    }
}

/** Finestra con il campo del nome: con [onSave] ha il tasto Salva, altrimenti le scelte sono in [extra]. */
@Composable
private fun NameDialog(
    title: String, initial: String, onDismiss: () -> Unit, onSave: ((String) -> Unit)? = null,
    extra: @Composable (String) -> Unit = {},
) {
    var name by remember { mutableStateOf(initial.take(40)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Ml.dialog, titleContentColor = Ml.text, textContentColor = Ml.text,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it.take(40) }, singleLine = true, label = { Text("Nome") },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Ml.text, unfocusedTextColor = Ml.text, focusedBorderColor = Ml.primary,
                        unfocusedBorderColor = Ml.outlineVariant, focusedLabelColor = Ml.primary, unfocusedLabelColor = Ml.textDim, cursorColor = Ml.primary,
                    ),
                )
                extra(name)
            }
        },
        confirmButton = { if (onSave != null) TextButton(onClick = { onSave(name) }) { Text("Salva") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

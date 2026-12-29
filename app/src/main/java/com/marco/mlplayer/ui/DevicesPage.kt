package com.marco.mlplayer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.marco.mlplayer.connect.Connect
import com.marco.mlplayer.connect.FoundPc
import com.marco.mlplayer.connect.PairedPc
import com.marco.mlplayer.connect.RemoteState
import com.marco.mlplayer.connect.Selective
import com.marco.mlplayer.connect.SyncMode
import com.marco.mlplayer.connect.TransferRequest
import com.marco.mlplayer.connect.Transfers
import com.marco.mlplayer.util.mmss
import com.marco.mlplayer.yt.Yt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

/** La posizione del brano sul PC, aggiornata due volte al secondo. */
@Composable
private fun remotePosition(s: RemoteState?): Long {
    var p by remember { mutableLongStateOf(0L) }
    LaunchedEffect(s) {
        while (true) {
            p = s?.positionNow() ?: 0L
            delay(500)
        }
    }
    return p
}

@Composable
private fun Cover(item: Yt.Item?, modifier: Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.MusicNote, null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
        if (item != null) AsyncImage(item.cover, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** La barra in basso mentre si comanda il PC (al posto del mini lettore). */
@Composable
fun RemoteBar(env: AppEnv) {
    val pc = Connect.active ?: return
    val s = Connect.remote
    val cs = MaterialTheme.colorScheme
    val bg = deepAccent(cs)
    val fg = onDeepAccent(cs)
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(28.dp)).background(bg)
            .clickable { env.feedback.tapScreen(); env.overlay = Overlay.Devices }
            .height(66.dp).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Cover(s?.track, Modifier.size(44.dp).clip(RoundedCornerShape(10.dp)))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(s?.track?.title ?: "Niente in riproduzione", style = MaterialTheme.typography.titleSmall, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("In riproduzione su ${pc.name}", style = MaterialTheme.typography.bodySmall, color = fg.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = { env.feedback.tapScreen(); Connect.command("prev") }) { Icon(Icons.Filled.SkipPrevious, "Brano precedente", tint = fg) }
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(fg).clickable { env.feedback.tapScreen(); Connect.command("toggle") },
            contentAlignment = Alignment.Center,
        ) { Icon(if (s?.playing == true) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (s?.playing == true) "Pausa" else "Riproduci", tint = bg) }
        IconButton(onClick = { env.feedback.tapScreen(); Connect.command("next") }) { Icon(Icons.Filled.SkipNext, "Brano successivo", tint = fg) }
    }
}

/** Dispositivi: dove suona la musica, abbinamento dei PC, comandi del PC e trasferimento dei dati. */
@Composable
fun DevicesPage(env: AppEnv) {
    val cs = MaterialTheme.colorScheme
    val active = Connect.active
    var codeFor by remember { mutableStateOf<FoundPc?>(null) }
    var typing by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf<PairedPc?>(null) }
    var rename by remember { mutableStateOf<PairedPc?>(null) }
    var devicesOpen by remember { mutableStateOf(true) }
    var question by remember { mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null) }
    var result by remember { mutableStateOf<Pair<String, String>?>(null) }

    LaunchedEffect(Unit) { Connect.search() }

    fun transfer(mode: SyncMode) = Connect.sync(mode, confirm = { text ->
        val answer = CompletableDeferred<Boolean>()
        question = text to answer
        answer.await()
    }, choose = { data, m ->
        if (m == SyncMode.Push) Transfers.ask("Invia al PC", "Scegli cosa mandare al PC.", data, true, "Invia")
        else Transfers.ask("Prendi dal PC", "Scegli cosa prendere dal PC.", data, true, "Prendi")
    }) { result = mode.label to it }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { env.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Indietro") }
            Text("Dispositivi", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (Connect.searching) CircularProgressIndicator(Modifier.padding(end = 14.dp).size(20.dp), strokeWidth = 2.dp)
            else IconButton(onClick = { env.feedback.tapScreen(); Connect.search() }) { Icon(Icons.Filled.Refresh, "Cerca di nuovo") }
        }
        Connect.busy?.let {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(it)
            }
        }
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Row(
                    Modifier.fillMaxWidth().clickable { devicesOpen = !devicesOpen }.padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Dove suona la musica", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Icon(if (devicesOpen) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, if (devicesOpen) "Chiudi" else "Apri")
                }
            }
            if (devicesOpen) item {
                DeviceRow(Icons.Filled.Smartphone, "Questo telefono", if (active == null) "La musica suona qui" else "Tocca per riportare qui la musica", active == null) {
                    if (Connect.active != null) Connect.bringHere()
                }
            }
            if (devicesOpen) items(Connect.paired.size) { i ->
                val p = Connect.paired[i]
                val on = active?.id == p.id
                val seen = Connect.found.any { it.id == p.id }
                DeviceRow(
                    Icons.Filled.Computer, p.name,
                    if (on) "Collegato" else if (seen) "Disponibile · tocca per collegarti" else "Abbinato · ${p.host}",
                    on, menu = { close ->
                        DropdownMenuItem(text = { Text("Rinomina") }, onClick = { close(); rename = p })
                        DropdownMenuItem(text = { Text("Dimentica") }, onClick = { close(); forget = p })
                    },
                ) { if (!on && Connect.busy == null) Connect.connect(p) }
            }
            val news = Connect.found.filter { f -> Connect.paired.none { it.id == f.id } }
            if (devicesOpen) items(news.size) { i ->
                val f = news[i]
                DeviceRow(Icons.Filled.Computer, f.name, "Nuovo · tocca per abbinare", false) { codeFor = f }
            }
            item {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                    if (Connect.paired.isEmpty() && news.isEmpty() && !Connect.searching) Text(
                        "Nessun PC trovato. Sul PC apri Sonara → Impostazioni → Sonara Connect e accendi «Consenti controllo dal telefono». " +
                            "Telefono e PC devono essere sullo stesso Wi-Fi.",
                        style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                    )
                    TextButton(onClick = { typing = true }) { Text("Scrivi l'indirizzo del PC") }
                }
            }
            if (active != null) {
                item { Player(env, Connect.remote) }
                item {
                    Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Trasferisci dati", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Libreria e playlist, gusti e cronologia, sorgenti cambiate.", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        Button(onClick = { transfer(SyncMode.Sync) }, enabled = Connect.busy == null, modifier = Modifier.fillMaxWidth()) { Text(SyncMode.Sync.label) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { transfer(SyncMode.Push) }, enabled = Connect.busy == null, modifier = Modifier.weight(1f)) { Text(SyncMode.Push.label) }
                            FilledTonalButton(onClick = { transfer(SyncMode.Pull) }, enabled = Connect.busy == null, modifier = Modifier.weight(1f)) { Text(SyncMode.Pull.label) }
                        }
                    }
                }
                if (Connect.queue.isNotEmpty()) item {
                    Text("Coda sul PC", Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                itemsIndexed(Connect.queue) { i, t ->
                    val now = i == Connect.remote?.index
                    Row(
                        Modifier.fillMaxWidth().clickable { env.feedback.tapScreen(); Connect.command("jump", i.toDouble()) }.padding(horizontal = 20.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Cover(t, Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(t.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (now) cs.primary else cs.onSurface)
                            Text(t.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    codeFor?.let { pc ->
        InputDialog(
            "Abbina ${pc.name}", "Sul PC: Sonara → Impostazioni → Sonara Connect → «Abbina telefono», poi scrivi qui il codice di 6 cifre.",
            "Codice", KeyboardType.Number, "Abbina", valid = { it.count(Char::isDigit) == 6 }, onDismiss = { codeFor = null },
        ) { codeFor = null; Connect.pair(pc, it) }
    }
    if (typing) InputDialog(
        "Indirizzo del PC", "È scritto sul PC in Impostazioni → Sonara Connect (per esempio 192.168.1.20).",
        "Indirizzo", KeyboardType.Uri, "Cerca", valid = { it.isNotBlank() }, onDismiss = { typing = false },
    ) { text ->
        typing = false
        Connect.addAddress(text) { f -> val p = Connect.paired.firstOrNull { it.id == f.id }; if (p == null) codeFor = f else Connect.connect(p) }
    }
    rename?.let { p ->
        InputDialog(
            "Rinomina il PC", "Il nome compare solo su questo telefono. Lascia vuoto per usare quello del PC.",
            "Nome", KeyboardType.Text, "Salva", valid = { true }, onDismiss = { rename = null }, initial = p.name,
        ) { rename = null; Connect.rename(p, it) }
    }
    forget?.let { p ->
        Confirm("Dimenticare ${p.name}?", "Per ricollegarlo servirà un nuovo codice.", "Dimentica", { forget = null }) { forget = null; Connect.forget(p) }
    }
    question?.let { (text, answer) ->
        Confirm("Sincronizzando si cancellano diversi elementi", text, "Procedi", { question = null; answer.complete(false) }) { question = null; answer.complete(true) }
    }
    result?.let { (title, text) ->
        AlertDialog(
            onDismissRequest = { result = null }, title = { Text(title) }, text = { Text(text) },
            confirmButton = { TextButton(onClick = { result = null }) { Text("Ok") } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceRow(
    icon: ImageVector, title: String, sub: String, selected: Boolean,
    menu: (@Composable (close: () -> Unit) -> Unit)? = null, onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
                .background(if (selected) cs.primaryContainer else cs.surfaceContainer)
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = if (menu == null) null else ({ haptic.performHapticFeedback(HapticFeedbackType.LongPress); open = true }),
                ).padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val fg = if (selected) cs.onPrimaryContainer else cs.onSurface
            Icon(icon, null, tint = fg)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = fg, style = MaterialTheme.typography.titleSmall)
                Text(sub, color = fg.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
            }
            if (selected) Icon(Icons.Filled.Check, "Attivo", tint = fg)
        }
        if (menu != null) DropdownMenu(expanded = open, onDismissRequest = { open = false }) { menu { open = false } }
    }
}

/** I comandi del lettore del PC. */
@Composable
private fun Player(env: AppEnv, s: RemoteState?) {
    val cs = MaterialTheme.colorScheme
    val position = remotePosition(s)
    var drag by remember { mutableStateOf<Float?>(null) }
    var volume by remember { mutableStateOf<Float?>(null) }
    val duration = s?.durationMs ?: 0L
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Cover(s?.track, Modifier.size(200.dp).clip(RoundedCornerShape(20.dp)))
        Spacer(Modifier.height(12.dp))
        Text(s?.track?.title ?: "Niente in riproduzione", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (s?.loading == true) "Carico…" else s?.track?.artist.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Slider(
            value = drag ?: if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = { drag = it },
            onValueChangeFinished = { drag?.let { Connect.command("seek", it.toDouble() * duration) }; drag = null },
            enabled = duration > 0,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(mmss(drag?.let { (it * duration).toLong() } ?: position), style = MaterialTheme.typography.labelSmall)
            Text(mmss(duration), style = MaterialTheme.typography.labelSmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { env.feedback.tapScreen(); Connect.command("shuffle", if (s?.shuffle == true) 0.0 else 1.0) }) {
                Icon(Icons.Filled.Shuffle, "Casuale", tint = if (s?.shuffle == true) cs.primary else cs.onSurfaceVariant)
            }
            IconButton(onClick = { env.feedback.tapScreen(); Connect.command("prev") }) { Icon(Icons.Filled.SkipPrevious, "Brano precedente", Modifier.size(34.dp)) }
            FilledIconButton(onClick = { env.feedback.tapScreen(); Connect.command("toggle") }, modifier = Modifier.size(64.dp)) {
                Icon(if (s?.playing == true) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (s?.playing == true) "Pausa" else "Riproduci", Modifier.size(34.dp))
            }
            IconButton(onClick = { env.feedback.tapScreen(); Connect.command("next") }) { Icon(Icons.Filled.SkipNext, "Brano successivo", Modifier.size(34.dp)) }
            IconButton(onClick = { env.feedback.tapScreen(); Connect.command("repeat") }) {
                Icon(if (s?.repeat == "one") Icons.Filled.RepeatOne else Icons.Filled.Repeat, "Ripetizione", tint = if (s != null && s.repeat != "off") cs.primary else cs.onSurfaceVariant)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.VolumeUp, "Volume del PC", tint = cs.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Slider(
                value = volume ?: s?.volume ?: 0f,
                onValueChange = { volume = it },
                onValueChangeFinished = { volume?.let { Connect.command("volume", it.toDouble()) }; volume = null },
            )
        }
    }
}

@Composable
private fun InputDialog(
    title: String, text: String, label: String, type: KeyboardType, ok: String,
    valid: (String) -> Boolean, onDismiss: () -> Unit, initial: String = "", onOk: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(text)
                OutlinedTextField(value, { value = it }, singleLine = true, label = { Text(label) }, keyboardOptions = KeyboardOptions(keyboardType = type))
            }
        },
        confirmButton = { TextButton(onClick = { onOk(value.trim()) }, enabled = valid(value)) { Text(ok) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

@Composable
private fun Confirm(title: String, text: String, ok: String, onDismiss: () -> Unit, onOk: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton(onClick = onOk) { Text(ok) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

/** «Scegli cosa passare»: voci intere, le playlist una per una e, se serve, se tenere o sostituire quello che c'è già. */
@Composable
fun TransferPicker(req: TransferRequest) {
    val cat = remember(req) { Selective.catalog(req.data) }
    var favorites by remember(req) { mutableStateOf(cat.favorites > 0) }
    var saved by remember(req) { mutableStateOf(cat.saved > 0) }
    var taste by remember(req) { mutableStateOf(cat.hasTaste) }
    var sources by remember(req) { mutableStateOf(cat.sources > 0) }
    val playlists = remember(req) { mutableStateListOf<String>().apply { addAll(cat.playlists.map { it.id }) } }
    val imports = remember(req) { mutableStateListOf<String>().apply { addAll(cat.imports.map { it.id }) } }
    var replace by remember(req) { mutableStateOf(false) }
    val selection = Selective.Selection(favorites, saved, taste, sources, playlists.toSet(), imports.toSet())
    val everything = favorites == (cat.favorites > 0) && saved == (cat.saved > 0) && taste == cat.hasTaste && sources == (cat.sources > 0) &&
        playlists.size == cat.playlists.size && imports.size == cat.imports.size

    @Composable
    fun Check(text: String, on: Boolean, change: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().clickable { change(!on) }, verticalAlignment = Alignment.CenterVertically) {
            Checkbox(on, { change(it) })
            Text(text, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }

    AlertDialog(
        onDismissRequest = req.onCancel,
        title = { Text(req.title) },
        text = {
            if (cat.isEmpty) Text("Qui non c'è niente da scegliere.") else Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(req.intro, style = MaterialTheme.typography.bodyMedium)
                Check("Seleziona tutto", everything) { on ->
                    favorites = on && cat.favorites > 0; saved = on && cat.saved > 0; taste = on && cat.hasTaste; sources = on && cat.sources > 0
                    playlists.clear(); imports.clear()
                    if (on) { playlists.addAll(cat.playlists.map { it.id }); imports.addAll(cat.imports.map { it.id }) }
                }
                if (cat.favorites > 0) Check("Brani preferiti (${cat.favorites})", favorites) { favorites = it }
                if (cat.saved > 0) Check("Salvati: album, artisti e playlist (${cat.saved})", saved) { saved = it }
                if (cat.hasTaste) Check("Gusti e cronologia (non mi piace, ascolti, cronologia, generi e artisti preferiti)", taste) { taste = it }
                if (cat.sources > 0) Check("Sorgenti cambiate (${cat.sources})", sources) { sources = it }
                if (cat.playlists.isNotEmpty()) {
                    Text("Le tue playlist", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    for (p in cat.playlists) Check("${p.label} (${p.count})", p.id in playlists) { if (it) playlists.add(p.id) else playlists.remove(p.id) }
                }
                if (cat.imports.isNotEmpty()) {
                    Text("Playlist importate", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    for (p in cat.imports) Check("${p.label} (${p.count})", p.id in imports) { if (it) imports.add(p.id) else imports.remove(p.id) }
                }
                if (req.askMode) {
                    Text("Con quello che hai già", Modifier.padding(top = 10.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Row(Modifier.fillMaxWidth().clickable { replace = false }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(!replace, { replace = false }); Text("Tieni quello che ho già e aggiungi")
                    }
                    Row(Modifier.fillMaxWidth().clickable { replace = true }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(replace, { replace = true }); Text("Sostituisci quello che ho con questo")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { req.onPick(selection, replace) }, enabled = !cat.isEmpty && !selection.isEmpty) { Text(req.ok) } },
        dismissButton = { TextButton(onClick = req.onCancel) { Text("Annulla") } },
    )
}

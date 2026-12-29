package com.marco.mlplayer.connect

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.marco.mlplayer.MLPlayerApp
import com.marco.mlplayer.data.Track
import com.marco.mlplayer.ui.Tab
import com.marco.mlplayer.ui.resetHomeFeed
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.yt.FavArtists
import com.marco.mlplayer.yt.ImportRunner
import com.marco.mlplayer.yt.Yt
import com.marco.mlplayer.yt.YtOverrides
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Un PC abbinato; [syncId] è l'ultima sincronizzazione conclusa con lui. */
data class PairedPc(val id: String, val name: String, val host: String, val port: Int, val token: String, val syncId: String = "", val renamed: Boolean = false)

/** Cosa sta facendo il lettore del PC; [at] è quando è arrivata la notizia (orologio del telefono). */
data class RemoteState(
    val track: Yt.Item?, val positionMs: Long, val durationMs: Long, val playing: Boolean, val loading: Boolean,
    val volume: Float, val shuffle: Boolean, val repeat: String, val index: Int, val queueVersion: Int,
    val errorSeq: Int, val error: String, val at: Long,
) {
    /** La posizione stimata adesso. */
    fun positionNow(): Long {
        val p = if (playing && !loading) positionMs + (SystemClock.elapsedRealtime() - at) else positionMs
        return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
    }
}

enum class SyncMode(val wire: String, val label: String) { Sync("sync", "Sincronizza ora"), Push("push", "Invia al PC"), Pull("pull", "Prendi dal PC") }

/**
 * Sonara Connect: comanda Sonara per Windows sulla rete di casa, passa la musica tra telefono e PC e trasferisce i dati.
 * Ci si collega solo a mano (da «Dispositivi»). Tutto lo stato si tocca dal thread principale.
 */
object Connect {
    private const val TAG = "Connect"

    private var app: MLPlayerApp? = null
    private var prefs: SharedPreferences? = null
    private var deviceId = ""

    var paired by mutableStateOf(emptyList<PairedPc>())
        private set
    /** Il PC comandato adesso; null = suona questo telefono. */
    var active by mutableStateOf<PairedPc?>(null)
        private set
    var remote by mutableStateOf<RemoteState?>(null)
        private set
    var queue by mutableStateOf(emptyList<Yt.Item>())
        private set
    var found by mutableStateOf(emptyList<FoundPc>())
        private set
    var searching by mutableStateOf(false)
        private set
    /** Operazione in corso da mostrare (collegamento, sincronizzazione…); null = niente. */
    var busy by mutableStateOf<String?>(null)
        private set
    /** Messaggio breve da mostrare in basso. */
    var notice by mutableStateOf<String?>(null)

    private var poll: Job? = null
    private var queueVersion = -1
    private var errorSeq = -1
    private val order = Mutex()

    fun init(a: MLPlayerApp) {
        app = a
        val p = a.getSharedPreferences("sonara_connect", Context.MODE_PRIVATE)
        prefs = p
        deviceId = p.getString("device", null) ?: UUID.randomUUID().toString().also { p.edit().putString("device", it).apply() }
        paired = runCatching {
            val list = JSONArray(p.getString("paired", "[]"))
            (0 until list.length()).map { i ->
                val o = list.getJSONObject(i)
                PairedPc(o.getString("id"), o.optString("name", "PC"), o.optString("host"), o.optInt("port", ConnectClient.DEFAULT_PORT), o.getString("token"), o.optString("sync"), o.optBoolean("renamed"))
            }
        }.getOrDefault(emptyList())
    }

    private fun store(list: List<PairedPc>) {
        paired = list
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("host", it.host).put("port", it.port).put("token", it.token).put("sync", it.syncId).put("renamed", it.renamed)) }
        prefs?.edit()?.putString("paired", a.toString())?.apply()
    }

    private fun update(pc: PairedPc) {
        store(paired.map { if (it.id == pc.id) pc else it })
        if (active?.id == pc.id) active = pc
    }

    /** Dopo un ripristino dei dati: la prossima sincronizzazione unisce e basta. */
    fun forgetSync() = store(paired.map { it.copy(syncId = "") })

    private fun launch(block: suspend (MLPlayerApp) -> Unit) {
        val a = app ?: return
        a.appScope.launch { block(a) }
    }

    private suspend fun call(pc: PairedPc, method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 6000): JSONObject =
        withContext(Dispatchers.IO) { ConnectClient.request(pc.host, pc.port, method, path, pc.token, body, timeoutMs) }

    // ------------------------------------------------------------------ ricerca e abbinamento

    fun search() {
        if (searching) return
        searching = true
        launch {
            try {
                found = withContext(Dispatchers.IO) { ConnectClient.discover() }
                found.forEach { follow(it) }
            } catch (e: Exception) {
                AppLog.w(TAG, "Ricerca dei PC non riuscita: ${e.message}")
            } finally {
                searching = false
            }
        }
    }

    /** Il router può aver cambiato l'indirizzo del PC: si tiene quello trovato adesso. */
    private fun follow(f: FoundPc) {
        val p = paired.firstOrNull { it.id == f.id } ?: return
        val name = if (p.renamed) p.name else f.name
        if (p.host != f.host || p.port != f.port || p.name != name) update(p.copy(host = f.host, port = f.port, name = name))
    }

    /** Un PC scritto a mano. */
    fun addAddress(address: String, onFound: (FoundPc) -> Unit) = launch {
        busy = "Cerco il PC…"
        try {
            val f = withContext(Dispatchers.IO) { ConnectClient.probe(address) }
            follow(f)
            found = listOf(f) + found.filter { it.id != f.id }
            onFound(f)
        } catch (e: Exception) {
            notice = e.message
        } finally {
            busy = null
        }
    }

    fun pair(pc: FoundPc, code: String) = launch { a ->
        busy = "Abbino…"
        try {
            val body = JSONObject().put("code", code.filter { it.isDigit() }).put("deviceId", deviceId).put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            val r = withContext(Dispatchers.IO) { ConnectClient.request(pc.host, pc.port, "POST", "/pair", body = body) }
            val p = PairedPc(pc.id, r.optString("pcName", pc.name), pc.host, pc.port, r.getString("token"))
            store(paired.filter { it.id != p.id } + p)
            AppLog.i(TAG, "Abbinato a ${p.name} (${p.host})")
            link(a, p)
        } catch (e: Exception) {
            AppLog.w(TAG, "Abbinamento non riuscito: ${e.message}")
            notice = e.message ?: "Abbinamento non riuscito"
        } finally {
            busy = null
        }
    }

    /** Un nome tuo per il PC (vuoto = torna quello del PC). */
    fun rename(pc: PairedPc, name: String) {
        val n = name.trim()
        val current = paired.firstOrNull { it.id == pc.id } ?: return
        update(if (n.isEmpty()) current.copy(renamed = false) else current.copy(name = n, renamed = true))
        if (n.isEmpty()) search()
    }

    fun forget(pc: PairedPc) = launch {
        if (active?.id == pc.id) disconnect()
        store(paired.filter { it.id != pc.id })
        runCatching { call(pc, "POST", "/unpair", JSONObject(), 3000) }
    }

    // ------------------------------------------------------------------ collegamento

    fun connect(pc: PairedPc) = launch { a ->
        if (active?.id == pc.id) return@launch
        busy = "Mi collego a ${pc.name}…"
        try {
            link(a, pc)
        } catch (e: Exception) {
            AppLog.w(TAG, "Collegamento a ${pc.name} non riuscito: ${e.message}")
            if (e is ConnectException && e.status == 401) {
                store(paired.filter { it.id != pc.id })
                notice = "Sul PC questo telefono non è più abbinato: abbinalo di nuovo"
            } else notice = e.message ?: "Collegamento non riuscito"
        } finally {
            busy = null
        }
    }

    /** Si collega e, se qui sta suonando un brano online, lo passa al PC dallo stesso punto. */
    private suspend fun link(a: MLPlayerApp, saved: PairedPc) {
        var pc = saved
        val first = try {
            call(pc, "GET", "/state", timeoutMs = 4000)
        } catch (e: ConnectException) {
            if (e.status != 0) throw e
            val again = withContext(Dispatchers.IO) { ConnectClient.discover() }.firstOrNull { it.id == pc.id } ?: throw e
            pc = pc.copy(host = again.host, port = again.port, name = if (pc.renamed) pc.name else again.name)
            update(pc)
            call(pc, "GET", "/state", timeoutMs = 4000)
        }
        var state = parse(first)
        val engine = a.engine
        val current = engine.currentTrack
        val playingHere = engine.wantsPlay
        // si passa quello che suona qui; se qui è in pausa, solo quando sul PC non c'è niente
        if (current != null && Yt.itemOf(current) != null && (playingHere || state.track == null)) {
            val (tracks, index) = engine.playOrder()
            val online = tracks.mapNotNull { Yt.itemOf(it) }
            val at = online.indexOfFirst { it.videoId == Yt.itemOf(current)?.videoId }.coerceAtLeast(0)
            if (online.isNotEmpty() && tracks.getOrNull(index)?.uri == current.uri) {
                state = parse(call(pc, "POST", "/play", playBody(online, at, engine.positionMs, playingHere, false)))
            }
        }
        engine.pause()
        queueVersion = -1
        errorSeq = state.errorSeq
        queue = emptyList()
        remote = state
        active = pc
        if (a.env.tab == Tab.NowPlaying) a.env.tab = Tab.Home
        startPolling()
    }

    fun disconnect() {
        poll?.cancel()
        poll = null
        active = null
        remote = null
        queue = emptyList()
    }

    /** «Questo telefono»: riprende qui quello che suona sul PC, dallo stesso punto, e il PC si mette in pausa. */
    fun bringHere() = launch { a ->
        val pc = active ?: return@launch
        busy = "Passo la musica al telefono…"
        try {
            val r = order.withLock { call(pc, "POST", "/take", JSONObject()) }
            val items = items(r.optJSONArray("tracks"))
            disconnect()
            if (items.isNotEmpty()) a.engine.resumeQueue(items.map { Yt.toTrack(it) }, r.optInt("index"), r.optLong("positionMs"), r.optBoolean("playing"))
        } catch (e: Exception) {
            // il PC non risponde: ci si scollega lo stesso
            AppLog.w(TAG, "Passaggio al telefono non riuscito: ${e.message}")
            disconnect()
            notice = e.message
        } finally {
            busy = null
        }
    }

    /** Il telefono si è messo a suonare da solo (notifica, cuffie, un file locale): torna lui il lettore. */
    fun onLocalPlayback() {
        val pc = active ?: return
        disconnect()
        notice = "Suono sul telefono: scollegato da ${pc.name}"
    }

    private fun startPolling() {
        poll?.cancel()
        val a = app ?: return
        poll = a.appScope.launch {
            var failures = 0
            while (isActive) {
                val pc = active ?: break
                if (ImportRunner.visible) {
                    try {
                        applyState(call(pc, "GET", "/state", timeoutMs = 4000))
                        val v = remote?.queueVersion ?: -1
                        if (v != queueVersion) {
                            val q = call(pc, "GET", "/queue")
                            queue = items(q.optJSONArray("tracks"))
                            queueVersion = q.optInt("queueVersion", v)
                        }
                        failures = 0
                    } catch (e: ConnectException) {
                        if (e.status == 401 || ++failures >= 5) {
                            AppLog.w(TAG, "Collegamento perso: ${e.message}")
                            notice = "Collegamento con ${pc.name} perso"
                            disconnect()
                            break
                        }
                    }
                }
                delay(1000)
            }
        }
    }

    private fun applyState(o: JSONObject) {
        if (active == null) return
        val s = parse(o)
        if (s.errorSeq != errorSeq) {
            errorSeq = s.errorSeq
            if (s.error.isNotBlank()) notice = "Sul PC: ${s.error}"
        }
        remote = s
    }

    private fun parse(o: JSONObject) = RemoteState(
        track = o.optJSONObject("track")?.let { Yt.Item.fromJson(it) },
        positionMs = o.optLong("positionMs"), durationMs = o.optLong("durationMs"),
        playing = o.optBoolean("playing"), loading = o.optBoolean("loading"),
        volume = o.optDouble("volume", 1.0).toFloat(), shuffle = o.optBoolean("shuffle"),
        repeat = o.optString("repeat", "off"), index = o.optInt("index", -1), queueVersion = o.optInt("queueVersion"),
        errorSeq = o.optInt("errorSeq"), error = o.optString("error"), at = SystemClock.elapsedRealtime(),
    )

    private fun items(a: JSONArray?): List<Yt.Item> =
        if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let { o -> Yt.Item.fromJson(o) } }

    private fun json(items: List<Yt.Item>) = JSONArray().apply { items.forEach { put(it.toJson()) } }

    private fun playBody(items: List<Yt.Item>, index: Int, positionMs: Long, playing: Boolean, shuffle: Boolean) =
        JSONObject().put("tracks", json(items)).put("index", index).put("positionMs", positionMs).put("playing", playing).put("shuffle", shuffle)

    // ------------------------------------------------------------------ comandi

    private fun send(path: String, body: JSONObject) = launch {
        val pc = active ?: return@launch
        try {
            // un comando alla volta, nell'ordine in cui sono stati dati
            order.withLock { applyState(call(pc, "POST", path, body, 10_000)) }
        } catch (e: Exception) {
            notice = e.message
        }
    }

    fun command(name: String, value: Double = 0.0) {
        val s = remote
        // la barra reagisce subito, poi arriva lo stato vero
        if (s != null) remote = when (name) {
            "toggle" -> s.copy(playing = !s.playing, positionMs = s.positionNow(), at = SystemClock.elapsedRealtime())
            "seek" -> s.copy(positionMs = value.toLong(), at = SystemClock.elapsedRealtime())
            "volume" -> s.copy(volume = value.toFloat())
            else -> s
        }
        send("/cmd", JSONObject().put("cmd", name).put("value", value))
    }

    /** Una coda scelta nell'app mentre si è collegati: va sul PC. False = va suonata qui (non collegati, o file del telefono). */
    fun takeQueue(tracks: List<Track>, startIndex: Int, shuffle: Boolean): Boolean {
        val pc = active ?: return false
        val start = tracks.getOrNull(startIndex.coerceIn(0, tracks.lastIndex)) ?: return false
        val first = Yt.itemOf(start)
        if (first == null) {
            disconnect()
            notice = "I file del telefono non si possono suonare sul PC: suono qui"
            return false
        }
        var items = tracks.mapNotNull { Yt.itemOf(it) }
        var index = items.indexOfFirst { it.videoId == first.videoId }.coerceAtLeast(0)
        if (shuffle) {
            items = listOf(first) + (items - first).shuffled()
            index = 0
        }
        send("/play", playBody(items, index, 0L, true, shuffle))
        notice = "Suona su ${pc.name}"
        return true
    }

    /** «Aggiungi alla coda» o «Riproduci dopo» mentre si è collegati. */
    fun takeInsert(t: Track, next: Boolean): Boolean {
        if (active == null) return false
        val item = Yt.itemOf(t)
        if (item == null) notice = "I file del telefono non si possono mettere nella coda del PC"
        else send("/cmd", JSONObject().put("cmd", if (next) "playnext" else "add").put("tracks", json(listOf(item))))
        return true
    }

    // ------------------------------------------------------------------ trasferimento dati

    private fun capture(a: MLPlayerApp) = JSONObject()
        .put("library", JSONObject(a.ytStore.exportJson()))
        .put("imports", JSONObject(a.ytImports.exportJson()))
        .put("sources", JSONObject(YtOverrides.exportJson()))
        .put("favGenres", a.settings.favGenres)
        .put("favArtists", JSONArray().apply { FavArtists.parse(a.settings.favArtists).forEach { put(it.toJson()) } })

    private fun replace(a: MLPlayerApp, data: JSONObject) {
        a.ytStore.replaceFrom(data.getJSONObject("library").toString())
        a.ytImports.replaceFrom(data.getJSONObject("imports").toString())
        YtOverrides.replaceFrom(data.getJSONObject("sources").toString())
        val genres = data.optString("favGenres")
        val artists = data.optJSONArray("favArtists")?.toString() ?: "[]"
        if (genres != a.settings.favGenres || FavArtists.parse(artists) != FavArtists.parse(a.settings.favArtists)) {
            a.settings.favGenres = genres
            a.settings.favArtists = artists
        }
        resetHomeFeed()
    }

    /** I dati di questo telefono, com'è il formato di Connect. */
    fun snapshot(a: MLPlayerApp): JSONObject = capture(a)

    /** Sostituisce i dati di questo telefono con [data]. */
    fun applyData(a: MLPlayerApp, data: JSONObject) = replace(a, data)

    /** Cosa si è scelto di passare, e se sostituire quello che c'è già. */
    class Choice(val selection: Selective.Selection, val replace: Boolean)

    /** Sopra questo numero di cancellazioni «Sincronizza ora» chiede conferma. */
    private const val ASK_REMOVALS = 10

    /**
     * «Sincronizza ora», «Invia al PC», «Prendi dal PC». [confirm] chiede all'utente quando si cancellerebbe tanto;
     * [choose] fa scegliere cosa passare (riceve i dati da cui scegliere, null = annullato);
     * [done] riceve il riassunto di cosa è cambiato.
     */
    fun sync(
        mode: SyncMode, confirm: suspend (String) -> Boolean, choose: suspend (JSONObject, SyncMode) -> Choice?,
        done: (String) -> Unit,
    ) = launch { a ->
        val pc = active ?: return@launch
        if (busy != null) return@launch
        busy = "${mode.label}…"
        try {
            val before = capture(a)
            val beforeText = before.toString()
            when (mode) {
                SyncMode.Sync -> {
                    val r = call(pc, "POST", "/sync", JSONObject().put("mode", "sync").put("since", pc.syncId).put("data", before), 90_000)
                    val phone = r.getJSONObject("phone")
                    val onPc = r.getJSONObject("pc")
                    val summary = "Telefono: ${phone.optInt("added")} aggiunti, ${phone.optInt("removed")} tolti\n" +
                        "PC: ${onPc.optInt("added")} aggiunti, ${onPc.optInt("removed")} tolti"
                    if (phone.optInt("removed") + onPc.optInt("removed") >= ASK_REMOVALS) {
                        busy = null
                        if (!confirm("$summary\n\nProcedere?")) return@launch
                        busy = "${mode.label}…"
                    }
                    if (capture(a).toString() != beforeText) throw ConnectException(0, "I dati del telefono sono cambiati nel frattempo: riprova")
                    replace(a, r.getJSONObject("data"))
                    call(pc, "POST", "/commit", JSONObject().put("id", r.getString("id")), 60_000)
                    update((paired.firstOrNull { it.id == pc.id } ?: pc).copy(syncId = r.getString("id")))
                    AppLog.i(TAG, "${mode.label}: ${summary.replace('\n', ' ')}")
                    done(summary)
                }
                SyncMode.Push -> {
                    busy = null
                    val c = choose(before, mode) ?: return@launch
                    busy = "${mode.label}…"
                    val body = JSONObject().put("mode", "push").put("select", c.selection.toJson()).put("replace", c.replace)
                        .put("data", Selective.filter(before, c.selection))
                    val r = call(pc, "POST", "/sync", body, 90_000)
                    // un PC non aggiornato manderebbe tutto: meglio fermarsi prima che applichi qualcosa
                    if (r.optInt("proto") < 2) throw ConnectException(0, "Aggiorna Sonara sul PC per scegliere cosa inviare")
                    val onPc = r.getJSONObject("pc")
                    call(pc, "POST", "/commit", JSONObject().put("id", r.getString("id")), 60_000)
                    val summary = "PC: ${onPc.optInt("added")} aggiunti, ${onPc.optInt("removed")} tolti"
                    AppLog.i(TAG, "${mode.label}: $summary")
                    done(summary)
                }
                SyncMode.Pull -> {
                    val r = call(pc, "POST", "/sync", JSONObject().put("mode", "pull").put("data", JSONObject().put("library", JSONObject())), 90_000)
                    if (r.optInt("proto") < 2) throw ConnectException(0, "Aggiorna Sonara sul PC per scegliere cosa prendere")
                    val theirs = r.getJSONObject("data")
                    busy = null
                    val c = choose(theirs, mode) ?: return@launch
                    busy = "${mode.label}…"
                    val result = Selective.overlay(before, theirs, c.selection, c.replace)
                    if (capture(a).toString() != beforeText) throw ConnectException(0, "I dati del telefono sono cambiati nel frattempo: riprova")
                    val (added, removed) = Selective.count(before, result)
                    replace(a, result)
                    call(pc, "POST", "/commit", JSONObject().put("id", r.getString("id")), 60_000)
                    val summary = "Telefono: $added aggiunti, $removed tolti"
                    AppLog.i(TAG, "${mode.label}: $summary")
                    done(summary)
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "${mode.label} non riuscita", e)
            done("Non riuscita: ${e.message}")
        } finally {
            busy = null
        }
    }
}

package com.marco.mlplayer.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.marco.mlplayer.audio.DeviceEqProfiles
import com.marco.mlplayer.audio.DspSettings
import com.marco.mlplayer.audio.EqHistory
import com.marco.mlplayer.audio.EqPart
import com.marco.mlplayer.yt.TrackFilter
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty
import org.json.JSONArray
import org.json.JSONObject

/** Tutte le preferenze create da [Settings], per chiave: serve al ripristino. */
internal object PrefRegistry {
    val all = LinkedHashMap<String, Pref<*>>()
}

/** Una preferenza: si usa come una variabile, si salva da sola e l'interfaccia si aggiorna quando cambia. */
class Pref<T>(
    private val sp: SharedPreferences,
    val key: String,
    private val def: T,
    stored: T,
    private val put: SharedPreferences.Editor.(T) -> Unit,
) : ReadWriteProperty<Any?, T> {
    init { PrefRegistry.all[key] = this }

    private var value by mutableStateOf(stored)

    override fun getValue(thisRef: Any?, property: KProperty<*>): T = value

    override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
        this.value = value
        sp.edit().apply { put(value) }.apply()
    }

    /** Torna al valore di partenza. */
    fun reset() {
        value = def
        sp.edit().remove(key).apply()
    }
}

/** Preset dell'equalizzatore salvato dall'utente (configurazione completa). */
data class UserPreset(val name: String, val part: EqPart)

class Settings(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("mlplayer_settings", Context.MODE_PRIVATE)

    private fun bool(key: String, def: Boolean) = Pref(sp, key, def, sp.getBoolean(key, def)) { putBoolean(key, it) }
    private fun int(key: String, def: Int) = Pref(sp, key, def, sp.getInt(key, def)) { putInt(key, it) }
    private fun float(key: String, def: Float) = Pref(sp, key, def, sp.getFloat(key, def)) { putFloat(key, it) }
    private fun string(key: String, def: String) = Pref(sp, key, def, sp.getString(key, def) ?: def) { putString(key, it) }

    /** Le impostazioni da portare su un altro telefono (senza cartelle e percorsi, che lì non esistono). */
    fun exportPrefs(): org.json.JSONObject = org.json.JSONObject().also { o ->
        for ((k, v) in sp.all) if (k in PrefRegistry.all && k !in NOT_PORTABLE && v != null) o.put(k, v)
    }

    /** Scrive le impostazioni di un altro telefono. Serve riavviare l'app perché abbiano effetto. */
    fun importPrefs(o: org.json.JSONObject) {
        val e = sp.edit()
        for (k in o.keys()) {
            if (k in NOT_PORTABLE || k !in PrefRegistry.all) continue
            when (val v = o.get(k)) {
                is Boolean -> e.putBoolean(k, v)
                is Int -> e.putInt(k, v)
                is Double -> e.putFloat(k, v.toFloat())
                is String -> e.putString(k, v)
            }
        }
        e.commit()
    }

    // Aspetto (tema chiaro/scuro, colori e interruttori sono in MLThemeSettings)
    /** Colori dell'app presi dalla copertina del brano in riproduzione. */
    var coverColors by bool("cover_colors", true)
    /** VU meter nel lettore. */
    var showVu by bool("show_vu", false)
    /** Cursore del volume dell'app nel lettore (spento di default). */
    var showVolume by bool("show_volume", false)
    /** Forma d'onda al posto della barra di avanzamento: 0 = spenta, 1 = senza usare i dati mobili, 2 = sempre. */
    var waveMode by int("wave_mode", 1)
    /** Lancette dei VU: 0 = morbide (300 ms), 1 = rapide (120 ms) */
    var vuSpeed by int("vu_speed", 0)
    /** Riferimento dei VU: livello RMS in dBFS che vale 0 VU (-20/-18/-14/-12), 0 = scala in dBFS di picco. */
    var vuRef by int("vu_ref", 0)

    /** Curva dell'equalizzatore fissata in alto: scorrendo diventa una striscia compatta. */
    var curvePinned by bool("curve_pinned", true)
    var keepScreenOn by bool("keep_screen_on", false)

    /** Sensibilità dell'analizzatore (offset di visualizzazione in dB, -24..+24) */
    var analyzerSens by int("analyzer_sens", 0)

    /** AutoMix: i brani si sovrappongono, a ritmo quando i tempi sono vicini. */
    var autoMix by bool("automix", false)
    /** Durata del passaggio di AutoMix in secondi: 11 = automatica, 12..30 fissa. */
    var autoMixSeconds by int("automix_seconds", 11)
    /** Scambio dei bassi a tempo durante il passaggio. */
    var autoMixBassSwap by bool("automix_bass_swap", true)
    /** Modalità DJ di AutoMix: passaggi di 64/32/16 battute, BPM fino al 20%, tonalità ignorata. */
    var autoMixDj by bool("automix_dj", false)
    /** Modalità DJ: eco, freno e stacco a tempo quando i due brani non si possono sovrapporre a lungo. */
    var autoMixFx by bool("automix_fx", true)

    // Testi
    /** Animazione del testo: 0 = classico, 1 = Flow, 2 = Halo, 3 = Letter Motion. */
    var lyricsStyle by int("lyrics_style", 0)
    /** Quando cambi brano a mano, il brano che sta suonando cala piano invece di fermarsi di botto. */
    var skipFade by bool("skip_fade", true)
    /** Durata della discesa del volume in secondi (0 .. 15). */
    var skipFadeSec by int("skip_fade_sec", 3)
    /** Dimensione del testo nella pagina Testo (0,7 .. 1,6). */
    var lyricsScale by float("lyrics_scale", 1f)
    var lyricsTranslate by bool("lyrics_translate", false)
    var lyricsRomanize by bool("lyrics_romanize", false)
    /** Nel lettore il testo si apre sopra la copertina (invece che in una pagina a parte). */
    var lyricsOnCover by bool("lyrics_on_cover", false)
    /** Salva i testi trovati anche dentro i file (tag LYRICS). */
    var lyricsSaveToFile by bool("lyrics_save_file", true)
    /** Modello Whisper per generare i testi: 0 = Base, 1 = Small. */
    var whisperModel by int("whisper_model", 0)
    /** Lingua del testo da generare: "auto" = la riconosce dal brano e poi la fissa; altrimenti il codice ("it", "en"…). */
    var whisperLang by string("whisper_lang", "auto")

    // Tatto
    var hapticScreen by bool("haptic_screen", true)

    /** 0 = leggera, 1 = media, 2 = forte */
    var hapticStrength by int("haptic_strength", 1)

    // Streaming
    /** Qualità dell'audio in streaming con il Wi-Fi: 0 = massima, 1 = alta (fino a 160 kbps), 2 = risparmio. */
    var qualityWifi by int("quality_wifi", 0)
    /** Come sopra, con i dati mobili (o qualunque rete a consumo). */
    var qualityMobile by int("quality_mobile", 0)
    /** Dimensione della cache audio in MB (0 = spenta); vale dal prossimo avvio. */
    var cacheMb by int("cache_mb", 500)

    // Consigliati e benvenuto
    /** Paese dei consigliati di YouTube Music (codice ISO); vuoto = automatico, quello in cui ci si trova. */
    var region by string("region", "")
    /** Generi preferiti (id separati da virgola): aiutano la Home personalizzata. */
    var favGenres by string("fav_genres", "")
    /** Artisti scartati dalle proposte (id separati da virgola): non vengono più riproposti. */
    var dismissedArtists by string("dismissed_artists", "")
    /** Artisti preferiti (elenco JSON): la Home li mette in primo piano. */
    var favArtists by string("fav_artists", "")
    /** La schermata di benvenuto è già stata vista (o saltata). */
    var onboardingDone by bool("onboarding_done", false)

    // Correzione brani
    /** Cambia da sola la sorgente dei brani con la durata fuori misura (altro brano, videoclip più lungo). */
    var autoFix by bool("auto_fix", false)
    /** Gli artisti scelti prima dell'aggiornamento sono già stati copiati in Libreria › Salvati (una volta sola). */
    var favArtistsSynced by bool("fav_artists_synced", false)
    /** Quando la coda sta per finire, accoda altri brani simili dalla radio di YouTube Music. */
    var infiniteRadio by bool("infinite_radio", true)
    /** Nasconde i brani più lunghi di questi minuti (0 = nessun limite). */
    var maxTrackMin by int("max_track_min", 0)
    init { TrackFilter.minutes = { maxTrackMin } }

    // Playlist importate
    /** Controlla ogni tanto se le playlist importate sono cambiate sul servizio di origine. */
    var importAutoRefresh by bool("import_auto_refresh", false)
    /** Ogni quante ore (6, 12, 24, 48, 168). */
    var importRefreshHours by int("import_refresh_hours", 24)
    var importWifiOnly by bool("import_wifi_only", true)
    /** Avvisa con una notifica quando un controllo periodico cambia una playlist. */
    var importNotify by bool("import_notify", true)

    /** Cartella (albero SAF) dove Sonara salva i brani scaricati. */
    var downloadDir by string("download_dir", "")

    // Riproduzione
    var shuffle by bool("shuffle", false)

    /** 0 = no, 1 = tutto, 2 = brano singolo */
    var repeatMode by int("repeat", 0)
    /** Uscita adattiva: bit e kHz scelti in base al DAC o alle casse collegate */
    var adaptiveOutput by bool("adaptive_output", true)
    /** Uscita USB esclusiva: il PCM va dritto al DAC con il driver USB, senza mixer di Android. */
    var usbExclusive by bool("usb_exclusive", false)
    /** Uscita diretta sulle uscite del telefono (AudioTrack DIRECT o AAudio esclusiva). */
    var directOutput by bool("direct_output", false)
    /** Bit-perfect: niente DSP, niente ricampionamento, niente volume software (al 100%). */
    var bitPerfect by bool("bit_perfect", false)
    var volume by float("volume", 1f)

    // Info extra nel lettore, sotto il chip della qualità (tutte spente di default)
    var infoQuality by bool("info_quality", false)
    var infoBitrate by bool("info_bitrate", false)
    var infoChannels by bool("info_channels", false)
    var infoOutput by bool("info_output", false)
    var infoLevel by bool("info_level", false)
    var infoSource by bool("info_source", false)
    var infoPath by bool("info_path", false)
    var infoMore by bool("info_more", false)

    /** Scrive subito le preferenze su disco (invece che in differita). */
    fun flush() { sp.edit().commit() }

    /** Riporta le preferenze ai valori di partenza. Restano cartelle, benvenuto, paese e stato del lettore (volume, mescola, ripeti), l'equalizzatore e i suoi preset. */
    fun resetPreferences() {
        val keep = setOf("download_dir", "onboarding_done", "region", "volume", "shuffle", "repeat")
        PrefRegistry.all.values.filter { it.key !in keep }.forEach { it.reset() }
    }

    // Debug
    var verboseLog by bool("verbose_log", false)

    // Equalizzatore
    private var dspState by mutableStateOf(
        DspSettings.fromJson(sp.getString("dsp", null) ?: sp.getString("eq", null))
    )

    var onDspChanged: ((DspSettings) -> Unit)? = null

    /** Un equalizzatore per ogni uscita audio (vedi [com.marco.mlplayer.audio.DeviceEqSwitcher]). */
    val eqProfiles = DeviceEqProfiles(
        { sp.getString(it, null) },
        { k, v -> sp.edit().putString(k, v).apply() },
    )

    /** Applica l'equalizzatore indicato da [eqProfiles] (null = resta quello che c'è). */
    fun applyDsp(v: DspSettings?) {
        if (v != null && v != dspState) {
            closeHistory { eqHistory.clear() }
            dsp = v
        }
    }

    // Annulla, Ripeti e confronto A/B (valgono finché l'app è aperta)
    private val eqHistory = EqHistory()
    /** Sale a ogni modifica della storia, così i pulsanti si aggiornano. */
    private var historyTick by mutableIntStateOf(0)

    val canUndoDsp: Boolean get() { historyTick; return eqHistory.canUndo }
    val canRedoDsp: Boolean get() { historyTick; return eqHistory.canRedo }
    /** Lato del confronto che suona (0 = A, 1 = B) e l'equalizzatore dell'altro lato (null = confronto chiuso). */
    val compareSide: Int get() { historyTick; return eqHistory.side }
    val compareOther: DspSettings? get() { historyTick; return eqHistory.other }

    /** Correzione in dB del lato che suona, per confrontare a pari volume (0 fuori dal confronto). */
    var compareTrimDb by mutableFloatStateOf(0f)
        private set
    var onCompareTrimChanged: ((Float) -> Unit)? = null

    fun setCompareTrim(db: Float) {
        if (db == compareTrimDb) return
        compareTrimDb = db
        onCompareTrimChanged?.invoke(db)
    }

    fun undoDsp() { eqHistory.undo(dspState)?.let { dsp = it }; historyTick++ }
    fun redoDsp() { eqHistory.redo(dspState)?.let { dsp = it }; historyTick++ }
    fun startCompare() { eqHistory.startCompare(dspState); historyTick++ }
    /** Fa sentire l'altro lato; [trimDb] è la sua correzione di volume. */
    fun flipCompare(trimDb: Float) {
        val v = eqHistory.flip(dspState) ?: return
        historyTick++
        setCompareTrim(trimDb)
        dsp = v
    }
    /** Chiude il confronto e tiene il lato che suona. */
    fun stopCompare() {
        if (eqHistory.comparing) closeHistory { eqHistory.stopCompare() }
    }

    private fun closeHistory(block: () -> Unit) {
        block()
        historyTick++
        setCompareTrim(0f)
    }

    var dsp: DspSettings
        get() = dspState
        set(v) {
            dspState = v
            sp.edit().putString("dsp", v.toJson().toString()).apply()
            eqProfiles.remember(v)
            onDspChanged?.invoke(v)
        }

    fun updateDsp(block: (DspSettings) -> DspSettings) {
        val before = dspState
        dsp = block(before)
        eqHistory.record(before, dspState)
        historyTick++
    }

    // Preset utente (solo la parte equalizzatore)
    private var presetsRaw by string("eq_user_presets", "[]")

    val userPresets: List<UserPreset>
        get() = try {
            val a = JSONArray(presetsRaw)
            (0 until a.length()).mapNotNull { i ->
                val o = a.getJSONObject(i)
                val p = o.optJSONObject("part")
                val part = p?.let { EqPart.fromJson(it) }
                    ?: p?.let { old -> legacyPart(old) }  // preset della versione 2 (15 bande)
                    ?: o.optString("cfg", "").takeIf { it.isNotEmpty() }?.let { DspSettings.fromJson(it).eqPart() }  // versione 1
                part?.let { UserPreset(o.getString("name"), it) }
            }
        } catch (_: Exception) {
            emptyList()
        }

    private fun legacyPart(o: JSONObject): EqPart? {
        val ga = o.optJSONArray("graphic") ?: return null
        val f = DspSettings.freqsFor(15)
        return EqPart(f, List(15) { ga.optDouble(it, 0.0).toFloat() }, o.optDouble("pre", 0.0).toFloat())
    }

    /** Salva (o sostituisce, se il nome esiste già) un preset. */
    fun saveUserPreset(name: String, part: EqPart) {
        val n = name.trim().take(24)
        if (n.isEmpty()) return
        writePresets(userPresets.filter { !it.name.equals(n, ignoreCase = true) } + UserPreset(n, part))
    }

    fun deleteUserPreset(name: String) {
        writePresets(userPresets.filter { it.name != name })
    }

    private fun writePresets(list: List<UserPreset>) {
        val a = JSONArray()
        for (p in list) a.put(JSONObject().put("name", p.name).put("part", p.part.toJson()))
        presetsRaw = a.toString()
    }

}

private val NOT_PORTABLE = setOf("download_dir", "onboarding_done")

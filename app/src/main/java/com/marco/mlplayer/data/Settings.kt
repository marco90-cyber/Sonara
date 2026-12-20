package com.marco.mlplayer.data

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.marco.mlplayer.audio.DspSettings
import com.marco.mlplayer.audio.EqPart
import org.json.JSONArray
import org.json.JSONObject
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Una preferenza che si può riportare al valore di partenza. */
interface Resettable {
    val key: String
    fun reset()
}

/** Tutte le preferenze create da [Settings], per chiave: serve al ripristino. */
internal object PrefRegistry {
    val all = LinkedHashMap<String, Resettable>()
}

/** Preferenze osservabili da Compose e salvate su disco. */
class BoolPref(private val sp: SharedPreferences, override val key: String, private val def: Boolean) :
    ReadWriteProperty<Any?, Boolean>, Resettable {
    init { PrefRegistry.all[key] = this }
    private var value by mutableStateOf(sp.getBoolean(key, def))
    override fun getValue(thisRef: Any?, property: KProperty<*>): Boolean = value
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) {
        this.value = value
        sp.edit().putBoolean(key, value).apply()
    }
    override fun reset() {
        this.value = def
        sp.edit().remove(key).apply()
    }
}

class IntPref(private val sp: SharedPreferences, override val key: String, private val def: Int) :
    ReadWriteProperty<Any?, Int>, Resettable {
    init { PrefRegistry.all[key] = this }
    private var value by mutableStateOf(sp.getInt(key, def))
    override fun getValue(thisRef: Any?, property: KProperty<*>): Int = value
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) {
        this.value = value
        sp.edit().putInt(key, value).apply()
    }
    override fun reset() {
        this.value = def
        sp.edit().remove(key).apply()
    }
}

class FloatPref(private val sp: SharedPreferences, override val key: String, private val def: Float) :
    ReadWriteProperty<Any?, Float>, Resettable {
    init { PrefRegistry.all[key] = this }
    private var value by mutableStateOf(sp.getFloat(key, def))
    override fun getValue(thisRef: Any?, property: KProperty<*>): Float = value
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) {
        this.value = value
        sp.edit().putFloat(key, value).apply()
    }
    override fun reset() {
        this.value = def
        sp.edit().remove(key).apply()
    }
}

class StringPref(private val sp: SharedPreferences, override val key: String, private val def: String) :
    ReadWriteProperty<Any?, String>, Resettable {
    init { PrefRegistry.all[key] = this }
    private var value by mutableStateOf(sp.getString(key, def) ?: def)
    override fun getValue(thisRef: Any?, property: KProperty<*>): String = value
    override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) {
        this.value = value
        sp.edit().putString(key, value).apply()
    }
    override fun reset() {
        this.value = def
        sp.edit().remove(key).apply()
    }
}

/** Preset dell'equalizzatore salvato dall'utente (configurazione completa). */
data class UserPreset(val name: String, val part: EqPart)

class Settings(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("mlplayer_settings", Context.MODE_PRIVATE)

    /** Le impostazioni da portare su un altro telefono (senza cartelle e percorsi, che lì non esistono). */
    fun exportPrefs(): org.json.JSONObject = org.json.JSONObject().also { o ->
        for ((k, v) in sp.all) if (k !in NOT_PORTABLE && v != null) o.put(k, v)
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
    var coverColors by BoolPref(sp, "cover_colors", true)
    /** VU meter nel lettore. */
    var showVu by BoolPref(sp, "show_vu", false)
    /** Cursore del volume dell'app nel lettore (spento di default). */
    var showVolume by BoolPref(sp, "show_volume", false)
    /** Lancette dei VU: 0 = morbide (300 ms), 1 = rapide (120 ms) */
    var vuSpeed by IntPref(sp, "vu_speed", 0)
    /** Riferimento dei VU: livello RMS in dBFS che vale 0 VU (-20/-18/-14/-12), 0 = scala in dBFS di picco. */
    var vuRef by IntPref(sp, "vu_ref", 0)

    /** Curva dell'equalizzatore fissata in alto: scorrendo diventa una striscia compatta. */
    var curvePinned by BoolPref(sp, "curve_pinned", true)
    var coverInMenu by BoolPref(sp, "cover_in_menu", true)
    var keepScreenOn by BoolPref(sp, "keep_screen_on", false)

    /** Sensibilità dell'analizzatore (offset di visualizzazione in dB, -24..+24) */
    var analyzerSens by IntPref(sp, "analyzer_sens", 0)

    /** AutoMix: i brani si sovrappongono, a ritmo quando i tempi sono vicini. */
    var autoMix by BoolPref(sp, "automix", false)
    /** Durata del passaggio di AutoMix in secondi: 11 = automatica, 12..30 fissa. */
    var autoMixSeconds by IntPref(sp, "automix_seconds", 11)
    /** Scambio dei bassi a tempo durante il passaggio. */
    var autoMixBassSwap by BoolPref(sp, "automix_bass_swap", true)
    /** Modalità DJ di AutoMix: passaggi di 64/32/16 battute, BPM fino al 20%, tonalità ignorata. */
    var autoMixDj by BoolPref(sp, "automix_dj", false)

    // Testi
    /** Animazione del testo: 0 = classico, 1 = Flow, 2 = Halo, 3 = Letter Motion. */
    var lyricsStyle by IntPref(sp, "lyrics_style", 0)
    /** Dissolvenza quando cambi brano a mano: il brano che esce si ovatta, quello che entra si apre dagli alti. */
    var skipFade by BoolPref(sp, "skip_fade", true)
    /** Durata totale in millisecondi: metà per uscire, metà per entrare. */
    var skipFadeMs by IntPref(sp, "skip_fade_ms", 1500)
    /** Dimensione del testo nella pagina Testo (0,7 .. 1,6). */
    var lyricsScale by FloatPref(sp, "lyrics_scale", 1f)
    var lyricsTranslate by BoolPref(sp, "lyrics_translate", false)
    var lyricsRomanize by BoolPref(sp, "lyrics_romanize", false)
    /** Nel lettore il testo si apre sopra la copertina (invece che in una pagina a parte). */
    var lyricsOnCover by BoolPref(sp, "lyrics_on_cover", false)
    /** Salva i testi trovati anche dentro i file (tag LYRICS). */
    var lyricsSaveToFile by BoolPref(sp, "lyrics_save_file", true)
    /** Modello Whisper per generare i testi: 0 = Base, 1 = Small. */
    var whisperModel by IntPref(sp, "whisper_model", 0)
    /** Lingua del testo da generare: "auto" = la riconosce dal brano e poi la fissa; altrimenti il codice ("it", "en"…). */
    var whisperLang by StringPref(sp, "whisper_lang", "auto")

    // Tatto
    var hapticScreen by BoolPref(sp, "haptic_screen", true)

    /** 0 = leggera, 1 = media, 2 = forte */
    var hapticStrength by IntPref(sp, "haptic_strength", 1)

    // Libreria
    var scanOnStart by BoolPref(sp, "scan_on_start", true)
    private var foldersRaw by StringPref(sp, "folders", "")

    val folders: List<String>
        get() = foldersRaw.split('\n').filter { it.isNotBlank() }

    fun addFolder(uri: String) {
        if (uri !in folders) foldersRaw = (folders + uri).joinToString("\n")
    }

    fun removeFolder(uri: String) {
        foldersRaw = folders.filter { it != uri }.joinToString("\n")
    }

    // Streaming
    /** Qualità dell'audio in streaming con il Wi-Fi: 0 = massima, 1 = alta (fino a 160 kbps), 2 = risparmio. */
    var qualityWifi by IntPref(sp, "quality_wifi", 0)
    /** Come sopra, con i dati mobili (o qualunque rete a consumo). */
    var qualityMobile by IntPref(sp, "quality_mobile", 0)
    /** Dimensione della cache audio in MB (0 = spenta); vale dal prossimo avvio. */
    var cacheMb by IntPref(sp, "cache_mb", 500)

    // Consigliati e benvenuto
    /** Paese dei consigliati di YouTube Music (codice ISO); vuoto = automatico, quello in cui ci si trova. */
    var region by StringPref(sp, "region", "")
    /** Generi preferiti (id separati da virgola): aiutano la Home personalizzata. */
    var favGenres by StringPref(sp, "fav_genres", "")
    /** Artisti scartati dalle proposte (id separati da virgola): non vengono più riproposti. */
    var dismissedArtists by StringPref(sp, "dismissed_artists", "")
    /** Artisti preferiti (elenco JSON): la Home li mette in primo piano. */
    var favArtists by StringPref(sp, "fav_artists", "")
    /** La schermata di benvenuto è già stata vista (o saltata). */
    var onboardingDone by BoolPref(sp, "onboarding_done", false)

    // Correzione brani
    /** Cambia da sola la sorgente dei brani con la durata fuori misura (altro brano, videoclip più lungo). */
    var autoFix by BoolPref(sp, "auto_fix", false)
    /** Gli artisti scelti prima dell'aggiornamento sono già stati copiati in Libreria › Salvati (una volta sola). */
    var favArtistsSynced by BoolPref(sp, "fav_artists_synced", false)
    /** Quando la coda sta per finire, accoda altri brani simili dalla radio di YouTube Music. */
    var infiniteRadio by BoolPref(sp, "infinite_radio", true)
    /** Nasconde i brani più lunghi di questi minuti (0 = nessun limite). */
    var maxTrackMin by IntPref(sp, "max_track_min", 0)
    init { com.marco.mlplayer.yt.TrackFilter.minutes = { maxTrackMin } }

    // Playlist importate
    /** Controlla ogni tanto se le playlist importate sono cambiate sul servizio di origine. */
    var importAutoRefresh by BoolPref(sp, "import_auto_refresh", false)
    /** Ogni quante ore (6, 12, 24, 48, 168). */
    var importRefreshHours by IntPref(sp, "import_refresh_hours", 24)
    var importWifiOnly by BoolPref(sp, "import_wifi_only", true)
    /** Avvisa con una notifica quando un controllo periodico cambia una playlist. */
    var importNotify by BoolPref(sp, "import_notify", true)

    /** Cartella (albero SAF) dove Sonara salva i brani scaricati. */
    var downloadDir by StringPref(sp, "download_dir", "")

    // Riproduzione
    var shuffle by BoolPref(sp, "shuffle", false)

    /** 0 = no, 1 = tutto, 2 = brano singolo */
    var repeatMode by IntPref(sp, "repeat", 0)
    /** Uscita adattiva: bit e kHz scelti in base al DAC o alle casse collegate */
    var adaptiveOutput by BoolPref(sp, "adaptive_output", true)
    /** Uscita USB esclusiva: il PCM va dritto al DAC con il driver USB, senza mixer di Android. */
    var usbExclusive by BoolPref(sp, "usb_exclusive", false)
    /** Uscita diretta sulle uscite del telefono (AudioTrack DIRECT o AAudio esclusiva). */
    var directOutput by BoolPref(sp, "direct_output", false)
    /** Bit-perfect: niente DSP, niente ricampionamento, niente volume software (al 100%). */
    var bitPerfect by BoolPref(sp, "bit_perfect", false)
    var volume by FloatPref(sp, "volume", 1f)

    // Analizzatore
    var meterRef by IntPref(sp, "meter_ref", -12)

    /** Controlla se c'è una versione nuova ogni volta che si apre l'app. */
    var updateCheckOnStart by BoolPref(sp, "update_check_on_start", true)

    // Info extra nel lettore, sotto il chip della qualità (tutte spente di default)
    var infoQuality by BoolPref(sp, "info_quality", false)
    var infoBitrate by BoolPref(sp, "info_bitrate", false)
    var infoChannels by BoolPref(sp, "info_channels", false)
    var infoOutput by BoolPref(sp, "info_output", false)
    var infoLevel by BoolPref(sp, "info_level", false)
    var infoSource by BoolPref(sp, "info_source", false)
    var infoPath by BoolPref(sp, "info_path", false)
    var infoMore by BoolPref(sp, "info_more", false)

    /** Scrive subito le preferenze su disco (invece che in differita). */
    fun flush() { sp.edit().commit() }

    /** Riporta le preferenze ai valori di partenza. Restano cartelle, benvenuto, paese e stato del lettore (volume, mescola, ripeti), l'equalizzatore e i suoi preset. */
    fun resetPreferences() {
        val keep = setOf("download_dir", "folders", "onboarding_done", "region", "volume", "shuffle", "repeat")
        PrefRegistry.all.values.filter { it.key !in keep }.forEach { it.reset() }
    }

    // Debug
    var verboseLog by BoolPref(sp, "verbose_log", false)

    // Equalizzatore
    /** Loudness misurata dei brani senza tag ReplayGain. */
    val loudnessCache = com.marco.mlplayer.audio.LoudnessCache(sp)

    private var dspState by mutableStateOf(
        DspSettings.fromJson(sp.getString("dsp", null) ?: sp.getString("eq", null))
    )

    var onDspChanged: ((DspSettings) -> Unit)? = null

    /** Un equalizzatore per ogni uscita audio (vedi [com.marco.mlplayer.audio.DeviceEqSwitcher]). */
    val eqProfiles = com.marco.mlplayer.audio.DeviceEqProfiles(
        { sp.getString(it, null) },
        { k, v -> sp.edit().putString(k, v).apply() },
    )

    /** Applica l'equalizzatore indicato da [eqProfiles] (null = resta quello che c'è). */
    fun applyDsp(v: DspSettings?) {
        if (v != null && v != dspState) dsp = v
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
        dsp = block(dspState)
    }

    // Preset utente (solo la parte equalizzatore)
    private var presetsRaw by StringPref(sp, "eq_user_presets", "[]")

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

private val NOT_PORTABLE = setOf("folders", "download_dir", "onboarding_done")

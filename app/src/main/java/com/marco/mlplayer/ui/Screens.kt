package com.marco.mlplayer.ui

import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import com.marco.mlplayer.AppUpdate
import com.marco.mlplayer.AppUpdateStatus
import com.marco.mlplayer.BuildConfig
import com.marco.mlplayer.util.AppLog

// ---------------------------------------------------------------- utilità

private fun toggleItem(label: String, value: Boolean, sub: String? = null, onChange: (Boolean) -> Unit) =
    MenuItem(label, sub = sub, toggle = value) { onChange(!value) }

private fun info(label: String, value: String) = MenuItem(label, sub = value)

fun folderName(uriStr: String): String = try {
    val id = DocumentsContract.getTreeDocumentId(Uri.parse(uriStr))
    val volume = id.substringBefore(':')
    val path = id.substringAfter(':', "")
    val prefix = if (volume == "primary") "" else "[$volume] "
    prefix + path.ifBlank { "Memoria interna" }
} catch (_: Throwable) {
    uriStr
}

fun AppEnv.updateScreen(): MenuScreen = MenuScreen("Aggiornamenti") {
    val u = AppUpdateStatus
    val r = u.release
    buildList {
        add(MenuItem("Cerca aggiornamenti", sub = u.text, dimmed = u.checking) { AppUpdate.check(app) })
        add(info("Versione installata", "${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})"))
        if (r != null) {
            add(info("Ultima su GitHub", "${r.name} (build ${r.code})"))
            add(MenuItem("Scarica e installa", sub = "Download con pausa e ripresa", chevron = true) {
                AppUpdate.open(app)
            })
        }
        add(MenuItem("Pagina della release", chevron = true) {
            actions?.openUrl(r?.pageUrl?.takeIf { it.isNotBlank() } ?: AppUpdate.RELEASES_PAGE)
        })
    }
}

fun AppEnv.playbackScreen(): MenuScreen = MenuScreen("Riproduzione") {
    val repeatLabels = listOf("No", "Tutto", "Brano")
    listOfNotNull(
        toggleItem("Mescola", engine.shuffleOn) { engine.toggleShuffle() },
        MenuItem("Ripeti", value = repeatLabels[engine.repeatMode.coerceIn(0, 2)]) { engine.cycleRepeat() },
        toggleItem(
            "Uscita adattiva", settings.adaptiveOutput,
            sub = "Bit e kHz si adattano a DAC o casse · dal prossimo brano"
        ) { engine.setAdaptiveOutput(it) },
        toggleItem(
            "Uscita diretta", settings.directOutput,
            sub = "Senza DAC USB: AudioTrack 24 bit alla frequenza del brano su uscita DIRECT, o AAudio esclusiva · il ricampionamento resta a soxr · dal prossimo brano"
        ) { engine.outputs.setDirectOutput(it) },
        toggleItem(
            "AutoMix", settings.autoMix,
            sub = "I brani si sovrappongono, a ritmo se i tempi sono vicini · attivandolo si spengono Uscita diretta, USB esclusiva, bit-perfect e ripetizione del brano, e viceversa"
        ) { engine.setAutoMix(it) },
        if (settings.autoMix) toggleItem(
            "Modalità DJ", settings.autoMixDj,
            sub = "Passaggi a tempo di 64, 32 o 16 battute come nelle Extended Mix, BPM adattati fino al 20%, tonalità ignorata · usa più dati"
        ) { settings.autoMixDj = it } else null,
        if (settings.autoMix && settings.autoMixDj) toggleItem(
            "Effetti nei passaggi", settings.autoMixFx,
            sub = "Eco, freno e stacco a tempo quando i due brani non si possono sovrapporre a lungo · spento, si usano solo miscela, filtro e dissolvenza"
        ) { settings.autoMixFx = it } else null,
        if (settings.autoMix) MenuItem(
            "Durata del passaggio",
            sub = if (settings.autoMixDj) "In modalità DJ vale solo per le dissolvenze senza ritmo" else null,
            value = autoMixDurationLabel(settings.autoMixSeconds),
        ) { autoMixDurationDialog = true } else null,
        if (settings.autoMix) toggleItem(
            "Scambio dei bassi", settings.autoMixBassSwap,
            sub = "Passa i bassi da un brano all'altro sul tempo, così le due linee di basso non si sommano"
        ) { settings.autoMixBassSwap = it } else null,
        toggleItem(
            "Dissolvenza al cambio brano", settings.skipFade,
            sub = "Quando passi a un altro brano a mano, quello che suona cala piano invece di fermarsi di botto"
        ) { settings.skipFade = it },
        if (settings.skipFade) MenuItem(
            "Durata della dissolvenza",
            value = if (settings.skipFadeSec <= 0) "Nessuna" else "${settings.skipFadeSec} s",
        ) { skipFadeDialog = true } else null,
        toggleItem(
            "Radio infinita", settings.infiniteRadio,
            sub = "Quando la coda sta finendo, accoda brani simili da YouTube Music (non con Casuale o Ripeti)"
        ) { settings.infiniteRadio = it },
        MenuItem(
            "Nascondi brani lunghi",
            value = settings.maxTrackMin.let { if (it <= 0) "Nessun limite" else "oltre $it min" },
        ) {
            val opts = listOf(0, 5, 10, 15, 20, 30)
            val i = opts.indexOf(settings.maxTrackMin)
            settings.maxTrackMin = opts[(i + 1) % opts.size]
        },
        MenuItem("Equalizzatore", chevron = true) { tab = Tab.Eq },
    )
}

fun AppEnv.debugScreen(): MenuScreen = MenuScreen("Debug") {
    listOf(
        MenuItem("Visualizza log", value = "${AppLog.snapshot().size}", chevron = true) { overlay = Overlay.Log },
        MenuItem("Esporta log") { actions?.shareLog() },
        MenuItem("Cancella log") { AppLog.clear() },
        toggleItem("Log dettagliato", settings.verboseLog) {
            settings.verboseLog = it
            AppLog.verbose = it
            AppLog.i("Debug", "Log dettagliato ${if (it) "attivato" else "disattivato"}")
        },
        MenuItem("Informazioni audio", chevron = true) { settingsNav.push(audioInfoScreen()) },
        MenuItem("Prova vibrazione") { feedback.test() },
    )
}

fun AppEnv.audioInfoScreen(): MenuScreen = MenuScreen("Info audio") {
    val t = engine.currentTrack
    if (t == null) {
        listOf(MenuItem("Nessun brano in riproduzione", dimmed = true))
    } else {
        listOf(
            info("Brano", t.title),
            info("Formato", engine.audioInfo.ifBlank { "Sconosciuto" }),
            info("Hi-Res", if (engine.hiResNow) "Sì" else "No"),
            info("Uscita", if (settings.adaptiveOutput) "Adattiva" else "Standard"),
            info("Equalizzatore", if (settings.dsp.master && settings.dsp.eq) "${settings.dsp.eqLabel()} attivo" else "Spento"),
            info("File", t.uri),
        )
    }
}

fun AppEnv.aboutScreen(): MenuScreen = MenuScreen("Informazioni") {
    listOf(
        info("Sonara", "Client YouTube Music con audio Hi-Res in Material Design 3"),
        info("Versione", BuildConfig.VERSION_NAME),
        info("Build", "${BuildConfig.VERSION_CODE}"),
        info("Sviluppatore", "Marco"),
        info("Creata con", "Claude (Anthropic)"),
        MenuItem("Repository", sub = BuildConfig.REPO_URL, chevron = true) {
            actions?.openUrl(BuildConfig.REPO_URL)
        },
        info("Dispositivo", "${Build.MANUFACTURER} ${Build.MODEL}"),
        info("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"),
        info("Licenza", "GPL-3.0 o successiva"),
        info("Componenti", "AndroidX Media3, Jetpack Compose, Oboe (Apache 2.0); libsoxr (LGPL); FFmpeg decoder Jellyfin (GPL-3.0)"),
        info("AutoEQ", "Profili delle cuffie di AutoEQ, Jaakko Pasanen (MIT)"),
        info("MLTheme", "Tema Material You condiviso delle MLapps"),
        info("Testi", "LRCLIB, BetterLyrics (Apple Music, QQ Music), Kugou, Unison, Lyrics.ovh; fonti e formati ripresi da LastWave (GPL-3.0)"),
        info("Testi con AI", "whisper.cpp (MIT, ggml-org) con i modelli Whisper di OpenAI (MIT)"),
        info("Tag e copertine", "jaudiotagger (LGPL-2.1); copertine da iTunes, Deezer, Cover Art Archive; Coil (Apache 2.0)"),
        info("Da LastWave", "Uscite USB esclusiva, diretta e AAudio, bit-perfect, percorso del segnale (GPL-3.0); driver USB decent-player (MIT)"),
    )
}

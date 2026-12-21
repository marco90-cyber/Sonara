package com.marco.mlplayer.audio

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import com.marco.mlplayer.automix.PlayableTrack
import com.marco.mlplayer.automix.analysis.AcousticSignatureExtractor
import com.marco.mlplayer.automix.analysis.AnalysisInput
import com.marco.mlplayer.automix.analysis.VocalSpan
import com.marco.mlplayer.automix.api.AutoMixPreferences
import com.marco.mlplayer.automix.engine.DualDeckTransportCoordinator
import com.marco.mlplayer.lyrics.LyricsProvider
import com.marco.mlplayer.lyrics.LyricsQuery
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.marco.mlplayer.connect.Connect
import com.marco.mlplayer.yt.Yt
import kotlinx.coroutines.launch
import com.marco.mlplayer.yt.YtDataSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.marco.mlplayer.data.Library
import com.marco.mlplayer.data.Settings
import com.marco.mlplayer.data.Track
import com.marco.mlplayer.util.AppLog

/**
 * Motore audio condiviso da interfaccia e servizio in background.
 * ExoPlayer + equalizzatore DSP + uscita Hi-Res (float a 32 bit).
 */
class AudioEngine(
    private val app: Application,
    private val settings: Settings,
    private val library: Library,
) {
    val analyzer = Analyzer()
    /** Un lettore completo: AutoMix ne usa due e li scambia a metà passaggio. */
    private class Deck(
        val player: ExoPlayer,
        val processor: EqAudioProcessor,
        val sink: ProcessingAudioSink,
        val controls: FadingPlayer,
    )

    private lateinit var active: Deck
    private var standby: Deck? = null
    /** Il deck che sta sfumando dopo il passaggio di consegne. */
    private var fading: Deck? = null

    val eqProcessor: EqAudioProcessor get() = active.processor

    val outputMonitor = OutputMonitor(app)

    /** Uscite dirette (USB esclusiva, AudioTrack DIRECT, AAudio) e percorso del segnale. */
    val outputs = com.marco.mlplayer.audio.direct.DirectOutputs(app, settings)

    val player: ExoPlayer get() = active.player

    /** Cambia equalizzatore insieme all'uscita audio. */
    lateinit var eqSwitcher: DeviceEqSwitcher
        private set

    /** Player con le dissolvenze: lo usano i comandi dell'app e la sessione multimediale. */
    val controls: FadingPlayer get() = active.controls

    /** La sessione multimediale si sposta sul nuovo player quando AutoMix li scambia. */
    var onControlsChanged: ((Player) -> Unit)? = null

    private val playerListeners = ArrayList<Player.Listener>()

    private fun listen(l: Player.Listener) {
        playerListeners.add(l)
        player.addListener(l)
    }

    var currentTrack by mutableStateOf<Track?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    var hiResNow by mutableStateOf(false)
        private set
    var audioInfo by mutableStateOf("")
        private set
    var queueIndex by mutableIntStateOf(0)
        private set
    var queueSize by mutableIntStateOf(0)
        private set
    var shuffleOn by mutableStateOf(settings.shuffle)
        private set
    var repeatMode by mutableIntStateOf(settings.repeatMode)
        private set
    var volume by mutableStateOf(settings.volume)
        private set

    /** Formato realmente aperto verso Android (AudioTrack), dichiarato da Media3. Vuoto = nessun dato. */
    var trackSampleRate by mutableIntStateOf(0)
        private set
    var trackEncoding by mutableStateOf("")
        private set
    var trackOffload by mutableStateOf(false)
        private set

    fun setAdaptiveOutput(on: Boolean) {
        settings.adaptiveOutput = on
    }

    /** AutoMix e le uscite dirette (o la ripetizione del brano) si escludono: accenderlo le spegne. */
    fun setAutoMix(on: Boolean) {
        if (on) {
            if (settings.directOutput) outputs.setDirectOutput(false)
            if (settings.usbExclusive) { settings.usbExclusive = false; outputs.usb.setWanted(false) }
            if (settings.bitPerfect) { settings.bitPerfect = false; outputs.usbBitPerfect.setEnabled(false) }
            if (player.repeatMode == Player.REPEAT_MODE_ONE) player.repeatMode = Player.REPEAT_MODE_OFF
        }
        settings.autoMix = on
        syncAutoMix()
    }

    private var queue: List<Track> = emptyList()

    // ------------------------------------------------------------------ deck

    private fun createDeck(primary: Boolean): Deck {
        val processor = EqAudioProcessor(analyzer)
        processor.metering = primary
        processor.setSettings(settings.dsp)
        lateinit var sink: ProcessingAudioSink
        val factory = object : DefaultRenderersFactory(app) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                val inner = DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    // con l'uscita float il cambio di tempo di AutoMix passa dall'AudioTrack
                    .setEnableAudioTrackPlaybackParams(true)
                    .build()
                // Il DSP gira prima del sink: il sink di Media3 salta i processori per il PCM 24/32 bit.
                return ProcessingAudioSink(inner, processor, outputMonitor, outputs, { settings.adaptiveOutput }) { settings.autoMix || settings.skipFade }
                    .also { sink = it }
            }
        }
        // FFmpeg (Jellyfin) solo per i formati che Android non sa decodificare (ALAC, APE, WavPack, DSD...)
        factory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val exo = ExoPlayer.Builder(app, factory)
            // i brani "yt:<id>" vengono risolti in un link audio solo all'apertura del flusso
            .setMediaSourceFactory(DefaultMediaSourceFactory(YtDataSource.factory(app, settings.cacheMb)))
            // il brano parte con 1 s di audio già pronto (di solito 2,5 s); il buffer può arrivare a 60 s
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(30_000, 60_000, 1_000, 3_000).build())
            // il focus audio e lo scollegamento delle cuffie li gestisce solo il deck attivo
            .setAudioAttributes(mediaAttributes, primary)
            .setHandleAudioBecomingNoisy(primary)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        exo.addAnalyticsListener(trackListener)
        // il brano successivo della coda si scarica già nei primi secondi: il cambio a mano parte subito
        if (primary) exo.preloadConfiguration = ExoPlayer.PreloadConfiguration(4_000_000L)
        val fader = FadingPlayer(exo, { settings.dsp.fades }) { settings.volume }
        if (primary) fader.refreshVolume() else exo.volume = 0f
        fader.onUserSeek = { endMix() }
        fader.crossSkip = { index, startMs -> crossSkip(index, startMs) }
        // dissolvenza al cambio brano a mano: esce con un filtro verso i bassi, entra aprendosi dagli alti
        fader.skipFadeMs = { if (settings.skipFade) settings.skipFadeMs else 0 }
        var skipLive: com.marco.mlplayer.automix.engine.LiveAutomation? = null
        fader.skipFilterStart = { outgoing ->
            skipLive?.level = 1f
            skipLive = null
            if (sink.tapsAvailable) {
                val live = com.marco.mlplayer.automix.engine.LiveAutomation(if (outgoing) OPEN_LIVE else 0f)
                skipLive = live
                // risonanza alta come nei passaggi corti di AutoMix; l'uscita ovatta, l'ingresso parte sottile
                val filter = if (outgoing) com.marco.mlplayer.automix.engine.DjFilter(highPass = false, targetHz = 450.0, q = 3.6)
                else com.marco.mlplayer.automix.engine.DjFilter(highPass = true, targetHz = 2400.0, q = 3.6)
                sink.autoMixTaps.eq.schedule(null, null, sweep = live, filter = filter)
            }
        }
        fader.skipFilterLevel = { skipLive?.level = it.coerceIn(0f, OPEN_LIVE) }
        fader.skipFilterOff = {
            skipLive?.level = 1f
            skipLive = null
        }
        // il player costruisce il sink subito: serve per le prese di AutoMix
        return Deck(exo, processor, sink, fader)
    }

    private val mediaAttributes: AudioAttributes
        get() = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

    private val trackListener: AnalyticsListener by lazy {
        object : AnalyticsListener {
            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig,
            ) {
                trackSampleRate = audioTrackConfig.sampleRate
                trackEncoding = when (audioTrackConfig.encoding) {
                    C.ENCODING_PCM_16BIT -> "PCM 16 bit"
                    C.ENCODING_PCM_24BIT -> "PCM 24 bit"
                    C.ENCODING_PCM_32BIT -> "PCM 32 bit"
                    C.ENCODING_PCM_FLOAT -> "PCM float 32 bit"
                    else -> "codifica ${audioTrackConfig.encoding}"
                }
                trackOffload = audioTrackConfig.offload
                AppLog.i("Audio", "AudioTrack aperto: $trackSampleRate Hz, $trackEncoding, offload=$trackOffload")
            }
        }
    }


    // ------------------------------------------------------------------ cambio brano a mano con sovrapposizione

    private class Cross(val out: Deck, val inc: Deck, val total: Int) {
        var outLive: com.marco.mlplayer.automix.engine.LiveAutomation? = null
        var inLive: com.marco.mlplayer.automix.engine.LiveAutomation? = null
        var startedAt = 0L
        var step: Runnable? = null
        var poll: Runnable? = null
    }

    private var cross: Cross? = null

    /** Chiude subito ogni passaggio a mano e ogni passaggio di AutoMix. */
    private fun endMix() {
        finishCross()
        coordinator.endTransition()
    }

    /** Interrompe la sovrapposizione: se era già partita, il brano nuovo resta e quello vecchio si ferma. */
    private fun finishCross() {
        val c = cross ?: return
        cross = null
        c.poll?.let(mixHandler::removeCallbacks)
        c.step?.let(mixHandler::removeCallbacks)
        c.outLive?.level = 1f
        c.inLive?.level = 1f
        if (c.startedAt == 0L) {
            // il brano nuovo non aveva ancora cominciato: si scarta, il vecchio non si è mai fermato
            c.inc.player.run { volume = 0f; stop(); clearMediaItems() }
            c.inc.sink.autoMixTaps.eq.clear()
            return
        }
        fading?.player?.run { stop(); clearMediaItems() }
        fading?.sink?.autoMixTaps?.eq?.clear()
        fading = null
        active.sink.autoMixTaps.eq.clear()
        active.controls.refreshVolume()
        AppLog.i("Dissolvenza", "Sovrapposizione chiusa")
    }

    /**
     * Cambio brano a mano: il brano nuovo si prepara su un secondo deck mentre il vecchio continua a suonare,
     * poi i due si incrociano (uscente: filtro verso i bassi, entrante: si apre dagli alti).
     * False se non si può (uscita non float, durata 0...): allora vale la dissolvenza semplice.
     */
    private fun crossSkip(target: Int, startMs: Long): Boolean {
        val total = if (settings.skipFade) settings.skipFadeMs else 0
        val old = active
        val o = old.player
        if (total <= 0 || target !in 0 until o.mediaItemCount || !o.isPlaying || fading != null) return false
        if (!old.sink.tapsAvailable) {
            AppLog.i("Dissolvenza", "Sovrapposizione non possibile su questa uscita: dissolvenza semplice")
            return false
        }
        val deck = standby ?: createDeck(primary = false).also { standby = it }
        val s = deck.player
        val c = Cross(old, deck, total)
        cross = c
        s.volume = 0f
        s.playbackParameters = o.playbackParameters
        val items = (0 until o.mediaItemCount).map(o::getMediaItemAt)
        val start = startMs.coerceAtLeast(0L)
        val cued = start == 0L && s.mediaItemCount == items.size && s.currentMediaItemIndex == target &&
            s.currentMediaItem?.mediaId == items[target].mediaId && s.playbackState != Player.STATE_IDLE
        if (!cued) {
            s.setMediaItems(items, target, start)
            s.prepare()
        }
        // il passa-alto chiuso c'è prima che il brano suoni: non entra nulla di non filtrato
        c.inLive = com.marco.mlplayer.automix.engine.LiveAutomation(0f).also {
            deck.sink.autoMixTaps.eq.schedule(null, null, sweep = it, filter = com.marco.mlplayer.automix.engine.DjFilter(highPass = true, targetHz = 2400.0, q = 3.6))
        }
        s.playWhenReady = true
        val t0 = android.os.SystemClock.elapsedRealtime()
        AppLog.i("Dissolvenza", "Cambio brano a mano: preparo il brano $target sul secondo deck (precaricato=$cued)")
        val poll = object : Runnable {
            override fun run() {
                if (cross !== c) return
                val waited = android.os.SystemClock.elapsedRealtime() - t0
                when {
                    s.playbackState == Player.STATE_READY && s.isPlaying -> {
                        AppLog.i("Dissolvenza", "Brano nuovo pronto dopo $waited ms: inizio la sovrapposizione")
                        startCross(c)
                    }
                    waited > CROSS_TIMEOUT_MS || s.playerError != null -> {
                        AppLog.w("Dissolvenza", "Brano nuovo non pronto dopo $waited ms: cambio diretto")
                        finishCross()
                        o.seekTo(target, start)
                    }
                    else -> mixHandler.postDelayed(this, 20L)
                }
            }
        }
        c.poll = poll
        mixHandler.post(poll)
        return true
    }

    private fun startCross(c: Cross) {
        val outTaps = c.out.sink.autoMixTaps.eq
        c.outLive = com.marco.mlplayer.automix.engine.LiveAutomation(OPEN_LIVE).also {
            outTaps.schedule(null, null, sweep = it, filter = com.marco.mlplayer.automix.engine.DjFilter(highPass = false, targetHz = 450.0, q = 3.6))
        }
        // l'interfaccia segue subito il brano nuovo; il vecchio continua a sfumare come deck "fading"
        swapDecks(c.inc.player)
        c.startedAt = android.os.SystemClock.elapsedRealtime()
        val base = { settings.volume }
        val step = object : Runnable {
            override fun run() {
                if (cross !== c) return
                val p = ((android.os.SystemClock.elapsedRealtime() - c.startedAt).toFloat() / c.total).coerceIn(0f, 1f)
                val headroom = 1f - 0.15f * kotlin.math.sin(p * Math.PI.toFloat())
                c.out.player.volume = (kotlin.math.cos(p * Math.PI.toFloat() / 2f) * headroom * base()).coerceIn(0f, 1f)
                c.inc.player.volume = (kotlin.math.sin(p * Math.PI.toFloat() / 2f) * headroom * base()).coerceIn(0f, 1f)
                // i filtri si muovono prima del volume: il vecchio brano diventa bassi, il nuovo si apre
                c.outLive?.level = (OPEN_LIVE - p * 1.4f).coerceIn(0f, OPEN_LIVE)
                c.inLive?.level = (p * 1.4f).coerceIn(0f, 1f)
                if (p >= 1f) {
                    AppLog.i("Dissolvenza", "Sovrapposizione finita in ${c.total} ms")
                    finishCross()
                } else {
                    mixHandler.postDelayed(this, 16L)
                }
            }
        }
        c.step = step
        mixHandler.post(step)
    }

    // ------------------------------------------------------------------ AutoMix (motore di LastWave)

    private val autoMixPrefs = AutoMixPreferences()
    private val coordinator: DualDeckTransportCoordinator by lazy {
        DualDeckTransportCoordinator(autoMixPrefs, AcousticSignatureExtractor(app, ::vocalSpans)).also { c ->
            c.onPerformDeckSwap = { _, incoming -> swapDecks(incoming) }
            c.onTransitionComplete = {
                fading?.player?.run { stop(); clearMediaItems() }
                fading = null
            }
            c.analysisInput = { item ->
                item.localConfiguration?.uri?.let {
                    AnalysisInput(YtDataSource.factory(app, settings.cacheMb), DataSpec.Builder().setUri(it).build())
                }
            }
            c.deckSink = { exo -> listOfNotNull(active, standby, fading).firstOrNull { it.player === exo }?.sink?.takeIf { it.tapsAvailable }?.autoMixTaps }
        }
    }

    /** Situazione del passaggio, per l'etichetta e il popup del lettore. */
    val autoMixTelemetry get() = coordinator.telemetry

    val appContext: Context get() = app

    /** Brano della coda e sorgente con cui il popup di AutoMix ne disegna l'onda. */
    fun waveformSource(title: String, artist: String): Pair<MediaItem, androidx.media3.datasource.DataSource.Factory>? {
        val i = queue.indexOfFirst { it.title == title && it.artist == artist }
        if (i < 0 || i >= player.mediaItemCount) return null
        return player.getMediaItemAt(i) to YtDataSource.factory(app, settings.cacheMb)
    }

    private fun syncAutoMix() {
        autoMixPrefs.update(settings.autoMix, settings.autoMixSeconds, settings.autoMixBassSwap, settings.autoMixDj)
        mixHandler.removeCallbacks(mixTick)
        mixHandler.post(mixTick)
    }

    /** Le righe del testo sincronizzato: AutoMix evita di sovrapporre due voci. */
    private suspend fun vocalSpans(t: PlayableTrack, durationMs: Long): List<VocalSpan>? {
        val lyrics = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            LyricsProvider.Lrclib.fetch(LyricsQuery(t.title, t.artist, "", (durationMs / 1000).toInt(), sameDuration = true))
        } ?: return null
        if (!lyrics.synced) return null
        val lines = lyrics.lines.filter { it.text.isNotBlank() && it.start >= 0 }.sortedBy { it.start }
        return lines.mapIndexed { i, line ->
            val length = (line.end - line.start).takeIf { it > 0L }
                ?: lines.getOrNull(i + 1)?.let { (it.start - line.start).coerceIn(500L, 6_000L) }
                ?: 3_500L
            VocalSpan(line.start, line.start + length)
        }
    }

    private val mixHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val mixTick: Runnable = object : Runnable {
        override fun run() {
            val fine = mixStep()
            if (player.isPlaying || coordinator.isBlending) mixHandler.postDelayed(this, if (fine) 60L else 500L)
        }
    }

    /** Un giro di AutoMix: prepara il deck in attesa e passa la situazione al motore. True se serve un passo fitto. */
    private fun mixStep(): Boolean {
        autoMixPrefs.update(settings.autoMix, settings.autoMixSeconds, settings.autoMixBassSwap, settings.autoMixDj)
        coordinator.setBaseVolume(settings.volume)
        coordinator.updateHardwareBypassState(
            settings.directOutput || settings.usbExclusive || settings.bitPerfect || Connect.active != null || player.pauseAtEndOfMediaItems
        )
        if (!settings.autoMix) {
            if (!coordinator.isBlending && cross == null) standby?.player?.run { if (mediaItemCount > 0) { stop(); clearMediaItems() } }
            return false
        }
        val p = player
        val nextIndex = p.nextMediaItemIndex
        val nextItem = if (nextIndex != C.INDEX_UNSET && nextIndex < p.mediaItemCount) p.getMediaItemAt(nextIndex) else null
        val duration = p.duration.takeIf { it > 0L } ?: 0L
        val position = p.currentPosition.coerceAtLeast(0L)
        if (!coordinator.isBlending && nextItem != null && duration > 0 && position >= ARM_AFTER_MS && p.repeatMode != Player.REPEAT_MODE_ONE) {
            arm(nextIndex, nextItem)
        }
        val laterIndex = if (nextItem == null) C.INDEX_UNSET
            else p.currentTimeline.getNextWindowIndex(nextIndex, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
        val hasLater = laterIndex != C.INDEX_UNSET && laterIndex < p.mediaItemCount
        coordinator.onTick(
            DualDeckTransportCoordinator.Tick(
                primary = p,
                standby = standby?.player,
                current = queue.getOrNull(p.currentMediaItemIndex)?.let(::playable),
                currentItem = p.currentMediaItem,
                next = queue.getOrNull(nextIndex)?.let(::playable),
                nextItem = nextItem,
                positionMs = position,
                durationMs = duration,
                later = if (hasLater) queue.getOrNull(laterIndex)?.let(::playable) else null,
                laterItem = if (hasLater) p.getMediaItemAt(laterIndex) else null,
            )
        )
        return coordinator.needsFineTicks(position)
    }

    private fun playable(t: Track) = PlayableTrack(
        title = t.title,
        artist = t.artist,
        artworkUrl = t.coverUrl.ifBlank { library.trackCoverFile(t)?.let { Uri.fromFile(it).toString() }.orEmpty() },
        videoId = Yt.itemOf(t)?.videoId,
        durationMs = t.durationMs.takeIf { it > 0 },
    )

    /** Mette la coda sul deck in attesa, fermo sul brano successivo, così ha tempo di caricarlo. */
    private fun arm(nextIndex: Int, nextItem: MediaItem) {
        val deck = standby ?: createDeck(primary = false).also { standby = it }
        val s = deck.player
        if (s.mediaItemCount == player.mediaItemCount && s.currentMediaItemIndex == nextIndex &&
            s.currentMediaItem?.mediaId == nextItem.mediaId && s.playbackState != Player.STATE_IDLE
        ) return
        s.volume = 0f
        s.pause()
        s.playbackParameters = player.playbackParameters
        s.setMediaItems((0 until player.mediaItemCount).map(player::getMediaItemAt), nextIndex, 0L)
        s.prepare()
    }

    /** Il deck entrante diventa quello attivo: interfaccia, notifica e Android Auto lo seguono. */
    private fun swapDecks(incoming: ExoPlayer) {
        val new = standby?.takeIf { it.player === incoming } ?: return
        val old = active
        val o = old.player
        // stesso ordine di riproduzione, anche con «Casuale»
        val order = ArrayList<Int>()
        val timeline = o.currentTimeline
        var i = timeline.getFirstWindowIndex(o.shuffleModeEnabled)
        while (i != C.INDEX_UNSET) {
            order.add(i)
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, o.shuffleModeEnabled)
        }
        if (order.size == incoming.mediaItemCount && order.isNotEmpty()) {
            incoming.setShuffleOrder(DefaultShuffleOrder(order.toIntArray(), System.nanoTime()))
        }
        incoming.shuffleModeEnabled = o.shuffleModeEnabled
        incoming.repeatMode = o.repeatMode
        val playing = o.playWhenReady
        playerListeners.forEach(o::removeListener)
        old.controls.resetFade()
        new.controls.resetFade()
        old.processor.metering = false
        new.processor.metering = true
        new.processor.listenVolume = old.processor.listenVolume
        o.repeatMode = Player.REPEAT_MODE_OFF
        o.shuffleModeEnabled = false
        o.setHandleAudioBecomingNoisy(false)
        o.setAudioAttributes(mediaAttributes, false)
        active = new
        standby = old
        fading = old
        incoming.setAudioAttributes(mediaAttributes, true)
        incoming.setHandleAudioBecomingNoisy(true)
        if (playing) incoming.play() else incoming.pause()
        playerListeners.forEach(incoming::addListener)
        onControlsChanged?.invoke(new.controls)
        // gli avvisi già passati sul nuovo player si ripetono a mano
        val item = incoming.currentMediaItem
        val tracks = incoming.currentTracks
        playerListeners.forEach {
            it.onMediaItemTransition(item, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            it.onTracksChanged(tracks)
            it.onIsPlayingChanged(incoming.isPlaying)
        }
    }

    /** Brani della coda attuale, nell'ordine in cui sono stati messi (per la schermata Coda). */
    val queueTracks: List<Track> get() = queue

    /** Il brano che parte dopo quello attuale, rispettando mescola e ripetizione (null a fine coda). */
    fun upNext(): Track? {
        val i = player.nextMediaItemIndex
        return if (i == C.INDEX_UNSET) null else queue.getOrNull(i)
    }
    private var consecutiveErrors = 0
    private var ytRetryFor: String? = null
    private val coverTried = HashSet<String>()
    private var runtimeSampleRate = 0
    private var runtimePcmBits = 0
    private var runtimeBitrate = 0
    private var runtimeCodec = ""
    private var controllerFuture: Any? = null

    init {
        active = createDeck(primary = true)

        player.shuffleModeEnabled = settings.shuffle
        player.repeatMode = when (settings.repeatMode) {
            1 -> Player.REPEAT_MODE_ALL
            2 -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        eqProcessor.setSettings(settings.dsp)
        var lastRgMode = settings.dsp.replayGain
        settings.onDspChanged = { cfg ->
            eqProcessor.setSettings(cfg)
            standby?.processor?.setSettings(cfg)
            if (cfg.replayGain != lastRgMode) {
                lastRgMode = cfg.replayGain
                if (cfg.replayGain != ReplayGain.OFF) planScans()
            }
        }
        // ogni uscita ha il suo equalizzatore
        eqSwitcher = DeviceEqSwitcher(app, settings, outputMonitor, outputs)
        outputMonitor.onRefreshed = { eqSwitcher.check() }
        // l'uscita si può cambiare anche dal pannello di Android: la ricontrollo mentre suona
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val watchRoute = object : Runnable {
            override fun run() {
                if (!player.isPlaying) return
                outputMonitor.refresh()
                main.postDelayed(this, 3000)
            }
        }
        listen(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                main.removeCallbacks(watchRoute)
                if (isPlaying) main.post(watchRoute)
            }
        })

        // la loudness segue il volume del telefono
        outputMonitor.onKindChanged = { updateListenVolume() }
        updateListenVolume()
        app.contentResolver.registerContentObserver(
            android.provider.Settings.System.CONTENT_URI, true,
            object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = updateListenVolume()
            }
        )

        listen(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                AppLog.i("Audio", "playWhenReady=$playWhenReady, motivo=$reason (1=utente 2=perdita focus audio 3=scollegamento/noisy 4=remoto 5=fine brano)")
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                AppLog.i("Audio", "Riproduzione sospesa: motivo=$playbackSuppressionReason")
            }

            override fun onIsPlayingChanged(isPlayingNow: Boolean) {
                isPlaying = isPlayingNow
                if (isPlayingNow) Connect.onLocalPlayback()
                AppLog.d("Audio", "isPlaying=$isPlayingNow")
            }

            /** Salto manuale entro 30 secondi: pesa -0,5 sui gusti (se il brano finisce da solo non conta). */
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex) return
                if (oldPosition.positionMs !in 0 until 30_000L) return
                val item = queue.getOrNull(oldPosition.mediaItemIndex)?.let { Yt.itemOf(it) } ?: return
                (app as com.marco.mlplayer.MLPlayerApp).ytStore.recordSkip(item)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                updateCurrent()
                prefetchNext()
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (g in tracks.groups) {
                    if (g.type == C.TRACK_TYPE_AUDIO && g.isSelected && g.length > 0) {
                        val f = g.getTrackFormat(0)
                        runtimeSampleRate = if (f.sampleRate > 0) f.sampleRate else 0
                        runtimeBitrate = if (f.bitrate > 0) f.bitrate / 1000 else 0
                        runtimeCodec = listOf(
                            when (f.containerMimeType) { "audio/mp4" -> "M4A"; "audio/webm" -> "WebM"; else -> "" },
                            when (f.sampleMimeType) {
                                "audio/mp4a-latm" -> "AAC"; "audio/opus" -> "Opus"; "audio/vorbis" -> "Vorbis"
                                "audio/flac" -> "FLAC"; "audio/mpeg" -> "MP3"; else -> ""
                            },
                        ).filter { it.isNotBlank() }.joinToString(" ")
                        runtimePcmBits = when (f.pcmEncoding) {
                            C.ENCODING_PCM_16BIT -> 16
                            C.ENCODING_PCM_24BIT -> 24
                            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
                            else -> 0
                        }
                        AppLog.i(
                            "Audio",
                            "Formato: ${f.sampleMimeType} ${f.sampleRate} Hz, ${f.channelCount} ch, " +
                                "pcm=${f.pcmEncoding}, bitrate=${f.bitrate}"
                        )
                        break
                    }
                }
                updateCurrent()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                shuffleOn = shuffleModeEnabled
                settings.shuffle = shuffleModeEnabled
            }

            override fun onRepeatModeChanged(mode: Int) {
                val v = when (mode) {
                    Player.REPEAT_MODE_ALL -> 1
                    Player.REPEAT_MODE_ONE -> 2
                    else -> 0
                }
                repeatMode = v
                if (mode == Player.REPEAT_MODE_ONE) settings.autoMix = false
                settings.repeatMode = v
            }

            override fun onPlayerError(error: PlaybackException) {
                AppLog.e("Audio", "Errore di riproduzione: ${error.errorCodeName}", error)
                val sinkError = error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                if (sinkError && settings.adaptiveOutput && !outputMonitor.safeMode) {
                    // il dispositivo ha rifiutato il formato scelto: riprovo con 16 bit a 44,1/48 kHz
                    outputMonitor.safeMode = true
                    AppLog.w("Audio", "Uscita rifiutata dal dispositivo: riprovo in modalità prudente (16 bit, 44,1/48 kHz)")
                    val pos = player.currentPosition
                    player.prepare()
                    player.seekTo(pos)
                    player.play()
                    return
                }
                // link YouTube scaduto o rifiutato: lo ricavo di nuovo e riprovo una volta
                val cur = currentTrack
                if (cur != null && cur.uri.startsWith("yt:") && ytRetryFor != cur.uri) {
                    ytRetryFor = cur.uri
                    Yt.invalidate(cur.uri.removePrefix("yt:"))
                    AppLog.w("Audio", "Flusso YouTube non riuscito, riprovo: ${cur.title}")
                    val pos = player.currentPosition
                    player.prepare()
                    player.seekTo(pos)
                    player.play()
                    return
                }
                consecutiveErrors++
                val bad = currentTrack
                if (bad != null) AppLog.w("Audio", "Brano non riproducibile: ${bad.title} (${bad.formatLabel})")
                if (player.hasNextMediaItem() && consecutiveErrors < 10) {
                    player.seekToNextMediaItem()
                    player.prepare()
                    player.play()
                } else {
                    player.stop()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                AppLog.i("Audio", "Stato player: $playbackState (1=inattivo 2=buffering 3=pronto 4=finito)")
                if (playbackState == Player.STATE_READY) { consecutiveErrors = 0; ytRetryFor = null }
            }
        })
        listen(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) syncAutoMix()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                coordinator.setTransportPaused(!playWhenReady)
            }

            override fun onPlayerError(error: PlaybackException) {
                endMix()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                endMix()
                standby?.player?.clearMediaItems()
            }
        })
        AppLog.i(
            "Audio",
            "Motore audio pronto (uscita adattiva: ${if (settings.adaptiveOutput) "sì" else "no"})"
        )
    }

    /** Collega il servizio in background (notifica, controlli multimediali). */
    fun connectService() {
        try {
            val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
            controllerFuture = MediaController.Builder(app, token).buildAsync()
        } catch (e: Throwable) {
            AppLog.e("Audio", "Servizio di riproduzione non collegato", e)
        }
    }

    private val playHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var playCounter: Runnable? = null

    /** Un brano YouTube conta come ascoltato solo dopo ~30 secondi sullo stesso brano (non se lo salti subito). */
    private fun countPlayLater(t: Track) {
        playCounter?.let { playHandler.removeCallbacks(it) }
        playCounter = null
        val item = Yt.itemOf(t) ?: return
        val r = Runnable {
            if (currentTrack?.uri == t.uri) (app as com.marco.mlplayer.MLPlayerApp).ytStore.recordPlay(item)
        }
        playCounter = r
        playHandler.postDelayed(r, 30_000L)
    }

    /** Brano di cui la radio è già stata chiesta (per non accodarla due volte). */
    var radioFor: String? = null

    /** Radio infinita: quando mancano 2 brani alla fine, accoda quelli che YouTube Music propone dopo l'ultimo. */
    private fun maybeExtendRadio() {
        val a = app as com.marco.mlplayer.MLPlayerApp
        if (Connect.active != null || !a.settings.infiniteRadio || player.shuffleModeEnabled || player.repeatMode != Player.REPEAT_MODE_OFF) return
        val t = currentTrack ?: return
        if (queueSize - queueIndex > 2) return
        val item = Yt.itemOf(t) ?: return
        if (radioFor == item.videoId) return
        radioFor = item.videoId
        a.appScope.launch {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { com.marco.mlplayer.yt.YtApi.radio(item.videoId) } }
            r.onFailure { radioFor = null; AppLog.w("Radio", "Radio infinita non riuscita: ${it.message}") }
            r.onSuccess { list ->
                val have = queue.mapNotNull { Yt.itemOf(it)?.videoId }.toSet()
                val st = a.ytStore
                val bad = com.marco.mlplayer.yt.YtTaste.profile(st.plays, st.history, st.favorites, st.skips, st.dislikes).bad
                val more = list.filter { it.videoId !in have && !bad(it) }.take(25)
                AppLog.i("Radio", "Radio infinita da «${item.title}»: ${more.size} brani accodati")
                more.forEach { addToQueue(Yt.toTrack(it)) }
            }
        }
    }

    private fun updateCurrent() {
        val idx = player.currentMediaItemIndex
        val t = queue.getOrNull(idx)
        val prevUri = currentTrack?.uri
        currentTrack = t
        if (t?.uri != prevUri) {
            eqProcessor.scannedGain = t?.let { settings.loudnessCache.get(it.uri) }
            planScans()
        }
        queueIndex = idx
        queueSize = queue.size
        maybeExtendRadio()
        if (t != null && t.uri != prevUri) {
            Yt.itemOf(t)?.let { (app as com.marco.mlplayer.MLPlayerApp).ytStore.addHistory(it) }
            countPlayLater(t)
        }
        if (t != null && t.coverUrl.isNotBlank() && library.trackCoverFile(t) == null && coverTried.add(t.id)) {
            // miniatura del brano online: la scarico una volta e la tengo come copertina del brano
            scanExecutor.execute {
                val bytes = com.marco.mlplayer.util.Http.bytes(t.coverUrl)
                if (bytes != null) android.os.Handler(android.os.Looper.getMainLooper()).post { library.setTrackCover(t, bytes) }
            }
        }
        if (t == null) {
            hiResNow = false
            audioInfo = ""
            return
        }
        val sr = if (runtimeSampleRate > 0) runtimeSampleRate else t.sampleRate
        val bits = if (t.bits > 0) t.bits else runtimePcmBits
        hiResNow = t.isHiResFile || sr > 48000 || runtimePcmBits > 16
        val parts = ArrayList<String>()
        val fmt = t.formatLabel.ifBlank { runtimeCodec }
        if (fmt.isNotBlank()) parts.add(fmt)
        if (sr > 0) parts.add(if (sr % 1000 == 0) "${sr / 1000} kHz" else String.format("%.1f kHz", sr / 1000.0))
        if (bits > 0) parts.add("$bits bit")
        val br = if (t.bitrateKbps > 0) t.bitrateKbps else runtimeBitrate
        if (br > 0) parts.add("$br kbps")
        audioInfo = parts.joinToString(" · ")
    }

    // ------------------------------------------------------------------ comandi

    internal fun toMediaItem(t: Track): MediaItem {
        val cover = library.trackCoverFile(t)
        val meta = MediaMetadata.Builder()
            .setTitle(t.title)
            .setArtist(t.artist)
            .setAlbumTitle(t.album)
        if (cover != null) meta.setArtworkUri(Uri.fromFile(cover))
        else if (t.coverUrl.isNotBlank()) meta.setArtworkUri(Uri.parse(t.coverUrl))
        return MediaItem.Builder()
            .setMediaId(t.id)
            .setUri(t.uri)
            .setMediaMetadata(meta.build())
            .build()
    }

    /** Mette il brano subito dopo quello in riproduzione (se la coda è vuota, lo fa partire). */
    fun playNext(t: Track) {
        if (!Connect.takeInsert(t, next = true)) insertInQueue(t, player.currentMediaItemIndex + 1)
    }

    /** Mette il brano in fondo alla coda (se la coda è vuota, lo fa partire). */
    fun addToQueue(t: Track) {
        if (!Connect.takeInsert(t, next = false)) insertInQueue(t, queue.size)
    }

    private fun insertInQueue(t: Track, at: Int) {
        if (queue.isEmpty() || player.mediaItemCount == 0) {
            playQueue(listOf(t), 0)
            return
        }
        val i = at.coerceIn(0, queue.size)
        // in fondo alla coda il passaggio continua (vale per entrambi i deck); altrove si chiude
        val append = i == queue.size
        if (!append) endMix()
        queue = queue.toMutableList().apply { add(i, t) }
        player.addMediaItem(i, toMediaItem(t))
        if (append && coordinator.isBlending) {
            listOfNotNull(standby, fading).map { it.player }.distinct().filter { it !== player && it.mediaItemCount == i }
                .forEach { it.addMediaItem(i, toMediaItem(t)) }
        }
        updateCurrent()
        AppLog.i("Audio", "Aggiunto alla coda (#$i): ${t.title}")
    }

    /** Adotta una coda scelta da un controller esterno (Android Auto): il player la imposta da sé. */
    fun adoptQueue(tracks: List<Track>) {
        endMix()
        scanCancel.set(true)
        scanCancel = java.util.concurrent.atomic.AtomicBoolean(false)
        scanQueued.clear()
        queue = tracks
        runtimeSampleRate = 0
        runtimePcmBits = 0
        runtimeBitrate = 0
        runtimeCodec = ""
        consecutiveErrors = 0
    }

    /** Prepara in anticipo il link del brano che verrà dopo, così il passaggio non ha attese. */
    private fun prefetchNext() {
        val n = player.nextMediaItemIndex
        if (n == C.INDEX_UNSET || n < 0 || n >= player.mediaItemCount) return
        val uri = player.getMediaItemAt(n).localConfiguration?.uri ?: return
        if (uri.scheme == "yt") Yt.prefetch(uri.schemeSpecificPart.orEmpty())
    }

    fun playQueue(tracks: List<Track>, startIndex: Int, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        // collegato al PC con Sonara Connect: suona là
        if (Connect.takeQueue(tracks, startIndex, shuffle)) return
        startQueue(tracks, startIndex, shuffle, 0L, true)
    }

    /** La coda nell'ordine in cui suona (con «Casuale» acceso è quello mescolato) e la posizione del brano attuale. */
    fun playOrder(): Pair<List<Track>, Int> {
        val timeline = player.currentTimeline
        if (queue.isEmpty() || timeline.isEmpty) return emptyList<Track>() to 0
        val out = ArrayList<Track>()
        var current = 0
        var i = timeline.getFirstWindowIndex(player.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < timeline.windowCount) {
            if (i == player.currentMediaItemIndex) current = out.size
            queue.getOrNull(i)?.let { out.add(it) }
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        }
        return out to current
    }

    /** Sta suonando, o suonerà appena pronto. */
    val wantsPlay: Boolean
        get() = player.playWhenReady && !controls.pausing && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE

    fun pause() {
        if (player.playWhenReady) controls.pause()
    }

    /** Riprende qui una coda arrivata dal PC, dal brano e dal punto indicati. */
    fun resumeQueue(tracks: List<Track>, startIndex: Int, positionMs: Long, play: Boolean) {
        if (tracks.isNotEmpty()) startQueue(tracks, startIndex, false, positionMs, play)
    }

    private fun startQueue(tracks: List<Track>, startIndex: Int, shuffle: Boolean, positionMs: Long, play: Boolean) {
        endMix()
        scanCancel.set(true)            // annulla le analisi della coda precedente
        scanCancel = java.util.concurrent.atomic.AtomicBoolean(false)
        scanQueued.clear()
        queue = tracks
        runtimeSampleRate = 0
        runtimePcmBits = 0
        runtimeBitrate = 0
        runtimeCodec = ""
        consecutiveErrors = 0
        val start = startIndex.coerceIn(0, tracks.lastIndex)
        player.shuffleModeEnabled = shuffle
        player.setMediaItems(tracks.map { toMediaItem(it) }, start, positionMs.coerceAtLeast(0L))
        player.prepare()
        if (play) player.play() else player.pause()
        updateCurrent()
        prefetchNext()
        AppLog.i("Audio", "Coda di ${tracks.size} brani, avvio da #$start (${tracks[start].title})")
    }

    /**
     * Dopo una modifica dei tag: aggiorna i brani della coda (titolo, copertina nella notifica).
     * Se il file del brano in riproduzione è stato riscritto, lo riapre alla stessa posizione.
     */
    fun replaceTracks(updated: Map<String, Track>, rewritten: Set<String>, restart: Boolean = false) {
        if (queue.isEmpty()) return
        endMix()
        val reload = currentTrack?.uri?.let { it in rewritten } == true
        queue = queue.map { updated[it.uri] ?: it }
        for (i in 0 until minOf(queue.size, player.mediaItemCount)) {
            val t = updated[queue[i].uri] ?: continue
            if (i != player.currentMediaItemIndex || !reload) runCatching { player.replaceMediaItem(i, toMediaItem(t)) }
        }
        if (reload) {
            val idx = player.currentMediaItemIndex
            val pos = if (restart) 0L else player.currentPosition
            val play = player.playWhenReady
            val t = queue.getOrNull(idx)
            if (t != null) runCatching { player.replaceMediaItem(idx, toMediaItem(t)) }
            player.stop()
            player.prepare()
            player.seekTo(idx, pos)
            player.playWhenReady = play
        }
        updateCurrent()
    }

    /** Salta a un brano della coda. */
    fun playAt(index: Int) {
        if (index !in 0 until player.mediaItemCount) return
        controls.seekTo(index, 0L)
        if (!player.isPlaying) controls.play()
    }

    /** Salto a un punto preciso del brano (es. toccando una riga del testo). */
    fun seekTo(positionMs: Long) {
        endMix()
        player.seekTo(positionMs)
    }

    /** Posizione di riproduzione in millisecondi (da leggere sul thread principale). */
    val positionMs: Long get() = player.currentPosition

    fun togglePlayPause() {
        if (player.mediaItemCount == 0) return
        if (player.isPlaying && !controls.pausing) controls.pause() else {
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            controls.play()
        }
    }

    fun next() {
        if (player.mediaItemCount > 0) controls.seekToNext()
    }

    fun previous() {
        if (player.mediaItemCount > 0) controls.seekToPrevious()
    }

    fun seekToFraction(frac: Float) {
        val dur = player.duration
        if (dur > 0) controls.seekTo((dur * frac.coerceIn(0f, 1f)).toLong())
    }

    fun toggleShuffle() {
        player.shuffleModeEnabled = !player.shuffleModeEnabled
    }

    fun cycleRepeat() {
        player.repeatMode = when (player.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }

    fun changeVolume(delta: Float) {
        val v = (settings.volume + delta).coerceIn(0f, 1f)
        volume = v
        settings.volume = v
        controls.refreshVolume()
    }

    /** Volume multimediale del telefono come fattore lineare (0 dB = 1), per la loudness. */
    private fun updateListenVolume() {
        try {
            val am = app.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            val idx = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val db = if (android.os.Build.VERSION.SDK_INT >= 28) {
                am.getStreamVolumeDb(android.media.AudioManager.STREAM_MUSIC, idx, DEVICE_TYPE)
            } else {
                // stima: la scala di Android copre circa 60 dB
                if (idx == 0) -60f else -60f * (1f - idx.toFloat() / max)
            }
            standby?.processor?.listenVolume = if (db.isFinite()) Math.pow(10.0, db.coerceIn(-80f, 0f) / 20.0) else 1.0
            eqProcessor.listenVolume = if (db.isFinite()) Math.pow(10.0, db.coerceIn(-80f, 0f) / 20.0) else 1.0
        } catch (_: Throwable) {
            eqProcessor.listenVolume = 1.0
        }
    }

    private val DEVICE_TYPE: Int get() = when (outputMonitor.kind) {
        OutKind.Speaker -> android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        OutKind.Wired -> android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        OutKind.Bluetooth -> android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        OutKind.Usb -> android.media.AudioDeviceInfo.TYPE_USB_HEADSET
        OutKind.Hdmi -> android.media.AudioDeviceInfo.TYPE_HDMI
        OutKind.Other -> android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    }

    /** True mentre il brano attuale, senza tag ReplayGain, viene analizzato. */
    var scanningCurrent by mutableStateOf(false)
        private set

    private val scanExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "loudness").apply { priority = Thread.MIN_PRIORITY } }
    private var scanCancel = java.util.concurrent.atomic.AtomicBoolean(false)
    private val scanQueued = HashSet<String>()

    /** Analizza il brano attuale e il successivo (se mancano nella cache), in background. */
    private fun planScans() {
        if (settings.dsp.replayGain == ReplayGain.OFF) {
            scanningCurrent = false
            return
        }
        val idx = player.currentMediaItemIndex
        val next = player.nextMediaItemIndex
        scanningCurrent = false
        for (i in listOf(idx, next)) {
            val t = queue.getOrNull(i) ?: continue
            if (t.uri.startsWith("yt:")) continue   // niente analisi del volume sui flussi online
            if (settings.loudnessCache.get(t.uri) != null) continue
            if (i == idx) scanningCurrent = true
            if (!scanQueued.add(t.uri)) continue
            val cancel = scanCancel
            scanExecutor.execute {
                val r = if (cancel.get()) null else LoudnessScanner.scan(app, t.uri, cancel)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    scanQueued.remove(t.uri)
                    if (r != null) {
                        settings.loudnessCache.put(t.uri, r)
                        AppLog.i("Audio", "Loudness di ${t.title}: ${"%.1f".format(r.lufs)} LUFS, picco ${"%.3f".format(r.peak)}")
                        if (currentTrack?.uri == t.uri) eqProcessor.scannedGain = LoudnessScanner.toInfo(r)
                    } else if (!cancel.get()) {
                        AppLog.w("Audio", "Loudness di ${t.title}: analisi non riuscita")
                    }
                    if (currentTrack?.uri == t.uri) scanningCurrent = false
                }
            }
        }
    }


    // ------------------------------------------------------------------ volume digitale (DVC)

    /** Alza o abbassa il volume digitale di 2 dB; false se il DVC è spento (allora decide Android). */
    fun stepDvc(up: Boolean): Boolean {
        val s = settings.dsp
        if (!s.master || !s.dvc) return false
        val v = (s.dvcDb + if (up) 2f else -2f).coerceIn(DspSettings.DVC_MIN_DB, 0f)
        if (v != s.dvcDb) settings.updateDsp { it.copy(dvcDb = v) }
        return true
    }


    private companion object {
        /** Il brano successivo si carica quasi subito. */
        const val ARM_AFTER_MS = 3_000L
        /** Livello "quasi aperto": a 1 il filtro di DeckEqStage si considera finito e il comando viene scartato. */
        const val OPEN_LIVE = 0.999f
        const val CROSS_TIMEOUT_MS = 8_000L
    }
}

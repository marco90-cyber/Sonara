package com.marco.mlplayer.audio

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.database.ContentObserver
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.marco.mlplayer.MLPlayerApp
import com.marco.mlplayer.audio.direct.DirectOutputs
import com.marco.mlplayer.automix.PlayableTrack
import com.marco.mlplayer.automix.analysis.AcousticSignatureExtractor
import com.marco.mlplayer.automix.analysis.AnalysisInput
import com.marco.mlplayer.automix.analysis.VocalSpan
import com.marco.mlplayer.automix.api.AutoMixPreferences
import com.marco.mlplayer.automix.engine.DualDeckTransportCoordinator
import com.marco.mlplayer.connect.Connect
import com.marco.mlplayer.data.Library
import com.marco.mlplayer.data.Settings
import com.marco.mlplayer.data.Track
import com.marco.mlplayer.lyrics.LyricsProvider
import com.marco.mlplayer.lyrics.LyricsQuery
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.util.Http
import com.marco.mlplayer.util.khz
import com.marco.mlplayer.yt.Yt
import com.marco.mlplayer.yt.YtApi
import com.marco.mlplayer.yt.YtDataSource
import com.marco.mlplayer.yt.YtOverrides
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    private val main = Handler(Looper.getMainLooper())
    private val ytStore get() = (app as MLPlayerApp).ytStore
    /** Un lettore completo: AutoMix ne usa due e li scambia a metà passaggio. */
    private class Deck(
        val player: ExoPlayer,
        val processor: EqAudioProcessor,
        val sink: ProcessingAudioSink,
        val controls: FadingPlayer,
        /** Cosa ha aperto per ogni brano: AutoMix deve analizzare proprio quello. */
        val pins: MutableMap<String, YtDataSource.Pin>,
    )

    private lateinit var active: Deck
    private var standby: Deck? = null
    /** Il deck che sta sfumando dopo il passaggio di consegne. */
    private var fading: Deck? = null

    val eqProcessor: EqAudioProcessor get() = active.processor

    val outputMonitor = OutputMonitor(app)

    /** Uscite dirette (USB esclusiva, AudioTrack DIRECT, AAudio) e percorso del segnale. */
    val outputs = DirectOutputs(app, settings)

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
    /** Bitrate del flusso che suona (0 = sconosciuto). */
    var bitrateKbps by mutableIntStateOf(0)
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

    /** Sale quando la coda o il suo ordine cambiano: la schermata Coda si ridisegna. */
    var queueRevision by mutableIntStateOf(0)
        private set
    private var queue: List<Track> = emptyList()
        set(value) { field = value; queueRevision++ }

    // ------------------------------------------------------------------ deck

    private fun createDeck(primary: Boolean): Deck {
        val processor = EqAudioProcessor(analyzer)
        processor.metering = primary
        processor.setSettings(settings.dsp)
        processor.trimDb = settings.compareTrimDb
        val pins = ConcurrentHashMap<String, YtDataSource.Pin>()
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
                    // con quel cambio di tempo Media3 terrebbe pronti 2 secondi di suono (fino a 8x): equalizzatore e
                    // AutoMix si sentirebbero in ritardo. Mezzo secondo basta e avanza.
                    .setAudioTrackBufferSizeProvider { min, encoding, mode, frame, rate, bitrate, speed ->
                        DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT
                            .getBufferSizeInBytes(min, encoding, mode, frame, rate, bitrate, minOf(speed, MOST_SPEED))
                    }
                    .build()
                // Il DSP gira prima del sink: il sink di Media3 salta i processori per il PCM 24/32 bit.
                return ProcessingAudioSink(inner, processor, outputMonitor, outputs, { settings.adaptiveOutput }) { settings.autoMix }
                    .also { sink = it }
            }
        }
        // FFmpeg (Jellyfin) solo per i formati che Android non sa decodificare (ALAC, APE, WavPack, DSD...)
        factory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val exo = ExoPlayer.Builder(app, factory)
            // i brani "yt:<id>" vengono risolti in un link audio solo all'apertura del flusso
            .setMediaSourceFactory(DefaultMediaSourceFactory(YtDataSource.factory(app, settings.cacheMb, pins)))
            // il brano parte con 1 s di audio già pronto (di solito 2,5 s); si tengono da 1 a 2 minuti pronti, così
            // gallerie e zone senza campo non si sentono (2 minuti sono circa 2,5 MB)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(60_000, 120_000, 1_000, 3_000).build())
            // il focus audio e lo scollegamento delle cuffie li gestisce solo il deck attivo
            .setAudioAttributes(mediaAttributes, primary)
            .setHandleAudioBecomingNoisy(primary)
            // a schermo spento resta sveglio anche il Wi-Fi, altrimenti il flusso rallenta
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        exo.addAnalyticsListener(trackListener)
        val fader = FadingPlayer(exo, { settings.dsp.fades }) { settings.volume }
        if (primary) fader.refreshVolume() else exo.volume = 0f
        fader.onUserSeek = { coordinator.endTransition() }
        // cambio brano a mano: il brano che suona cala piano (secondi scelti nelle impostazioni)
        fader.skipFadeMs = { if (settings.skipFade) settings.skipFadeSec.coerceIn(0, 15) * 1000 else 0 }
        // il player costruisce il sink subito: serve per le prese di AutoMix
        return Deck(exo, processor, sink, fader, pins)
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
                    val uri = if (it.scheme == "yt") Uri.parse("yt:" + sourceOf(it.schemeSpecificPart.orEmpty())) else it
                    AnalysisInput(YtDataSource.factory(app, settings.cacheMb), DataSpec.Builder().setUri(uri).build())
                }
            }
            c.sourceOf = ::sourceOf
            c.deckSink = { exo -> listOfNotNull(active, standby, fading).firstOrNull { it.player === exo }?.sink?.takeIf { it.tapsAvailable }?.autoMixTaps }
        }
    }

    /** Il video che suona davvero per il brano [id]: quello aperto dal lettore, anche se nel frattempo è stato corretto. */
    private fun sourceOf(id: String): String {
        val deck = if (player.currentMediaItem?.mediaId == "yt_$id") active else standby
        return deck?.pins?.get(id)?.target ?: YtOverrides.target(id)
    }

    /** Situazione del passaggio, per l'etichetta e il popup del lettore. */
    val autoMixTelemetry get() = coordinator.telemetry

    val appContext: Context get() = app

    /** Brano della coda e sorgente con cui il popup di AutoMix ne disegna l'onda. */
    fun waveformSource(title: String, artist: String): Pair<MediaItem, DataSource.Factory>? {
        val i = queue.indexOfFirst { it.title == title && it.artist == artist }
        if (i < 0 || i >= player.mediaItemCount) return null
        return player.getMediaItemAt(i) to YtDataSource.factory(app, settings.cacheMb)
    }

    private fun syncAutoMix() {
        autoMixPrefs.update(settings.autoMix, settings.autoMixSeconds, settings.autoMixBassSwap, settings.autoMixDj, settings.autoMixFx)
        main.removeCallbacks(mixTick)
        main.post(mixTick)
    }

    /** Le righe del testo sincronizzato: AutoMix evita di sovrapporre due voci. */
    private suspend fun vocalSpans(t: PlayableTrack, durationMs: Long): List<VocalSpan>? {
        val lyrics = withContext(Dispatchers.IO) {
            LyricsProvider.Lrclib.fetch(LyricsQuery(t.title, t.artist, (durationMs / 1000).toInt(), sameDuration = true))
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

    private val mixTick: Runnable = object : Runnable {
        override fun run() {
            val fine = mixStep()
            if (player.isPlaying || coordinator.isBlending) main.postDelayed(this, if (fine) 60L else 500L)
        }
    }

    /** Un giro di AutoMix: prepara il deck in attesa e passa la situazione al motore. True se serve un passo fitto. */
    private fun mixStep(): Boolean {
        autoMixPrefs.update(settings.autoMix, settings.autoMixSeconds, settings.autoMixBassSwap, settings.autoMixDj, settings.autoMixFx)
        coordinator.setBaseVolume(settings.volume)
        coordinator.updateHardwareBypassState(
            settings.directOutput || settings.usbExclusive || settings.bitPerfect || Connect.active != null || player.pauseAtEndOfMediaItems
        )
        if (!settings.autoMix) {
            if (!coordinator.isBlending) standby?.player?.run { if (mediaItemCount > 0) { stop(); clearMediaItems() } }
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
            s.currentMediaItem?.mediaId == nextItem.mediaId && s.playbackState != Player.STATE_IDLE &&
            // la sorgente corretta mentre era già pronto: si ricarica
            nextItem.mediaId.removePrefix("yt_").let { id -> (deck.pins[id]?.target ?: YtOverrides.target(id)) == YtOverrides.target(id) }
        ) return
        deck.pins.clear()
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
        val order = orderOf(o)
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
    private val coverExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "covers").apply { priority = Thread.MIN_PRIORITY } }
    private var runtimeSampleRate = 0
    private var runtimePcmBits = 0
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
        settings.onDspChanged = { cfg ->
            eqProcessor.setSettings(cfg)
            standby?.processor?.setSettings(cfg)
        }
        settings.onCompareTrimChanged = { db ->
            eqProcessor.trimDb = db
            standby?.processor?.trimDb = db
        }
        // ogni uscita ha il suo equalizzatore
        eqSwitcher = DeviceEqSwitcher(app, settings, outputMonitor, outputs)
        outputMonitor.onRefreshed = { eqSwitcher.check() }
        // l'uscita si può cambiare anche dal pannello di Android: la ricontrollo mentre suona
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
            object : ContentObserver(main) {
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
                ytStore.recordSkip(item)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // i brani passati, se tornano, si riaprono da capo; il prossimo può essere già in lettura
                val keep = listOf(player.currentMediaItemIndex, player.nextMediaItemIndex)
                    .mapNotNull { queue.getOrNull(it)?.uri?.removePrefix("yt:") }
                active.pins.keys.retainAll { it in keep }
                updateCurrent()
                prefetchNext()
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (g in tracks.groups) {
                    if (g.type == C.TRACK_TYPE_AUDIO && g.isSelected && g.length > 0) {
                        val f = g.getTrackFormat(0)
                        runtimeSampleRate = if (f.sampleRate > 0) f.sampleRate else 0
                        bitrateKbps = if (f.bitrate > 0) f.bitrate / 1000 else 0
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
                queueRevision++
                prefetchNext()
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
                val cur = currentTrack
                // senza rete saltare i brani non serve: si aspetta qui e si riprende dallo stesso punto
                if (cur != null && cur.uri.startsWith("yt:") && error.errorCode in 2000..2999 && offline(retried = ytRetryFor == cur.uri)) {
                    waitForNetwork()
                    return
                }
                // link YouTube scaduto o rifiutato: lo ricavo di nuovo e riprovo una volta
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
                if (bad != null) AppLog.w("Audio", "Brano non riproducibile: ${bad.title}")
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
                if (playbackState == Player.STATE_READY) {
                    consecutiveErrors = 0
                    ytRetryFor = null
                    stopWaitingNetwork()
                    prefetchNext()
                }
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
                coordinator.endTransition()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                coordinator.endTransition()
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

    // ------------------------------------------------------------------ rete assente

    /** La riproduzione è ferma perché manca la rete: riparte da sola quando torna. */
    var waitingNetwork by mutableStateOf(false)
        private set
    private val connectivity by lazy { app.getSystemService(ConnectivityManager::class.java) }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** Nessuna rete, oppure una rete che Android non dà per funzionante e su cui si è già riprovato. */
    private fun offline(retried: Boolean): Boolean = runCatching {
        val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        caps == null || (retried && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }.getOrDefault(false)

    private fun waitForNetwork() {
        waitingNetwork = true
        if (networkCallback != null) return
        AppLog.w("Audio", "Rete assente: riprendo da qui quando torna")
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                if (networkCallback !== this || !networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return
                stopWaitingNetwork()
                AppLog.i("Audio", "Rete tornata: riprendo la riproduzione")
                // i link valgono solo per la rete con cui sono stati chiesti
                currentTrack?.uri?.takeIf { it.startsWith("yt:") }?.let { Yt.forget(it.removePrefix("yt:")) }
                // riparte dallo stesso punto; se nel frattempo hai messo in pausa, resta in pausa
                if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
            }
        }
        networkCallback = cb
        runCatching { connectivity.registerDefaultNetworkCallback(cb, main) }
            .onFailure { networkCallback = null; AppLog.w("Audio", "Attesa della rete non disponibile", it) }
    }

    private fun stopWaitingNetwork() {
        waitingNetwork = false
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching { connectivity.unregisterNetworkCallback(cb) }
    }

    private var playCounter: Runnable? = null

    /** Un brano YouTube conta come ascoltato solo dopo ~30 secondi sullo stesso brano (non se lo salti subito). */
    private fun countPlayLater(t: Track) {
        playCounter?.let { main.removeCallbacks(it) }
        playCounter = null
        val item = Yt.itemOf(t) ?: return
        val r = Runnable {
            if (currentTrack?.uri == t.uri) ytStore.recordPlay(item)
        }
        playCounter = r
        main.postDelayed(r, 30_000L)
    }

    /** Brano di cui la radio è già stata chiesta (per non accodarla due volte). */
    var radioFor: String? = null

    /** Radio infinita: quando mancano 2 brani alla fine, accoda quelli che YouTube Music propone dopo l'ultimo. */
    private fun maybeExtendRadio() {
        val a = app as MLPlayerApp
        if (Connect.active != null || !a.settings.infiniteRadio || player.shuffleModeEnabled || player.repeatMode != Player.REPEAT_MODE_OFF) return
        val t = currentTrack ?: return
        if (queueSize - queueIndex > 2) return
        val item = Yt.itemOf(t) ?: return
        if (radioFor == item.videoId) return
        radioFor = item.videoId
        a.appScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { YtApi.radio(item.videoId) } }
            r.onFailure { radioFor = null; AppLog.w("Radio", "Radio infinita non riuscita: ${it.message}") }
            r.onSuccess { list ->
                val have = queue.mapNotNull { Yt.itemOf(it)?.videoId }.toSet()
                val bad = ytStore.tasteProfile().bad
                val more = list.filter { it.videoId !in have && !bad(it) }.take(25)
                AppLog.i("Radio", "Radio infinita da «${item.title}»: ${more.size} brani accodati")
                addToQueue(more.map { Yt.toTrack(it) })
            }
        }
    }

    private fun updateCurrent() {
        val idx = player.currentMediaItemIndex
        val t = queue.getOrNull(idx)
        val prevUri = currentTrack?.uri
        currentTrack = t
        queueIndex = idx
        queueSize = queue.size
        maybeExtendRadio()
        if (t != null && t.uri != prevUri) {
            Yt.itemOf(t)?.let { ytStore.addHistory(it) }
            countPlayLater(t)
        }
        if (t != null && t.coverUrl.isNotBlank() && library.trackCoverFile(t) == null && coverTried.add(t.id)) {
            // miniatura del brano online: la scarico una volta e la tengo come copertina del brano
            coverExecutor.execute {
                val bytes = Http.bytes(t.coverUrl)
                if (bytes != null) main.post { library.setTrackCover(t, bytes) }
            }
        }
        if (t == null) {
            hiResNow = false
            audioInfo = ""
            return
        }
        hiResNow = runtimeSampleRate > 48000 || runtimePcmBits > 16
        audioInfo = listOfNotNull(
            runtimeCodec.ifBlank { null },
            if (runtimeSampleRate > 0) khz(runtimeSampleRate) else null,
            if (runtimePcmBits > 0) "$runtimePcmBits bit" else null,
            if (bitrateKbps > 0) "$bitrateKbps kbps" else null,
        ).joinToString(" · ")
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
        if (!Connect.takeInsert(t, next = true)) insertInQueue(listOf(t), player.currentMediaItemIndex + 1)
    }

    /** Mette il brano in fondo alla coda (se la coda è vuota, lo fa partire). */
    fun addToQueue(t: Track) = addToQueue(listOf(t))

    /** Aggiunge più brani in fondo alla coda, in un colpo solo. */
    fun addToQueue(tracks: List<Track>) {
        val here = tracks.filter { !Connect.takeInsert(it, next = false) }
        if (here.isNotEmpty()) insertInQueue(here, queue.size)
    }

    private fun insertInQueue(tracks: List<Track>, at: Int) {
        if (queue.isEmpty() || player.mediaItemCount == 0) {
            playQueue(tracks, 0)
            return
        }
        val i = at.coerceIn(0, queue.size)
        // in fondo alla coda il passaggio continua (vale per entrambi i deck); altrove si chiude
        val append = i == queue.size
        if (!append) coordinator.endTransition()
        queue = queue.toMutableList().apply { addAll(i, tracks) }
        val items = tracks.map { toMediaItem(it) }
        player.addMediaItems(i, items)
        if (append && coordinator.isBlending) {
            listOfNotNull(standby, fading).map { it.player }.distinct().filter { it !== player && it.mediaItemCount == i }
                .forEach { it.addMediaItems(i, items) }
        }
        updateCurrent()
        AppLog.i("Audio", "Aggiunto alla coda (#$i): ${tracks.first().title}" + if (tracks.size > 1) " e altri ${tracks.size - 1}" else "")
    }

    /** Ferma transizioni e analisi della coda precedente e azzera le informazioni sul flusso. */
    private fun resetQueue(tracks: List<Track>) {
        coordinator.endTransition()
        active.pins.clear()
        queue = tracks
        runtimeSampleRate = 0
        runtimePcmBits = 0
        bitrateKbps = 0
        runtimeCodec = ""
        consecutiveErrors = 0
    }

    /** Adotta una coda scelta da un controller esterno (Android Auto): il player la imposta da sé. */
    fun adoptQueue(tracks: List<Track>) = resetQueue(tracks)

    /** Prepara in anticipo il link del brano che verrà dopo, così il passaggio non ha attese. */
    private fun prefetchNext() {
        // prima il brano che deve suonare adesso: quello dopo si prepara quando questo è partito
        if (player.playbackState != Player.STATE_READY) return
        val n = player.nextMediaItemIndex
        if (n == C.INDEX_UNSET || n < 0 || n >= player.mediaItemCount) return
        val uri = player.getMediaItemAt(n).localConfiguration?.uri ?: return
        if (uri.scheme == "yt") Yt.prefetch(uri.schemeSpecificPart.orEmpty()) { YtDataSource.warm(app, settings.cacheMb, uri) }
    }

    fun playQueue(tracks: List<Track>, startIndex: Int, shuffle: Boolean = false) {
        if (tracks.isEmpty()) return
        // collegato al PC con Sonara Connect: suona là
        if (Connect.takeQueue(tracks, startIndex, shuffle)) return
        startQueue(tracks, startIndex, shuffle, 0L, true)
    }

    /** La coda nell'ordine in cui suona (con «Casuale» acceso è quello mescolato) e la posizione del brano attuale. */
    fun playOrder(): Pair<List<Track>, Int> {
        val order = queueOrder()
        return order.map { queue[it] } to order.indexOf(player.currentMediaItemIndex).coerceAtLeast(0)
    }

    /** Posizioni in coda nell'ordine in cui suonano (con «Casuale» acceso è quello mescolato). */
    fun queueOrder(): List<Int> = orderOf(player).filter { it in queue.indices }

    private fun orderOf(p: Player): List<Int> {
        val timeline = p.currentTimeline
        val out = ArrayList<Int>(timeline.windowCount)
        var i = timeline.getFirstWindowIndex(p.shuffleModeEnabled)
        while (i != C.INDEX_UNSET && out.size < timeline.windowCount) {
            out.add(i)
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, p.shuffleModeEnabled)
        }
        return out
    }

    /** Sposta un brano della coda; [from] e [to] sono posizioni in [queueOrder]. */
    fun moveInQueue(from: Int, to: Int) {
        val order = queueOrder()
        if (from == to || from !in order.indices || to !in order.indices || order.size != player.mediaItemCount) return
        coordinator.endTransition()
        if (player.shuffleModeEnabled) {
            setPlayOrder(order.toMutableList().apply { add(to, removeAt(from)) })
        } else {
            queue = queue.toMutableList().apply { add(to, removeAt(from)) }
            player.moveMediaItem(from, to)
        }
        queueEdited()
    }

    /** Un brano tolto dalla coda, per poterlo rimettere dov'era. */
    class RemovedTrack(val track: Track, internal val index: Int, internal val position: Int)

    /** Toglie il brano alla posizione [position] di [queueOrder]; quello che suona resta (null). */
    fun removeFromQueue(position: Int): RemovedTrack? {
        val i = queueOrder().getOrNull(position) ?: return null
        if (i == player.currentMediaItemIndex || queue.size != player.mediaItemCount) return null
        coordinator.endTransition()
        val removed = RemovedTrack(queue[i], i, position)
        queue = queue.toMutableList().apply { removeAt(i) }
        player.removeMediaItem(i)
        queueEdited()
        return removed
    }

    fun restoreToQueue(r: RemovedTrack) {
        if (queue.isEmpty() || queue.size != player.mediaItemCount) return
        coordinator.endTransition()
        val i = r.index.coerceIn(0, queue.size)
        queue = queue.toMutableList().apply { add(i, r.track) }
        player.addMediaItem(i, toMediaItem(r.track))
        if (player.shuffleModeEnabled) {
            val order = queueOrder().toMutableList().apply { remove(i) }
            order.add(r.position.coerceIn(0, order.size), i)
            setPlayOrder(order)
        }
        queueEdited()
    }

    private fun setPlayOrder(order: List<Int>) {
        if (order.size == player.mediaItemCount) player.setShuffleOrder(DefaultShuffleOrder(order.toIntArray(), System.nanoTime()))
    }

    /** Dopo una modifica della coda: il deck di AutoMix la ricarica e si prepara il nuovo brano successivo. */
    private fun queueEdited() {
        standby?.player?.clearMediaItems()
        queueRevision++
        updateCurrent()
        prefetchNext()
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
        resetQueue(tracks)
        val start = startIndex.coerceIn(0, tracks.lastIndex)
        player.shuffleModeEnabled = shuffle
        player.setMediaItems(tracks.map { toMediaItem(it) }, start, positionMs.coerceAtLeast(0L))
        player.prepare()
        if (play) player.play() else player.pause()
        updateCurrent()
        AppLog.i("Audio", "Coda di ${tracks.size} brani, avvio da #$start (${tracks[start].title})")
    }

    /**
     * Dopo una modifica dei tag: aggiorna i brani della coda (titolo, copertina nella notifica).
     * Se il file del brano in riproduzione è stato riscritto, lo riapre alla stessa posizione.
     */
    fun replaceTracks(updated: Map<String, Track>, rewritten: Set<String>, restart: Boolean = false) {
        if (queue.isEmpty()) return
        coordinator.endTransition()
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
            t?.uri?.removePrefix("yt:")?.let { active.pins.remove(it) }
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
        coordinator.endTransition()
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
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val idx = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val db = if (Build.VERSION.SDK_INT >= 28) {
                am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, idx, DEVICE_TYPE)
            } else {
                // stima: la scala di Android copre circa 60 dB
                if (idx == 0) -60f else -60f * (1f - idx.toFloat() / max)
            }
            val gain = if (db.isFinite()) Math.pow(10.0, db.coerceIn(-80f, 0f) / 20.0) else 1.0
            standby?.processor?.listenVolume = gain
            eqProcessor.listenVolume = gain
        } catch (_: Throwable) {
            eqProcessor.listenVolume = 1.0
        }
    }

    private val DEVICE_TYPE: Int get() = when (outputMonitor.kind) {
        OutKind.Speaker -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        OutKind.Wired -> AudioDeviceInfo.TYPE_WIRED_HEADPHONES
        OutKind.Bluetooth -> AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        OutKind.Usb -> AudioDeviceInfo.TYPE_USB_HEADSET
        OutKind.Hdmi -> AudioDeviceInfo.TYPE_HDMI
        OutKind.Other -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    }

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
        private const val MOST_SPEED = 2.0
    }
}

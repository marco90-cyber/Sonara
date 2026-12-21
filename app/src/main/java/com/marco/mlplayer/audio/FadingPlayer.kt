package com.marco.mlplayer.audio

import android.os.Handler
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.marco.mlplayer.util.AppLog
import kotlin.math.PI
import kotlin.math.cos

/**
 * Player con dissolvenze brevi su play, pausa, salti e cambio brano a mano: niente "click" quando
 * l'onda viene tagliata a metà. È il player dato alla sessione multimediale, quindi le dissolvenze
 * valgono anche per notifica, cuffie e Bluetooth.
 *
 * La dissolvenza agisce sul volume di ExoPlayer (applicato dal mixer di Android con una sua rampa),
 * con una curva a S (coseno rialzato) che parte e arriva senza scalini.
 */
class FadingPlayer(
    private val exo: ExoPlayer,
    /** Dissolvenze attive. */
    private val enabled: () -> Boolean,
    /** Volume dell'app (0..1) su cui si applica la dissolvenza. */
    private val baseVolume: () -> Float,
) : ForwardingPlayer(exo) {

    private val handler = Handler(exo.applicationLooper)
    private var fade = 1f
    private var job: Runnable? = null

    /** Chiamata prima di un salto o di una coda nuova: AutoMix chiude il passaggio in corso. */
    var onUserSeek: () -> Unit = {}

    /** Cambio brano con sovrapposizione su un secondo deck (indice, posizione di partenza); false se non si può. */
    var crossSkip: (Int, Long) -> Boolean = { _, _ -> false }

    /** Durata totale (ms) della dissolvenza al cambio brano a mano; 0 = solo quella breve anti-click. */
    var skipFadeMs: () -> Int = { 0 }

    /** Accende il filtro del cambio brano: in uscita (passa-basso, aperto) o in ingresso (passa-alto, chiuso). */
    var skipFilterStart: (outgoing: Boolean) -> Unit = {}

    /** Livello del filtro: 1 = aperto, 0 = chiuso. */
    var skipFilterLevel: (Float) -> Unit = {}

    /** Spegne il filtro, riaprendolo del tutto. */
    var skipFilterOff: () -> Unit = {}

    private var filterJob: Runnable? = null
    private var leadJob: Runnable? = null

    private var skipOutActive = false
    private val pendingActions = mutableListOf<() -> Unit>()

    /** Ferma la dissolvenza senza toccare il volume (quando questo player diventa o smette di essere quello attivo). */
    fun resetFade() {
        cancel()
        fade = 1f
    }

    /** True mentre un nostro play() sta avviando il player (la dissolvenza la gestiamo noi). */
    private var inOwnCall = false

    init {
        // Se la riproduzione parte senza passare da qui (es. si sceglie un brano dalla lista) dopo una pausa
        // il volume potrebbe essere rimasto a zero: si sentirebbe il silenzio con i VU meter in movimento.
        exo.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady && !inOwnCall && (fade < 1f || job != null)) {
                    cancel()
                    fade = 1f
                    refreshVolume()
                }
            }
        })
    }

    /** True mentre il volume scende prima di una pausa (il player risulta ancora in riproduzione). */
    var pausing = false
        private set

    /** Riapplica il volume (dopo un cambio del volume dell'app). */
    fun refreshVolume() {
        exo.volume = (baseVolume() * fade).coerceIn(0f, 1f)
    }

    private fun cancel() {
        job?.let { handler.removeCallbacks(it) }
        job = null
        pausing = false
        skipOutActive = false
        pendingActions.clear()
        stopFilter()
    }

    /** Ferma ogni passaggio del filtro e lo riapre del tutto. */
    private fun stopFilter() {
        filterJob?.let { handler.removeCallbacks(it) }
        filterJob = null
        leadJob?.let { handler.removeCallbacks(it) }
        leadJob = null
        skipFilterOff()
    }

    /** Muove il filtro da [from] a [to] in [ms] (il passaggio di frequenza è già logaritmico). */
    private fun filterRamp(from: Float, to: Float, ms: Int, then: (() -> Unit)? = null) {
        filterJob?.let { handler.removeCallbacks(it) }
        val steps = (ms / STEP_MS).coerceAtLeast(1)
        var i = 0
        skipFilterLevel(from)
        val r = object : Runnable {
            override fun run() {
                i++
                skipFilterLevel(from + (to - from) * (i.toFloat() / steps))
                if (i < steps) {
                    handler.postDelayed(this, STEP_MS.toLong())
                } else {
                    filterJob = null
                    then?.invoke()
                }
            }
        }
        filterJob = r
        handler.post(r)
    }

    private fun ramp(to: Float, ms: Int, skip: Boolean = false, then: (() -> Unit)? = null) {
        if (!skip) { skipOutActive = false; pendingActions.clear(); stopFilter() }
        job?.let { handler.removeCallbacks(it) }
        val from = fade
        val steps = (ms / STEP_MS).coerceAtLeast(1)
        var i = 0
        val r = object : Runnable {
            override fun run() {
                i++
                val t = i.toFloat() / steps
                fade = from + (to - from) * (0.5 - 0.5 * cos(PI * t)).toFloat()
                refreshVolume()
                if (i < steps) {
                    handler.postDelayed(this, STEP_MS.toLong())
                } else {
                    fade = to
                    refreshVolume()
                    job = null
                    then?.invoke()
                }
            }
        }
        job = r
        handler.post(r)
    }

    /** Aspetta che il player suoni davvero (dopo un salto deve ricaricare), poi alza il volume. */
    private fun fadeInWhenReady(ms: Int, withFilter: Boolean = false) {
        job?.let { handler.removeCallbacks(it) }
        var waited = 0
        val r = object : Runnable {
            override fun run() {
                val ready = exo.playbackState == Player.STATE_READY && exo.isPlaying
                if (ready || waited >= READY_TIMEOUT_MS || !exo.playWhenReady) {
                    if (!ready) AppLog.w("Dissolvenza", "Brano non ancora pronto dopo $waited ms (stato=${exo.playbackState}, playWhenReady=${exo.playWhenReady})")
                    job = null
                    if (exo.playWhenReady) {
                        if (withFilter) filterRamp(0f, 1f, ms) { skipFilterOff() }
                        ramp(1f, ms, skip = withFilter)
                    } else {
                        fade = 1f
                        refreshVolume()
                        if (withFilter) stopFilter()
                    }
                } else {
                    waited += STEP_MS
                    handler.postDelayed(this, STEP_MS.toLong())
                }
            }
        }
        job = r
        handler.post(r)
    }

    private fun direct() {
        cancel()
        fade = 1f
        refreshVolume()
    }

    override fun play() {
        if (!enabled()) {
            direct()
            inOwnCall = true
            try { super.play() } finally { inOwnCall = false }
            return
        }
        pausing = false
        val resuming = !exo.playWhenReady
        if (resuming) { cancel(); fade = 0f; refreshVolume() }
        inOwnCall = true
        try { super.play() } finally { inOwnCall = false }
        if (resuming) fadeInWhenReady(FADE_IN_MS) else ramp(1f, FADE_IN_MS)
    }

    override fun pause() {
        if (!enabled() || !exo.isPlaying) { direct(); super.pause(); return }
        pausing = true
        ramp(0f, FADE_OUT_MS) {
            pausing = false
            exo.pause()
        }
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        if (playWhenReady) play() else pause()
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long) {
        onUserSeek()
        super.setMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        onUserSeek()
        super.setMediaItems(mediaItems, resetPosition)
    }

    private fun fadedSeek(action: () -> Unit) {
        onUserSeek()
        if (!enabled() || !exo.isPlaying) {
            if (!enabled()) direct()
            action()
            return
        }
        pausing = false
        ramp(0f, SEEK_OUT_MS) {
            action()
            fadeInWhenReady(SEEK_IN_MS)
        }
    }

    /**
     * Cambio brano a mano con dissolvenza lunga: il brano esce (volume giù e filtro verso i bassi), poi
     * il nuovo entra (volume su e filtro che si apre dagli alti). Più tocchi di fila si sommano.
     */
    private fun changedTrack(target: Int, startMs: Long, action: () -> Unit) {
        val total = skipFadeMs()
        if (total <= 0 || !enabled() || !exo.isPlaying) { fadedSeek(action); return }
        onUserSeek()
        if (!skipOutActive && crossSkip(target, startMs)) return
        pausing = false
        pendingActions += action
        if (skipOutActive) return
        skipOutActive = true
        val half = (total / 2).coerceAtLeast(200)
        AppLog.i("Dissolvenza", "Cambio brano a mano: esco in $half ms")
        skipFilterStart(true)
        // il filtro parte subito, il volume dopo: il sink lavora in anticipo sulla riproduzione
        filterRamp(1f, 0f, LEAD_MS + (half * 0.9f).toInt())
        val startVolume = Runnable {
            leadJob = null
            ramp(0f, half, skip = true) {
                skipOutActive = false
                val actions = pendingActions.toList()
                pendingActions.clear()
                filterJob?.let { handler.removeCallbacks(it) }
                filterJob = null
                // il nuovo brano parte con il passa-alto chiuso (sottile) e si apre quando suona
                skipFilterStart(false)
                skipFilterLevel(0f)
                awaitNewTrack(half)
                actions.forEach { it() }
            }
        }
        leadJob = startVolume
        handler.postDelayed(startVolume, LEAD_MS.toLong())
    }

    /** Aspetta che il player riporti il nuovo brano (o scade il tempo), poi alza il volume. */
    private fun awaitNewTrack(inMs: Int) {
        var finished = false
        lateinit var trigger: Player.Listener
        val finish = object : Runnable {
            override fun run() {
                if (finished) return
                finished = true
                AppLog.i("Dissolvenza", "Nuovo brano segnalato, stato=${exo.playbackState}, pronto=${exo.isPlaying}")
                exo.removeListener(trigger)
                handler.removeCallbacks(this)
                fadeInWhenReady(inMs, withFilter = true)
            }
        }
        trigger = object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                handler.post(finish)
            }
        }
        exo.addListener(trigger)
        handler.postDelayed(finish, NEW_TRACK_TIMEOUT_MS.toLong())
    }

    override fun seekTo(positionMs: Long) = fadedSeek { super.seekTo(positionMs) }
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) =
        if (mediaItemIndex != exo.currentMediaItemIndex && mediaItemIndex in 0 until exo.mediaItemCount)
            changedTrack(mediaItemIndex, positionMs) { super.seekTo(mediaItemIndex, positionMs) }
        else fadedSeek { super.seekTo(mediaItemIndex, positionMs) }
    override fun seekToDefaultPosition() = fadedSeek { super.seekToDefaultPosition() }
    override fun seekToDefaultPosition(mediaItemIndex: Int) =
        if (mediaItemIndex != exo.currentMediaItemIndex && mediaItemIndex in 0 until exo.mediaItemCount)
            changedTrack(mediaItemIndex, 0L) { super.seekToDefaultPosition(mediaItemIndex) }
        else fadedSeek { super.seekToDefaultPosition(mediaItemIndex) }
    override fun seekBack() = fadedSeek { super.seekBack() }
    override fun seekForward() = fadedSeek { super.seekForward() }
    override fun seekToNext() =
        if (exo.hasNextMediaItem()) changedTrack(exo.nextMediaItemIndex, 0L) { super.seekToNext() } else fadedSeek { super.seekToNext() }
    override fun seekToPrevious() =
        if (exo.hasPreviousMediaItem() && exo.currentPosition <= exo.maxSeekToPreviousPosition)
            changedTrack(exo.previousMediaItemIndex, 0L) { super.seekToPrevious() }
        else fadedSeek { super.seekToPrevious() }
    override fun seekToNextMediaItem() =
        if (exo.hasNextMediaItem()) changedTrack(exo.nextMediaItemIndex, 0L) { super.seekToNextMediaItem() } else fadedSeek { super.seekToNextMediaItem() }
    override fun seekToPreviousMediaItem() =
        if (exo.hasPreviousMediaItem()) changedTrack(exo.previousMediaItemIndex, 0L) { super.seekToPreviousMediaItem() } else fadedSeek { super.seekToPreviousMediaItem() }

    companion object {
        private const val STEP_MS = 10
        private const val FADE_IN_MS = 220
        private const val FADE_OUT_MS = 140
        private const val SEEK_OUT_MS = 60
        private const val SEEK_IN_MS = 160
        private const val READY_TIMEOUT_MS = 2000
        private const val NEW_TRACK_TIMEOUT_MS = 1500
        private const val LEAD_MS = 250
    }
}

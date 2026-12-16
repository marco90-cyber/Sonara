package com.marco.mlplayer.audio

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.marco.mlplayer.ai.PcmDecoder
import com.marco.mlplayer.connect.Connect
import com.marco.mlplayer.data.Settings
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.util.Net
import com.marco.mlplayer.yt.Yt
import com.marco.mlplayer.yt.YtDataSource
import com.marco.mlplayer.yt.YtDownloads
import com.marco.mlplayer.yt.YtOverrides
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * AutoMix: passaggio tra un brano e il successivo sovrapposti e, quando i tempi sono vicini, a ritmo.
 *
 * Il player principale resta l'unico che la sessione e l'interfaccia conoscono. Poco prima della fine un
 * secondo player riprende il brano uscente nello stesso punto (muto, per allinearsi), prende il suo posto
 * e lo sfuma mentre il principale salta al brano successivo e sale di volume.
 */
@OptIn(UnstableApi::class)
class AutoMix(
    private val app: Application,
    private val settings: Settings,
    private val player: ExoPlayer,
    private val controls: FadingPlayer,
) {
    private enum class State { Idle, Arming, Mixing }

    private val handler = Handler(Looper.getMainLooper())
    private val analysis = Executors.newSingleThreadExecutor { r -> Thread(r, "automix").apply { priority = Thread.MIN_PRIORITY } }
    private val cache = HashMap<String, Beats?>()
    private val pending = HashSet<String>()

    private var state = State.Idle
    private var tail: ExoPlayer? = null
    private var plan: MixPlan? = null
    /** Coppia di brani (id uscente, id entrante) a cui si riferisce il lavoro in corso. */
    private var pair: Pair<String, String>? = null
    private var mixStartedAt = 0L
    private var synced = false
    private var ownSeek = false
    private var speed = 1f
    /** Coppia per cui il passaggio non è riuscito: non si riprova. */
    private var failed: Pair<String, String>? = null

    /** Con le uscite dirette il secondo player non può suonare insieme al primo. */
    private val usable: Boolean
        get() = settings.autoMix && !settings.bitPerfect && !settings.usbExclusive && !settings.directOutput &&
            Connect.active == null && player.repeatMode != Player.REPEAT_MODE_ONE

    private val tick = object : Runnable {
        override fun run() {
            step()
            if (player.isPlaying || state != State.Idle) handler.postDelayed(this, if (state == State.Idle) 250 else 40)
        }
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) { handler.removeCallbacks(tick); handler.post(tick) }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) abort()
            }

            /** Salto o cambio brano deciso da altri: il passaggio si annulla. */
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (!ownSeek && state != State.Idle) abort()
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED && state == State.Arming) abort()
            }
        })
    }

    /** Ferma il passaggio in corso e rimette il volume pieno. */
    fun abort() {
        if (state == State.Idle && tail == null) return
        state = State.Idle
        tail?.release()
        tail = null
        plan = null
        controls.setMixGain(1f)
    }

    private fun fail(why: String) {
        AppLog.w("AutoMix", "Passaggio annullato: $why")
        failed = pair
        abort()
    }

    private fun step() {
        if (!usable) { abort(); return }
        when (state) {
            State.Idle -> idle()
            State.Arming -> arming()
            State.Mixing -> mixing()
        }
    }

    private fun idle() {
        if (!player.isPlaying) return
        val next = player.nextMediaItemIndex
        val duration = player.duration
        if (next == C.INDEX_UNSET || duration == C.TIME_UNSET || duration < MIN_TRACK_MS) return
        val a = player.currentMediaItem ?: return
        val b = player.getMediaItemAt(next)
        val uriA = a.localConfiguration?.uri ?: return
        val uriB = b.localConfiguration?.uri ?: return
        val pos = player.currentPosition
        if (pos < duration - LOOKAHEAD_MS) return
        val tailStart = (duration - SEGMENT_MS).coerceAtLeast(0)
        val keyA = "tail:$uriA"
        val keyB = "head:$uriB"
        analyzeLater(keyA, uriA, tailStart)
        analyzeLater(keyB, uriB, 0)
        val ready = keyA in cache && keyB in cache
        // se l'analisi non arriva in tempo si fa la dissolvenza semplice
        if (!ready && pos < duration - DEADLINE_MS) return
        val p = BeatAnalysis.plan(duration, cache[keyA], tailStart, cache[keyB])
        if (pos < p.startMs - PREPARE_MS) return
        // troppo tardi (es. salto quasi alla fine): niente mix
        if (pos > p.startMs + p.overlapMs / 2) return
        plan = if (pos > p.startMs - SYNC_MS) p.copy(startMs = pos + SYNC_MS) else p
        if (failed == a.mediaId to b.mediaId) return
        pair = a.mediaId to b.mediaId
        synced = false
        speed = 1f
        tail = newTail().also {
            it.setMediaItem(MediaItem.Builder().setUri(uriA).setMediaId(a.mediaId).build(), plan!!.startMs - SYNC_MS)
            it.volume = 0f
            it.prepare()
        }
        state = State.Arming
        AppLog.i("AutoMix", "Preparo il passaggio: inizio ${p.startMs / 1000} s, durata ${p.overlapMs / 1000} s, " +
            if (p.matched) "a ritmo (velocità ${"%.3f".format(p.speedA)})" else "dissolvenza")
    }

    private fun arming() {
        val p = plan ?: return abort()
        val t = tail ?: return abort()
        val pos = player.currentPosition
        if (t.playerError != null) return fail("secondo player: ${t.playerError?.errorCodeName}")
        if (pos < p.startMs - SYNC_MS) return
        if (!t.playWhenReady) {
            t.seekTo(pos + START_LATENCY_MS)
            t.play()
            return
        }
        // allineamento (muto) del secondo player al principale
        if (!synced && t.isPlaying && pos < p.startMs - 350) {
            val drift = pos - t.currentPosition
            if (abs(drift) > 30) t.seekTo(t.currentPosition + 2 * drift)
            synced = true
        }
        if (pos < p.startMs) return
        if (!t.isPlaying) return fail("secondo player non pronto in tempo")
        val next = player.nextMediaItemIndex
        if (next == C.INDEX_UNSET || player.getMediaItemAt(next).mediaId != pair?.second) return abort()
        t.volume = settings.volume
        controls.setMixGain(0f)
        ownSeek = true
        player.seekTo(next, p.inMs)
        // l'avviso del salto arriva in un messaggio successivo
        handler.post { ownSeek = false }
        mixStartedAt = 0L
        state = State.Mixing
    }

    private fun mixing() {
        val p = plan ?: return abort()
        val t = tail ?: return abort()
        // il brano entrante sta ancora caricando: intanto continua quello uscente
        if (!player.isPlaying) return
        if (mixStartedAt == 0L) mixStartedAt = player.currentPosition
        val x = ((player.currentPosition - mixStartedAt).toFloat() / p.overlapMs).coerceIn(0f, 1f)
        // dissolvenza a potenza costante
        controls.setMixGain(sin(x * PI.toFloat() / 2))
        t.volume = settings.volume * cos(x * PI.toFloat() / 2)
        if (p.matched) {
            // si va al tempo di B nel primo quarto, poi piccole correzioni per tenere i battiti insieme
            val base = 1f + (p.speedA - 1f) * (x * 4).coerceAtMost(1f)
            val fix = (BeatAnalysis.phaseError(p, t.currentPosition, player.currentPosition) * 0.12).coerceIn(-0.03, 0.03)
            val s = base * (1f + fix.toFloat())
            if (abs(s - speed) > 0.006f) {
                speed = s
                t.playbackParameters = PlaybackParameters(s)
            }
        }
        if (x >= 1f || t.playbackState == Player.STATE_ENDED && x > 0.5f) abort()
    }

    private fun newTail(): ExoPlayer {
        val processor = EqAudioProcessor(Analyzer()).apply {
            outputBits = 16
            setSettings(settings.dsp)
        }
        val factory = object : DefaultRenderersFactory(app) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<AudioProcessor>(processor)).build()
        }
        factory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        return ExoPlayer.Builder(app, factory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(YtDataSource.factory(app, settings.cacheMb)))
            // il focus audio resta al player principale
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
    }

    private fun analyzeLater(key: String, uri: Uri, startMs: Long) {
        if (key in cache || !pending.add(key)) return
        analysis.execute {
            val result = runCatching { BeatAnalysis.analyze(decode(uri, startMs), PCM_RATE) }
                .onFailure { AppLog.w("AutoMix", "Analisi non riuscita: ${it.message}") }.getOrNull()
            handler.post {
                if (cache.size > 40) cache.clear()
                cache[key] = result
                pending.remove(key)
                result?.let { AppLog.d("AutoMix", "$key: ${"%.1f".format(it.bpm)} BPM") }
            }
        }
    }

    private fun decode(uri: Uri, startMs: Long): FloatArray {
        var target = uri
        var headers: Map<String, String>? = null
        if (uri.scheme == "yt") {
            val id = uri.schemeSpecificPart.orEmpty()
            val local = if (YtOverrides.has(id)) null else YtDownloads.fileUri(id)
            if (local != null) target = local
            else {
                // il flusso più leggero basta per trovare il ritmo
                target = Uri.parse(Yt.resolve(id, preferMp4 = true, quality = 2).url)
                headers = mapOf("User-Agent" to Net.BROWSER_UA)
            }
        }
        return PcmDecoder.decodeSegment(app, target, headers, startMs, SEGMENT_MS)
    }

    private companion object {
        const val PCM_RATE = 16_000
        const val SEGMENT_MS = 30_000L
        const val MIN_TRACK_MS = 60_000L
        /** Quando si iniziano ad analizzare i due brani. */
        const val LOOKAHEAD_MS = 75_000L
        /** Oltre questo punto non si aspetta più l'analisi. */
        const val DEADLINE_MS = 25_000L
        const val PREPARE_MS = 8_000L
        const val SYNC_MS = 1_800L
        const val START_LATENCY_MS = 120L
    }
}

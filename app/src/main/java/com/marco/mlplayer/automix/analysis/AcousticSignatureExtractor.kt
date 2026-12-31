// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.analysis

import android.content.Context
import android.os.Process
import com.marco.mlplayer.automix.PlayableTrack
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.yt.Yt
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Decodes and analyses the intro and outro of a stream once, off the main
 * thread, two streams at a time. Callers poll [signature] / [isSettled]: a
 * stream that fails or times out settles with no signature, and the planner
 * then picks a plain fade instead of inventing a tempo or key.
 */
class AcousticSignatureExtractor(
    context: Context,
    /** Tempi delle righe cantate (inizio e fine) dal testo sincronizzato; null se non c'è. */
    private val lyricLines: suspend (PlayableTrack, Long) -> List<VocalSpan>?,
) {
    private val attempts = ConcurrentHashMap<String, Int>()
    private val retryAt = ConcurrentHashMap<String, Long>()
    private val store = AcousticSignatureStore(File(context.filesDir, "automix"))
    private val scope = CoroutineScope(
        SupervisorJob() + // Sonara: due brani insieme e priorità quasi normale (in background Android li rallenta molto).
        Executors.newFixedThreadPool(4) { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                runnable.run()
            }, "AutoMixAnalysis")
        }.asCoroutineDispatcher(),
    )
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()

    fun signature(key: String): AcousticSignature? = store.get(key)

    /** True once [key] is analysed or has failed; false while pending or never requested. */
    fun isSettled(key: String): Boolean = key in failed || store.get(key) != null

    fun request(key: String, track: PlayableTrack, input: AnalysisInput, windowMs: Long = WINDOW_MS) {
        forgiveOld(key)
        if (key in failed || key in inFlight || store.get(key) != null) return
        if (System.currentTimeMillis() < (retryAt[key] ?: 0L)) return
        if (!inFlight.add(key)) return
        scope.launch {
            try {
                val signature = withTimeoutOrNull(if (windowMs > WINDOW_MS) DJ_ANALYSIS_TIMEOUT_MS else ANALYSIS_TIMEOUT_MS) {
                    analyze(key, track, input, windowMs)
                }
                if (signature != null) {
                    store.put(signature)
                } else {
                    AppLog.w(TAG, "Analisi di '${track.title}' non riuscita (tempo scaduto o audio vuoto)")
                    markFailed(key, input)
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                AppLog.w(TAG, "Analisi di '${track.title}' non riuscita", error)
                markFailed(key, input)
            } finally {
                inFlight -= key
            }
        }
    }

    /** Una rete lenta non deve condannare il brano: si riprova fino a [MAX_ATTEMPTS] volte. */
    private fun markFailed(key: String, input: AnalysisInput) {
        // il link di YouTube può essere scaduto o rifiutato: al prossimo giro se ne chiede uno nuovo
        val uri = input.dataSpec.uri
        val count = attempts.merge(key, 1, Int::plus)!!
        if (uri.scheme == "yt") {
            val id = uri.schemeSpecificPart.orEmpty()
            // rileggere lo script di YouTube rallenta anche il brano che sta per partire: solo se il link nuovo non basta
            if (count == 1) Yt.forget(id) else Yt.invalidate(id)
        }
        retryAt[key] = System.currentTimeMillis() + count * RETRY_DELAY_MS
        if (count >= MAX_ATTEMPTS) failed += key
    }

    /** Dopo un po' un brano dato per perso si può riprovare (la rete può essere tornata). */
    private fun forgiveOld(key: String) {
        if (key in failed && System.currentTimeMillis() > (retryAt[key] ?: 0L) + FORGIVE_MS) {
            failed -= key
            attempts -= key
        }
    }

    private fun window(window: PcmWindowDecoder.Window, dj: Boolean): WindowAnalysis {
        // la decodifica è già a circa 11 kHz, come in LastWave
        return TrackAnalyzer.analyze(window.pcm, window.sampleRate, window.startMs, dj)
    }

    private suspend fun analyze(key: String, track: PlayableTrack, input: AnalysisInput, windowMs: Long): AcousticSignature? {
        val started = System.currentTimeMillis()
        val durationMs = PcmWindowDecoder(input).use { it.durationMs }.takeIf { it > 0L } ?: track.durationMs ?: return null
        val dj = windowMs > WINDOW_MS
        val lastAttempt = (attempts[key] ?: 0) >= MAX_ATTEMPTS - 1
        suspend fun read(name: String, from: Long): WindowAnalysis? = PcmWindowDecoder(input).use { decoder ->
            val begun = System.currentTimeMillis()
            val decoded = decoder.decode(from, windowMs) ?: return null
            val got = (decoded.startMs - from + decoded.pcm.size * 1000.0 / decoded.sampleRate).toLong()
            val expected = minOf(windowMs, durationMs - from)
            if (got < expected * 9 / 10 - 2_000 && !lastAttempt) throw IOException("audio incompleto: $got di $expected ms")
            val read = System.currentTimeMillis()
            window(decoded, dj).also {
                AppLog.i(TAG, "'${track.title}' $name: lettura ${read - begun} ms, calcolo ${System.currentTimeMillis() - read} ms")
            }
        }
        // inizio, fine e testo insieme
        val signature = coroutineScope {
            val vocals = async(Dispatchers.IO) { vocalSpans(track, durationMs) }
            val intro = async { read("inizio", 0L) }
            val outro = async { read("fine", (durationMs - windowMs).coerceAtLeast(0L)) }
            val introResult = intro.await()
            val outroResult = outro.await()
            if (introResult == null && outroResult == null) {
                vocals.cancel()
                null
            } else {
                AcousticSignature(
                    key = key,
                    durationMs = durationMs,
                    intro = introResult,
                    outro = outroResult,
                    vocals = vocals.await(),
                )
            }
        } ?: return null
        AppLog.i(
            TAG,
            "'${track.title}' in ${System.currentTimeMillis() - started}ms: " +
                "intro=${signature.intro?.describe()} outro=${signature.outro?.describe()} " +
                "vocals=${signature.vocals?.size ?: "unknown"}",
        )
        return signature
    }

    /** Synced lyric lines are the only vocal evidence trusted; audio-only guesses were noise. */
    private suspend fun vocalSpans(track: PlayableTrack, durationMs: Long): List<VocalSpan>? =
        runCatching { lyricLines(track, durationMs) }.getOrNull()

    private fun WindowAnalysis.describe(): String =
        "[${grid?.let { "%.1fbpm c=%.2f bar=%.2f".format(it.bpm, it.confidence, it.barConfidence) } ?: "no-grid"} " +
            "key=${camelotKey ?: "?"}(${"%.2f".format(keyConfidence)}) " +
            "audible=${audibleStartMs}..${audibleEndMs} $ending${fadeStartMs?.let { "@$it" } ?: ""} $intro]"

    companion object {
        const val WINDOW_MS = 40_000L
        /** Modalità DJ sui brani normali: bastano per 24 battute. */
        const val DJ_WINDOW_MS = 60_000L
        /** Modalità DJ sugli Extended Mix: 64 battute a 120-128 BPM sono circa due minuti. */
        const val DJ_LONG_WINDOW_MS = 135_000L
        private const val DJ_LONG_TRACK_MS = 285_000L

        /** Quanto analizzare all'inizio e alla fine: gli intro e outro lunghi li hanno solo gli Extended Mix. */
        fun djWindowMs(title: String, durationMs: Long?): Long {
            val extended = title.contains("extended", ignoreCase = true) || title.contains("club mix", ignoreCase = true)
            return if (extended || (durationMs ?: 0L) >= DJ_LONG_TRACK_MS) DJ_LONG_WINDOW_MS else DJ_WINDOW_MS
        }
        private const val DJ_ANALYSIS_TIMEOUT_MS = 150_000L
        private const val ANALYSIS_TIMEOUT_MS = 60_000L
        private const val MAX_ATTEMPTS = 3
        private const val FORGIVE_MS = 60_000L
        private const val RETRY_DELAY_MS = 8_000L
        private const val TAG = "AutoMixAnalysis"
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.analysis

import android.content.Context
import android.os.Process
import com.marco.mlplayer.automix.PlayableTrack
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.yt.Yt
import java.io.File
import com.marco.mlplayer.automix.engine.KickTap
import com.marco.mlplayer.automix.engine.KickTiming
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    /** Il capo del brano letto per primo, mentre si aspetta l'altro: se il passaggio è vicino basta quello. */
    private val early = ConcurrentHashMap<String, AcousticSignature>()

    fun signature(key: String): AcousticSignature? = store.get(key) ?: early[key]

    private fun isComplete(key: String): Boolean = store.get(key)?.let { it.intro != null && it.outro != null } == true

    /** True once [key] is analysed or has failed; false while pending or never requested. */
    fun isSettled(key: String): Boolean = key in failed || store.get(key) != null

    fun request(key: String, track: PlayableTrack, input: AnalysisInput, windowMs: Long = WINDOW_MS) {
        forgiveOld(key)
        // un'analisi rimasta a metà (rete caduta) si riprova, non resta così per sempre
        if (key in failed || key in inFlight || isComplete(key)) return
        if (System.currentTimeMillis() < (retryAt[key] ?: 0L)) return
        if (!inFlight.add(key)) return
        scope.launch {
            try {
                val signature = withTimeoutOrNull(if (windowMs > WINDOW_MS) DJ_ANALYSIS_TIMEOUT_MS else ANALYSIS_TIMEOUT_MS) {
                    analyze(key, track, input, windowMs)
                }
                if (signature != null) {
                    store.put(signature)
                    // manca un capo: si usa quello che c'è e si riprova ancora un paio di volte
                    if (!isComplete(key)) markFailed(key, input)
                } else {
                    AppLog.w(TAG, "Analisi di '${track.title}' non riuscita (tempo scaduto o audio vuoto)")
                    markFailed(key, input)
                }
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                AppLog.w(TAG, "Analisi di '${track.title}' non riuscita", error)
                markFailed(key, input)
            } finally {
                early -= key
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
        // se almeno un capo c'è, non si scarica di nuovo il brano ogni minuto
        if (store.get(key) != null) return
        if (key in failed && System.currentTimeMillis() > (retryAt[key] ?: 0L) + FORGIVE_MS) {
            failed -= key
            attempts -= key
        }
    }

    /** Solo per il log: distanza della cassa dalla griglia, da confrontare con quella misurata durante il passaggio. */
    private fun kickOffset(w: PcmWindowDecoder.Window, a: WindowAnalysis): String {
        val grid = a.grid ?: return "?"
        val tap = KickTap().apply { enabled = true }
        val size = minOf(w.pcm.size, w.sampleRate * 30)
        val buffer = ByteBuffer.allocate(size * 4).order(ByteOrder.nativeOrder())
        buffer.asFloatBuffer().put(w.pcm, 0, size)
        tap.process(buffer, 1, w.sampleRate, (w.startMs * 1000).toLong())
        return KickTiming.offsetMs(tap.onsetsSince(0L), grid)?.let { "%.0f".format(it) } ?: "?"
    }

    private suspend fun analyze(key: String, track: PlayableTrack, input: AnalysisInput, windowMs: Long): AcousticSignature? {
        val started = System.currentTimeMillis()
        val durationMs = PcmWindowDecoder(input).use { it.durationMs }.takeIf { it > 0L } ?: track.durationMs ?: return null
        val dj = windowMs > WINDOW_MS
        val lastAttempt = (attempts[key] ?: 0) >= MAX_ATTEMPTS - 1
        suspend fun read(name: String, from: Long): TrackAnalyzer.Reading? = PcmWindowDecoder(input).use { decoder ->
            val begun = System.currentTimeMillis()
            val decoded = decoder.decode(from, windowMs) ?: return null
            val got = (decoded.startMs - from + decoded.pcm.size * 1000.0 / decoded.sampleRate).toLong()
            val expected = minOf(windowMs, durationMs - from)
            if (got < expected * 9 / 10 - 2_000 && !lastAttempt) throw IOException("audio incompleto: $got di $expected ms, ${decoder.lastError?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "nessun errore di rete"}")
            // un pezzetto non basta: meglio nessuna analisi che una sbagliata ricordata per sempre
            if (got < expected / 2) return null
            val read = System.currentTimeMillis()
            TrackAnalyzer.read(decoded.pcm, decoded.sampleRate, decoded.startMs, dj).also {
                AppLog.i(TAG, "'${track.title}' $name: lettura ${read - begun} ms, calcolo ${System.currentTimeMillis() - read} ms, cassa a ${kickOffset(decoded, it.analysis)} ms dalla griglia")
            }
        }
        // inizio, fine e testo insieme
        val signature = coroutineScope {
            val vocals = async(Dispatchers.IO) { vocalSpans(track, durationMs) }
            fun ready(intro: WindowAnalysis?, outro: WindowAnalysis?) {
                if (intro != null || outro != null) early.putIfAbsent(key, AcousticSignature(key = key, durationMs = durationMs, intro = intro, outro = outro, vocals = null))
            }
            val intro = async { read("inizio", 0L).also { ready(it?.analysis, null) } }
            val outro = async { read("fine", (durationMs - windowMs).coerceAtLeast(0L)).also { ready(null, it?.analysis) } }
            val introResult = intro.await()
            val outroResult = outro.await()
            if (introResult == null && outroResult == null) {
                vocals.cancel()
                null
            } else {
                val both = TwoEnds.reconcile(introResult, outroResult)
                both.note?.let { AppLog.i(TAG, "'${track.title}' inizio e fine confrontati: $it") }
                AcousticSignature(
                    key = key,
                    durationMs = durationMs,
                    intro = both.intro?.analysis,
                    outro = both.outro?.analysis,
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
        const val WINDOW_MS = 60_000L
        /** Modalità DJ sui brani normali: 32 battute più quelle attorno, per capire in che parte del brano si è. */
        const val DJ_WINDOW_MS = 80_000L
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

// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.analysis

import android.content.Context
import android.os.Process
import android.util.Log
import com.marco.mlplayer.automix.PlayableTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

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
    private val store = AcousticSignatureStore(File(context.filesDir, "automix"))
    private val scope = CoroutineScope(
        SupervisorJob() + // Sonara: due brani insieme e priorità quasi normale (in background Android li rallenta molto).
        Executors.newFixedThreadPool(2) { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_LESS_FAVORABLE)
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
        if (key in failed || key in inFlight || store.get(key) != null) return
        if (!inFlight.add(key)) return
        scope.launch {
            try {
                val signature = withTimeoutOrNull(if (windowMs > WINDOW_MS) DJ_ANALYSIS_TIMEOUT_MS else ANALYSIS_TIMEOUT_MS) {
                    analyze(key, track, input, windowMs)
                }
                if (signature != null) store.put(signature) else failed += key
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w(TAG, "Analysis failed for '${track.title}'", error)
                failed += key
            } finally {
                inFlight -= key
            }
        }
    }

    private suspend fun analyze(key: String, track: PlayableTrack, input: AnalysisInput, windowMs: Long): AcousticSignature? {
        val started = System.currentTimeMillis()
        val signature = PcmWindowDecoder(input).use { decoder ->
            val durationMs = decoder.durationMs.takeIf { it > 0L } ?: track.durationMs ?: return null
            // il testo sincronizzato si scarica mentre si decodifica
            val vocals = scope.async(Dispatchers.IO) { vocalSpans(track, durationMs) }
            val intro = decoder.decode(0L, windowMs)?.let { TrackAnalyzer.analyze(it.pcm, it.sampleRate, it.startMs, dj = windowMs > WINDOW_MS) }
            val outroStart = (durationMs - windowMs).coerceAtLeast(0L)
            val outro = decoder.decode(outroStart, windowMs)?.let { TrackAnalyzer.analyze(it.pcm, it.sampleRate, it.startMs, dj = windowMs > WINDOW_MS) }
            if (intro == null && outro == null) {
                vocals.cancel()
                return null
            }
            AcousticSignature(
                key = key,
                durationMs = durationMs,
                intro = intro,
                outro = outro,
                vocals = vocals.await(),
            )
        }
        Log.i(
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
        /** Modalità DJ: 64 battute a 120-128 BPM sono circa due minuti. */
        const val DJ_WINDOW_MS = 140_000L
        private const val DJ_ANALYSIS_TIMEOUT_MS = 90_000L
        private const val ANALYSIS_TIMEOUT_MS = 30_000L
        private const val TAG = "AutoMixAnalysis"
    }
}

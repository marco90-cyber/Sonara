package com.marco.mlplayer.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import com.marco.mlplayer.automix.analysis.AnalysisInput
import com.marco.mlplayer.automix.analysis.PcmWindowDecoder
import com.marco.mlplayer.data.Settings
import com.marco.mlplayer.data.Track
import com.marco.mlplayer.util.AppLog
import com.marco.mlplayer.yt.Yt
import com.marco.mlplayer.yt.YtDataSource
import com.marco.mlplayer.yt.YtDownloads
import com.marco.mlplayer.yt.YtOverrides
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Forma d'onda del brano per la barra di avanzamento. Si calcola una volta, dal flusso più leggero (circa 1,5 MB per
 * 4 minuti), e resta su disco: i riascolti la mostrano subito e senza rete.
 */
class TrackWaves(private val context: Context, private val settings: Settings, private val scope: CoroutineScope) {
    class Wave(val trackId: String, val bars: FloatArray)

    private var wave by mutableStateOf<Wave?>(null)
    private var job: Job? = null
    private var wanted = ""
    private var ahead: Job? = null
    private var prepared = ""

    init {
        scope.launch(Dispatchers.IO) { File(context.cacheDir, "wave").deleteRecursively() }
    }

    /** Le barre del brano; null se non ci sono (allora resta la barra semplice). */
    fun of(trackId: String): FloatArray? = wave?.takeIf { it.trackId == trackId }?.bars

    /** Prepara la forma d'onda del brano mostrato nel lettore. Dal thread principale. */
    fun request(t: Track, durationMs: Long) {
        val source = sourceOf(t)
        val key = "${t.id}|$source|${settings.waveMode}"
        if (key == wanted && (of(t.id) != null || job?.isActive == true)) return
        wanted = key
        job?.cancel()
        // era in preparazione: ora serve subito
        if (source == prepared) ahead?.cancel()
        wave = null
        if (settings.waveMode == OFF || durationMs !in 1L..MAX_MS) return
        job = scope.launch {
            try {
                try {
                    load(t, source, durationMs)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // YouTube a volte rifiuta il primo link (403): più tardi se ne usa uno nuovo
                    AppLog.d(TAG, "Forma d'onda di «${t.title}»: riprovo (${e.message})")
                    delay(RETRY_DELAY_MS)
                    if (source.startsWith("yt:")) Yt.forget(source.removePrefix("yt:"))
                    load(t, source, durationMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLog.w(TAG, "Forma d'onda di «${t.title}» non riuscita: ${e.message}")
                // se nel frattempo il brano è cambiato, non si tocca quello nuovo
                if (key == wanted) wave = null
            }
        }
    }

    /** Quando l'onda del brano mostrato è pronta si prepara quella del [t] dopo: al cambio c'è già. */
    fun prepare(t: Track?) {
        if (t == null || settings.waveMode == OFF || t.durationMs !in 1L..MAX_MS) return
        val source = sourceOf(t)
        if (source == prepared) return
        prepared = source
        ahead?.cancel()
        ahead = scope.launch {
            // prima quella che si vede
            job?.join()
            delay(PREPARE_DELAY_MS)
            try {
                val done = withContext(Dispatchers.IO) { !fileOf(source).exists() && allowed(source) }
                if (done) compute(source, t.durationMs) {}
            } catch (e: CancellationException) {
                prepared = ""
                throw e
            } catch (e: Throwable) {
                prepared = ""
                AppLog.d(TAG, "Forma d'onda di «${t.title}» non preparata: ${e.message}")
            }
        }
    }

    private fun sourceOf(t: Track) = if (t.uri.startsWith("yt:")) "yt:" + YtOverrides.target(t.uri.removePrefix("yt:")) else t.uri

    private fun fileOf(source: String) = File(File(context.cacheDir, FOLDER), source.replace(Regex("[^A-Za-z0-9_-]"), "_").takeLast(80))

    private suspend fun load(t: Track, source: String, durationMs: Long) {
        val saved = withContext(Dispatchers.IO) { runCatching { WaveBars.fromBytes(fileOf(source).readBytes()) }.getOrNull() }
        if (saved != null) { wave = Wave(t.id, saved); return }
        // prima il brano: la forma d'onda aspetta che il flusso sia partito, e non parte affatto sui salti rapidi
        delay(START_DELAY_MS)
        if (!withContext(Dispatchers.IO) { allowed(source) }) return
        val began = SystemClock.elapsedRealtime()
        val bars = compute(source, durationMs) { wave = Wave(t.id, it) }
        wave = Wave(t.id, bars)
        AppLog.d(TAG, "Forma d'onda di «${t.title}» in ${SystemClock.elapsedRealtime() - began} ms")
    }

    /**
     * Legge il brano in [PARTS] pezzi insieme, dal flusso più leggero, e di ognuno solo un assaggio ogni secondo e
     * mezzo: per disegnare 120 barre basta e avanza. [onProgress] riceve le barre via via che arrivano.
     */
    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun compute(source: String, durationMs: Long, onProgress: (FloatArray) -> Unit): FloatArray {
        val bars = WaveBars(durationMs)
        val uri = if (source.startsWith("yt:")) Uri.parse("$source#low") else Uri.parse(source)
        val factory = YtDataSource.factory(context, settings.cacheMb)
        val every = bars.everyMs
        // i pezzi cominciano su una barra, così gli assaggi cadono uguali
        val step = (durationMs / PARTS / every + 1) * every
        onProgress(bars.heights())
        coroutineScope {
            val shown = launch {
                while (true) {
                    delay(SHOW_EVERY_MS)
                    onProgress(bars.heights())
                }
            }
            (0 until PARTS).map { it * step }.filter { it < durationMs }.map { from ->
                async(Dispatchers.IO) {
                    PcmWindowDecoder(AnalysisInput(factory, DataSpec.Builder().setUri(uri).build())).use { decoder ->
                        decoder.energy(from, minOf(from + step, durationMs), { WaveBars.wants(it, from, every) }, bars::addEnergy)
                    }
                }
            }.awaitAll()
            shown.cancel()
        }
        val heights = bars.heights()
        withContext(Dispatchers.IO) {
            val file = fileOf(source)
            file.parentFile?.mkdirs()
            file.writeBytes(WaveBars.toBytes(heights))
        }
        return heights
    }

    /** Con i dati mobili solo se richiesto; un brano scaricato non usa la rete. */
    private fun allowed(source: String): Boolean {
        if (settings.waveMode == ALWAYS || !source.startsWith("yt:")) return true
        val metered = runCatching { context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered }.getOrDefault(true)
        return !metered || YtDownloads.fileUri(source.removePrefix("yt:")) != null
    }

    companion object {
        const val OFF = 0
        const val WIFI = 1
        const val ALWAYS = 2
        private const val TAG = "Onda"
        /** Cambia nome quando le onde salvate prima non sono più buone (nella 1.0.167 mancava l'inizio). */
        private const val FOLDER = "wave2"
        private const val START_DELAY_MS = 600L
        private const val PREPARE_DELAY_MS = 5_000L
        private const val SHOW_EVERY_MS = 250L
        private const val PARTS = 4
        private const val RETRY_DELAY_MS = 8_000L
        /** Oltre 20 minuti (mix, live) resta la barra semplice. */
        private const val MAX_MS = 20 * 60_000L
    }
}

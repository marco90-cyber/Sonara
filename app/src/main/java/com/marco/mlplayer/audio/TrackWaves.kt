package com.marco.mlplayer.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Process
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Forma d'onda del brano per la barra di avanzamento. Si calcola una volta, a pezzi, dal flusso più leggero
 * (circa 1,5 MB per 4 minuti) e resta su disco: i riascolti la mostrano subito e senza rete.
 */
class TrackWaves(private val context: Context, private val settings: Settings, private val scope: CoroutineScope) {
    class Wave(val trackId: String, val bars: FloatArray)

    private var wave by mutableStateOf<Wave?>(null)
    private var job: Job? = null
    private var wanted = ""

    /** Le barre del brano; null se non ci sono (allora resta la barra semplice). */
    fun of(trackId: String): FloatArray? = wave?.takeIf { it.trackId == trackId }?.bars

    /** Prepara la forma d'onda del brano mostrato nel lettore. Dal thread principale. */
    fun request(t: Track, durationMs: Long) {
        val source = if (t.uri.startsWith("yt:")) "yt:" + YtOverrides.target(t.uri.removePrefix("yt:")) else t.uri
        val key = "${t.id}|$source|${settings.waveMode}"
        if (key == wanted && (of(t.id) != null || job?.isActive == true)) return
        wanted = key
        job?.cancel()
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

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun load(t: Track, source: String, durationMs: Long) {
        val file = File(File(context.cacheDir, "wave"), source.replace(Regex("[^A-Za-z0-9_-]"), "_").takeLast(80))
        val saved = withContext(Dispatchers.IO) { runCatching { WaveBars.fromBytes(file.readBytes()) }.getOrNull() }
        if (saved != null) { wave = Wave(t.id, saved); return }
        // prima il brano: la forma d'onda aspetta che il flusso sia partito, e non parte affatto sui salti rapidi
        delay(START_DELAY_MS)
        if (!withContext(Dispatchers.IO) { allowed(source) }) return
        val bars = WaveBars(durationMs)
        wave = Wave(t.id, bars.heights())
        val uri = if (source.startsWith("yt:")) Uri.parse("$source#low") else Uri.parse(source)
        val input = AnalysisInput(YtDataSource.factory(context, settings.cacheMb), DataSpec.Builder().setUri(uri).build())
        val done = withContext(Dispatchers.IO) {
            val before = Process.getThreadPriority(Process.myTid())
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            try {
                // qui dentro niente sospensioni: la priorità vale per questo thread
                PcmWindowDecoder(input).use { decoder ->
                    var from = 0L
                    while (from < durationMs) {
                        val w = decoder.decode(from, STEP_MS) ?: break
                        bars.add(w.pcm, w.sampleRate, w.startMs)
                        from += STEP_MS
                        if (!isActive) break
                        wave = Wave(t.id, bars.heights())
                    }
                    from >= durationMs
                }
            } finally {
                Process.setThreadPriority(before)
            }
        }
        if (done) withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.writeBytes(WaveBars.toBytes(bars.heights()))
        }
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
        private const val START_DELAY_MS = 2_500L
        private const val RETRY_DELAY_MS = 8_000L
        private const val STEP_MS = 20_000L
        /** Oltre 20 minuti (mix, live) resta la barra semplice. */
        private const val MAX_MS = 20 * 60_000L
    }
}

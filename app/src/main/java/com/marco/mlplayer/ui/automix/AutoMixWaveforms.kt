// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.ui.automix

import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import com.marco.mlplayer.audio.AudioEngine
import com.marco.mlplayer.automix.analysis.BAND_COLUMN_MS
import com.marco.mlplayer.automix.analysis.TrackAnalyzer
import com.marco.mlplayer.automix.api.MixDeckView
import com.marco.mlplayer.automix.api.MixView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque
import java.util.IdentityHashMap
import kotlin.math.roundToLong

internal enum class WaveformPreviewStatus { READY, LOADING }

internal data class AutoMixWaveformPreview(
    val view: MixView,
    val outgoingStatus: WaveformPreviewStatus,
    val incomingStatus: WaveformPreviewStatus,
)

@Composable
internal fun rememberAutoMixWaveforms(
    view: MixView,
    engine: AudioEngine,
): AutoMixWaveformPreview {
    val planKey = listOf(
        view.outgoing.title, view.outgoing.artist, view.outgoing.durationMs,
        view.incoming.title, view.incoming.artist, view.incoming.durationMs,
        view.cueOutMs, view.cueInMs, view.overlapMs, view.tempoRatio,
    )
    var outgoing by remember(engine, planKey) { mutableStateOf(WaveformCache.preview(view, true)) }
    var incoming by remember(engine, planKey) { mutableStateOf(WaveformCache.preview(view, false)) }
    val missingOutgoing = view.outgoing.bands.isEmpty()
    val missingIncoming = view.incoming.bands.isEmpty()
    LaunchedEffect(engine, planKey, missingOutgoing, missingIncoming) {
        if (missingOutgoing && outgoing == null) launch {
            while (isActive && outgoing == null) {
                outgoing = loadWaveform(
                    engine, view, outgoing = true,
                    fromMs = view.cueOutMs - PREVIEW_PAD_MS,
                    untilMs = view.cueOutMs + view.overlapMs + PREVIEW_PAD_MS,
                )
                if (outgoing == null) delay(2_500L)
            }
        }
        if (missingIncoming && incoming == null) launch {
            while (isActive && incoming == null) {
                incoming = loadWaveform(
                    engine, view, outgoing = false,
                    fromMs = view.cueInMs - (PREVIEW_PAD_MS * view.tempoRatio).roundToLong(),
                    untilMs = view.cueInMs + ((view.overlapMs + PREVIEW_PAD_MS) * view.tempoRatio).roundToLong(),
                )
                if (incoming == null) delay(2_500L)
            }
        }
    }
    SideEffect { WaveformCache.alias(view, outgoing, incoming) }
    return AutoMixWaveformPreview(
        view = view.copy(
            outgoing = if (missingOutgoing) outgoing?.let(view.outgoing::withWaveform) ?: view.outgoing else view.outgoing,
            incoming = if (missingIncoming) incoming?.let(view.incoming::withWaveform) ?: view.incoming else view.incoming,
        ),
        outgoingStatus = if (!missingOutgoing || outgoing != null) WaveformPreviewStatus.READY else WaveformPreviewStatus.LOADING,
        incomingStatus = if (!missingIncoming || incoming != null) WaveformPreviewStatus.READY else WaveformPreviewStatus.LOADING,
    )
}

private const val PREVIEW_PAD_MS = 3_000L
private val decoderPermit = Semaphore(1)
private data class WaveformWindow(val startMs: Long, val bands: List<Int>, val bpm: Float?, val camelotKey: String?)
private fun MixDeckView.withWaveform(window: WaveformWindow) =
    copy(bandsStartMs = window.startMs, bands = window.bands, bpm = bpm ?: window.bpm, camelotKey = camelotKey ?: window.camelotKey)

private object WaveformCache {
    private val windows = LinkedHashMap<String, WaveformWindow>(16, 0.75f, true)
    private val previews = IdentityHashMap<MixView, Array<WaveformWindow?>>()
    private val previewOrder = ArrayDeque<MixView>()
    @Synchronized fun get(key: String) = windows[key]
    @Synchronized fun preview(view: MixView, outgoing: Boolean) = previews[view]?.get(if (outgoing) 0 else 1)
    @Synchronized fun alias(view: MixView, outgoing: WaveformWindow?, incoming: WaveformWindow?) {
        if (outgoing == null && incoming == null) return
        val pair = previews[view] ?: arrayOfNulls<WaveformWindow>(2).also {
            previews[view] = it
            previewOrder.addLast(view)
        }
        outgoing?.let { pair[0] = it }
        incoming?.let { pair[1] = it }
        while (previewOrder.size > 16) previews.remove(previewOrder.removeFirst())
    }
    @Synchronized fun put(key: String, window: WaveformWindow) {
        windows[key] = window
        while (windows.size > 16) windows.remove(windows.keys.first())
    }
}

private suspend fun loadWaveform(
    engine: AudioEngine,
    view: MixView,
    outgoing: Boolean,
    fromMs: Long,
    untilMs: Long,
): WaveformWindow? {
    WaveformCache.preview(view, outgoing)?.let { return it }
    val deck = if (outgoing) view.outgoing else view.incoming
    val title = deck.title.replace('\n', ' ').replace('\r', ' ').take(100)
    val from = fromMs.coerceAtLeast(0L)
    val until = if (deck.durationMs > 0L) untilMs.coerceAtMost(deck.durationMs) else untilMs
    val length = until - from
    if (length <= 0L) return null
    // il brano è nella coda: stesso indirizzo (e stessa cache) del lettore
    val input = withContext(Dispatchers.Main.immediate) { engine.waveformSource(deck.title, deck.artist) } ?: return null
    val (item, factory) = input
    val cacheKey = "${item.mediaId}\u0000$from\u0000$length"
    WaveformCache.get(cacheKey)?.let { return it }
    return decoderPermit.withPermit {
        WaveformCache.preview(view, outgoing)?.let { return@withPermit it }
        WaveformCache.get(cacheKey)?.let { return@withPermit it }
        var stage = "media3"
        try {
            val pcm = withTimeoutOrNull(45_000L) {
                decodeWaveformPcm(engine.appContext, factory, item, from, until)
            } ?: run {
                Log.w("AutoMixWaveform", "stage=media3 title='$title' reason=timeout from=$from until=$until")
                return@withPermit null
            }
            stage = "spectrum"
            val window = withContext(Dispatchers.IO) {
                val originalPriority = Process.getThreadPriority(Process.myTid())
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                    val analysis = TrackAnalyzer.analyze(pcm.pcm, pcm.sampleRate, pcm.startMs)
                    currentCoroutineContext().ensureActive()
                    // Relative normalization has no reference when every captured sample is exactly silent.
                    val bands = if (pcm.pcm.any { it != 0f }) analysis.bands else analysis.bands.map { 0 }
                    bands.takeIf { it.isNotEmpty() }?.let {
                        WaveformWindow(
                            analysis.startMs, it,
                            analysis.grid?.takeIf { grid -> grid.confidence >= 0.6f }?.bpm,
                            analysis.camelotKey?.takeIf { analysis.keyConfidence >= 0.5f },
                        )
                    }
                } finally {
                    Process.setThreadPriority(originalPriority)
                }
            }
            if (window != null) {
                WaveformCache.put(cacheKey, window)
                WaveformCache.alias(view, if (outgoing) window else null, if (outgoing) null else window)
                Log.i("AutoMixWaveform", "stage=ready title='$title' columns=${window.bands.size} from=${window.startMs}")
            } else Log.w("AutoMixWaveform", "stage=spectrum title='$title' reason=no_columns")
            window
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val code = (error as? PlaybackException)?.errorCodeName ?: error.javaClass.simpleName
            Log.w("AutoMixWaveform", "stage=$stage title='$title' code=$code from=$from until=$until")
            null
        }
    }
}

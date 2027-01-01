// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.api

import androidx.compose.runtime.Immutable
import com.marco.mlplayer.automix.analysis.PartKind

/**
 * Phase of the dual-deck transition lifecycle.
 */
enum class BlendPhase {
    IDLE,
    PRE_ANALYZING,
    ARMED,
    BLENDING,
    MIX_COMPLETED,
}

/** How the two songs meet; every value names audio that is really produced. */
enum class TransitionStyle {
    /** Tempo-matched, beat-locked mix with a bass swap. */
    HARMONIC_BEATMIX,
    /** Crossfade with the low end handed over mid-way. */
    SPECTRAL_SWEEP,
    /** Plain crossfade. */
    PERCEPTUAL_FADE,
}

/** Il passaggio scelto guardando i due brani: come entra uno e come esce l'altro. */
enum class MixMove(val label: String) {
    BLEND("Miscela a tempo"),
    DROP("Cambio sul drop"),
    FILTER("Uscita col filtro"),
    ROLL("Rullo e stacco"),
    ECHO("Uscita con l'eco"),
    BRAKE("Freno"),
    SONG("Passaggio morbido"),
    ENDING("Dopo il finale"),
    FADE("Dissolvenza"),
}

/** How the two decks' levels move across a mix. */
enum class MixShape {
    /** Constant-power crossfade. */
    EQUAL_POWER,
    /**
     * DJ blend around a mid-point bass swap: the incoming deck rises (bass
     * cut) while the outgoing one holds, then the outgoing (bass cut) falls
     * while the incoming holds. The deck that owns the low end stays at full
     * level; dipping it with an equal-power curve sagged kick-led music ~4 dB.
     */
    BASS_SWAP,
    /** The outgoing song keeps its level and ends on its own (cold endings). */
    HOLD_OUTGOING,
    /** Il brano in entrata sale sotto, poi prende tutto in un colpo; quello che esce lo chiude il suo effetto. */
    TAKEOVER,
    /** Canzoni non a tempo: il nuovo sta sotto finché il vecchio non ha finito, poi è pieno e l'altro sfuma. */
    UNDER,
    /** Quello in entrata tace fino allo stacco, poi parte a pieno volume. */
    CUT,
}

/** Una parte del brano da disegnare sopra l'onda. */
@Immutable
data class MixPart(val startMs: Long, val endMs: Long, val kind: PartKind)

/** One deck as the mix view draws it. */
@Immutable
data class MixDeckView(
    val title: String,
    val artist: String,
    val artworkUrl: String?,
    val durationMs: Long,
    val bpm: Float?,
    val camelotKey: String?,
    /** Media time of the first band column; columns are [com.marco.mlplayer.automix.analysis.BAND_COLUMN_MS] apart. */
    val bandsStartMs: Long,
    val bands: List<Int>,
    val parts: List<MixPart> = emptyList(),
)

/** Everything needed to draw a planned mix: both waveforms, the cue points, grid and EQ moves. */
@Immutable
data class MixView(
    val outgoing: MixDeckView,
    val incoming: MixDeckView,
    val cueOutMs: Long,
    val cueInMs: Long,
    val overlapMs: Long,
    val tempoRatio: Float,
    val shape: MixShape,
    val bassSwapAtMs: Long?,
    val bassSwapRampMs: Long,
    /** Beat-locked mixes only: an outgoing downbeat and the bar length, for grid lines. */
    val downbeatMs: Double?,
    val barMs: Double?,
    val bars: Int?,
    val style: TransitionStyle,
    val keyPair: String?,
    val move: MixMove? = null,
    /** A che punto del passaggio (0..1) cambia il brano che comanda. */
    val pivot: Float = 0.5f,
    /** Solo Sonara: il motivo della scelta, o perché il passaggio non è a tempo. */
    val note: String? = null,
)

/**
 * Real-time immutable telemetry consumed by the Expanded Player, Canvas Slider,
 * and Collapsed Mini-Player chrome.
 */
@Immutable
data class DeckBlendTelemetry(
    val phase: BlendPhase = BlendPhase.IDLE,
    val blendProgress: Float = 0.0f, // 0.0f..1.0f clamped strictly to Material 3 range
    /** Null when either song lacks analysis; the UI then keeps the artwork. */
    val view: MixView? = null,
) {
    val clampedProgress: Float
        get() = blendProgress.coerceIn(0.0f, 1.0f)

    companion object {
        val IDLE = DeckBlendTelemetry()
    }
}

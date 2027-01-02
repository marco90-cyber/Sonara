// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.api.MixShape
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object MixCurve {
    /**
     * Cap on the summed amplitude of both decks. Equal power alone reaches
     * 1.41 at the midpoint, which clips two loud masters whose peaks line
     * up; 1.2 costs about 1.4 dB of loudness there for uncorrelated music.
     */
    const val MAX_SUM = 1.2f

    /** With the bass swapped only one deck carries the low end, where the biggest peaks live. */
    const val MAX_SUM_BASS_SWAP = 1.4f

    /** Nel cambio sul drop il brano nuovo resta un po' sotto finché non tocca a lui: così il drop si sente. */
    private const val UNDER = 0.8f

    /** Quante battute prima del drop il brano nuovo comincia a venire su, e dove si ferma intanto quello vecchio. */
    private const val CLIMB_BARS = 4f
    private const val STEP_BACK = 0.62f
    private const val HEADROOM_DIP = 0.15f
    private const val MAKE_ROOM = 0.75f

    /** Gains (outgoing, incoming) at progress [p] in 0..1. [pivot]: dove il comando passa al brano in entrata. */
    fun gains(p: Float, shape: MixShape, pivot: Float = 0.5f): Pair<Float, Float> {
        val t = p.coerceIn(0f, 1f)
        val (outgoing, incoming) = when (shape) {
            MixShape.EQUAL_POWER -> cos(t * PI / 2).toFloat() to sin(t * PI / 2).toFloat()
            MixShape.HOLD_OUTGOING -> (1f - t * t * t * t) to sin(t * PI / 2).toFloat()
            MixShape.BASS_SWAP -> if (t < pivot) {
                1f to sin(t / pivot * PI / 2).toFloat()
            } else {
                cos((t - pivot) / (1f - pivot).coerceAtLeast(0.01f) * PI / 2).toFloat() to 1f
            }
            MixShape.TAKEOVER -> return takeover(t, pivot)
            MixShape.UNDER -> return under(t, pivot)
            MixShape.CUT -> 1f to if (t < pivot) 0f else 1f
        }
        val cap = when (shape) {
            MixShape.BASS_SWAP -> MAX_SUM_BASS_SWAP
            MixShape.CUT -> 2f
            else -> MAX_SUM
        }
        val sum = incoming + outgoing
        val trim = if (sum > cap) cap / sum else 1f
        return outgoing * trim to incoming * trim
    }

    /**
     * Cambio sul drop: il nuovo entra sotto, nelle ultime battute sale con una curva morbida e finisce di aprirsi nella
     * battuta del drop, mentre il vecchio gli fa posto. Il colpo lo danno i bassi e la cassa, non uno scalino di volume.
     * Dal [pivot] in poi (manca una battuta alla fine) chi esce, già senza bassi, sfuma.
     */
    private fun takeover(t: Float, pivot: Float): Pair<Float, Float> {
        val under = UNDER * sin((t / pivot.coerceAtLeast(0.01f)).coerceAtMost(1f) * PI / 2).toFloat()
        val trim = minOf(1f, MAX_SUM_BASS_SWAP / (1f + under))
        val from = pivot - minOf(CLIMB_BARS * (1f - pivot), pivot / 3)
        val x = ((t - from) / (1f - from).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
        val climb = x * x * (3 - 2 * x)
        val leaving = cos(((t - pivot) / (1f - pivot).coerceAtLeast(0.01f)).coerceIn(0f, 1f) * PI / 2).toFloat()
        return (trim + (STEP_BACK - trim) * climb) * leaving to under * trim + (1f - under * trim) * climb
    }

    /** Il nuovo entra piano, sale nella seconda metà ed è pieno sul [pivot]; il vecchio gli fa un po' di posto e poi sfuma. */
    private fun under(t: Float, pivot: Float): Pair<Float, Float> {
        if (t >= pivot) return MAKE_ROOM * cos((t - pivot) / (1f - pivot).coerceAtLeast(0.01f) * PI / 2).toFloat() to 1f
        val x = ((t / pivot - 0.45f) / 0.55f).coerceIn(0f, 1f)
        val climb = x * x * (3 - 2 * x)
        val base = 0.45f * sin((t / pivot / 0.4f).coerceAtMost(1f) * PI / 2).toFloat()
        return 1f - (1f - MAKE_ROOM) * climb to base + (1f - base) * climb
    }

    /** Come [gains], ma per disegnarlo: il volume di chi esce comprende il suo effetto. */
    fun heard(p: Float, shape: MixShape, pivot: Float): Pair<Float, Float> {
        val (outgoing, incoming) = gains(p, shape, pivot)
        return (if (shape == MixShape.CUT && p >= pivot) 0f else outgoing) to incoming
    }

    /**
     * Due brani moderni a 0 dBFS sommati superano il fondo scala: a metà passaggio si lascia un po' di spazio, come il
     * margine di un mixer DJ.
     */
    fun headroom(p: Float, shape: MixShape): Float =
        if (shape == MixShape.HOLD_OUTGOING || shape == MixShape.CUT) 1f else 1f - HEADROOM_DIP * sin(p * PI).toFloat()

    /** Progress at which the incoming deck becomes the one the UI shows. */
    fun handOverPoint(shape: MixShape, pivot: Float = 0.5f): Float = when (shape) {
        MixShape.EQUAL_POWER -> 0.5f
        MixShape.BASS_SWAP, MixShape.TAKEOVER, MixShape.UNDER, MixShape.CUT -> pivot
        MixShape.HOLD_OUTGOING -> 0.85f
    }
}

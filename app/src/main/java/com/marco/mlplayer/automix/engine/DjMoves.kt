// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.BeatGrid
import com.marco.mlplayer.automix.analysis.EndingStyle
import com.marco.mlplayer.automix.analysis.IntroStyle
import com.marco.mlplayer.automix.analysis.WindowAnalysis
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixShape
import com.marco.mlplayer.automix.api.TransitionStyle
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Modalità DJ: il freno. Con la musica da ballo e i BPM troppo lontani, se il nuovo parte forte, ogni tanto il disco si
 * ferma e si riparte. Mai due volte di fila: tra uno e l'altro i brani finiscono e cominciano ([SongMix]).
 */
internal object DjMoves {
    fun brake(input: PlanInput, outEnd: Long, inStart: Long): MixPlan? {
        if (input.lastMove != MixMove.SONG || input.userSpeed != 1f || input.userPitch != 1f) return null
        val outro = input.outgoingSignature?.outro ?: return null
        val intro = input.incomingSignature?.intro ?: return null
        val outGrid = outro.grid?.takeIf { it.confidence >= TransitionPlanner.MIN_BEAT_CONFIDENCE } ?: return null
        val inGrid = intro.grid?.takeIf { it.confidence >= TransitionPlanner.MIN_BEAT_CONFIDENCE }
        if (inGrid != null && TransitionPlanner.tempoRatio(outGrid, inGrid, TransitionPlanner.DJ_MAX_TEMPO_STRETCH) != null) return null
        // promette un colpo: ci vuole un brano che entri davvero con la cassa
        val strong = Maps.into(input)?.let { map ->
            spot(input, outEnd, inStart)?.bar?.let { at -> map.bars.subList(at, minOf(at + 4, map.bars.size)).all { it.hasKick && it.density > 0.6 } }
        } ?: (intro.intro == IntroStyle.COLD)
        if (!strong) return null
        val reason = if (inGrid == null) "BPM del nuovo brano non riconosciuti" else "BPM troppo diversi: ${outGrid.bpm.roundToLong()} e ${inGrid.bpm.roundToLong()}"
        return brake(input, outro, outGrid, inGrid, outEnd, inStart, reason)
    }

    private fun brake(
        input: PlanInput, outro: WindowAnalysis, outGrid: BeatGrid, inGrid: BeatGrid?, outEnd: Long, inStart: Long, reason: String,
    ): MixPlan? {
        val length = FxPlan.Kind.BRAKE.beats * outGrid.beatMs
        val spot = spot(input, outEnd, inStart)
        val cut = spot?.out ?: exit(input, outro, outGrid, minOf(outEnd.toDouble(), input.outgoingDurationMs - length - AFTER_BRAKE_MS), outGrid.barMs) ?: return null
        return MixPlan(
            cueOutMs = (cut + length).roundToLong(),
            cueInMs = spot?.into?.roundToLong() ?: entry(input.incomingSignature?.intro, inGrid, inStart),
            overlapMs = AFTER_BRAKE_MS,
            shape = MixShape.CUT,
            style = TransitionStyle.PERCEPTUAL_FADE,
            bpm = outGrid.bpm,
            move = MixMove.BRAKE,
            pivot = 0f,
            fx = FxPlan(FxPlan.Kind.BRAKE, cut, outGrid.beatMs),
            why = "$reason: il disco si ferma e si riparte${spot.why()}",
        )
    }

    /** Dove lasciare un brano ed entrare nell'altro secondo le loro parti, in millisecondi. */
    private class Points(val out: Double, val into: Double?, val bar: Int?, val text: String)

    private fun Points?.why(): String = this?.text?.ifEmpty { null }?.let { "; $it" } ?: ""

    private fun spot(input: PlanInput, outEnd: Long, inStart: Long): Points? {
        val out = Maps.out(input) ?: return null
        val into = Maps.into(input)
        val limits = Maps(out, into ?: out).limits(input, outEnd, inStart, 1.0)
        val spot = MixScout.cut(out, into, limits, 2) ?: return null
        val text = if (into != null) MixScout.explain(out, into, spot, 1.0) else ""
        return Points(out.hitAt(spot.out), into?.hitAt(spot.into)?.coerceAtLeast(0.0), if (into != null) spot.into else null, text)
    }

    /**
     * Dove il brano nuovo si accende, se succede entro 16 battute: dopo un'uscita di colpo un'intro sottovoce sembrerebbe
     * un buco. Null se comincia già pieno o si accende troppo tardi.
     */
    private fun lights(intro: WindowAnalysis, grid: BeatGrid, first: Double): Double? {
        if (intro.isFullAt(first, 4 * grid.barMs)) return null
        return intro.phrases.filter { it.shiftDb >= TransitionPlanner.DROP_DB && it.ms > first && it.ms <= first + MAX_SKIP_BARS * grid.barMs + grid.beatMs }
            .maxByOrNull { it.shiftDb }?.let { grid.downbeatAtOrBefore(it.ms + grid.barMs / 4) }
    }

    /** Dove si accende; se no il primo battito forte, se è subito; se no dove comincia a sentirsi. */
    private fun entry(intro: WindowAnalysis?, grid: BeatGrid?, inStart: Long): Long =
        (if (intro != null && grid != null) lights(intro, grid, grid.downbeatAtOrAfter(inStart.toDouble()))?.roundToLong() else null)
            ?: grid?.downbeatAtOrAfter(inStart.toDouble() - grid.beatMs / 8)?.takeIf { it - inStart <= grid.barMs }?.roundToLong()?.coerceAtLeast(0L) ?: inStart

    /**
     * L'inizio di battuta dove lasciare il brano: al più tardi [latest], meglio se lì cambia una parte e se nessuno sta
     * cantando. Prima servono almeno [needMs] di audio analizzato.
     */
    private fun exit(input: PlanInput, outro: WindowAnalysis, grid: BeatGrid, latest: Double, needMs: Double): Double? {
        // un finale che sfuma si lascia prima che cali
        val limit = if (outro.ending == EndingStyle.FADE_OUT) minOf(latest, (outro.fadeStartMs ?: outro.endMs) + grid.barMs) else latest
        val last = grid.downbeatAtOrBefore(limit)
        val vocals = input.outgoingSignature?.vocals
        return (0..SEARCH_BARS).map { last - it * grid.barMs }
            .filter { it - needMs >= maxOf(outro.startMs, input.fromMs) && it >= input.outgoingDurationMs * 0.5 }
            .maxByOrNull { at ->
                val section = outro.phrases.filter { abs(it.ms - at) <= grid.barMs / 4 }.maxOfOrNull { abs(it.shiftDb).toDouble() } ?: 0.0
                val singing = vocals?.any { it.startMs < at - 300 && it.endMs > at + 300 } == true
                section.coerceAtMost(8.0) - (last - at) / grid.barMs * 0.75 - if (singing) 8.0 else 0.0
            }
    }

    private const val SEARCH_BARS = 16
    private const val MAX_SKIP_BARS = 16
    private const val AFTER_BRAKE_MS = 1_000L
}

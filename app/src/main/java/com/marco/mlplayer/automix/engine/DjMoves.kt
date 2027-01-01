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
 * Modalità DJ: i passaggi corti, per quando i due brani non possono stare insieme a lungo. Il brano che esce si chiude
 * da solo con un effetto a tempo e quello nuovo parte pulito:
 * - rullo e stacco: il nuovo canta subito o non ha un'intro su cui miscelare;
 * - eco: BPM troppo lontani o non riconosciuti;
 * - se il nuovo parte forte eco, rullo e freno si danno il cambio, così non è sempre uguale.
 */
internal object DjMoves {
    /** Il passaggio da usare al posto di [mix] (o della dissolvenza), o null se va bene quello. */
    fun instead(mix: MixPlan?, input: PlanInput, outEnd: Long, inStart: Long): MixPlan? {
        val outro = input.outgoingSignature?.outro ?: return null
        val outGrid = outro.grid?.takeIf { it.confidence >= TransitionPlanner.MIN_BEAT_CONFIDENCE } ?: return null
        if (input.userSpeed != 1f || input.userPitch != 1f) return null
        val intro = input.incomingSignature?.intro
        val inGrid = intro?.grid?.takeIf { it.confidence >= TransitionPlanner.MIN_BEAT_CONFIDENCE }
        val ratio = inGrid?.let { TransitionPlanner.tempoRatio(outGrid, it, TransitionPlanner.DJ_MAX_TEMPO_STRETCH) }
        // con le parti dei brani la scelta tra miscela e stacco è già stata fatta
        val mapped = Maps.out(input) != null
        if (mix != null && mapped && Maps.into(input) != null) return null
        if (mix != null) {
            // una miscela corta va bene se c'è un'intro; se il brano nuovo parte subito in quarta suona meglio lo stacco
            val short = (mix.bars ?: 0) <= SHORT_BARS
            if (!short || mix.move == MixMove.DROP || input.lastMove == MixMove.ROLL || !startsAtOnce(input, intro, inGrid, inStart)) return null
        }
        if (inGrid != null && ratio != null && intro != null) {
            return roll(input, outro, intro, outGrid, inGrid, outEnd, inStart, if (mapped) "insieme si pestano" else "il nuovo brano parte subito")
        }
        val reason = when {
            intro == null -> "analisi del nuovo brano non riuscita"
            inGrid == null -> "BPM del nuovo brano non riconosciuti"
            else -> "BPM troppo diversi: ${outGrid.bpm.roundToLong()} e ${inGrid.bpm.roundToLong()}"
        }
        // rullo e freno promettono un colpo: ci vuole un brano che entri davvero con la cassa
        val strong = Maps.into(input)?.let { map ->
            spot(input, outEnd, inStart, 2)?.bar?.let { at -> map.bars.subList(at, minOf(at + 4, map.bars.size)).all { it.hasKick && it.density > 0.6 } }
        } ?: (intro?.intro == IntroStyle.COLD)
        return when {
            strong && inGrid != null && input.lastMove == MixMove.ECHO -> roll(input, outro, intro, outGrid, inGrid, outEnd, inStart, reason)
            strong && input.lastMove in listOf(MixMove.ECHO, MixMove.ROLL) -> brake(input, outro, outGrid, inGrid, outEnd, inStart, reason)
            else -> echo(input, outro, outGrid, inGrid, outEnd, inStart, reason)
        }
    }

    /** Il brano nuovo canta o è a pieno volume entro le prime 8 battute. */
    private fun startsAtOnce(input: PlanInput, intro: WindowAnalysis?, grid: BeatGrid?, inStart: Long): Boolean {
        intro ?: return false
        val until = inStart + ((grid?.barMs ?: 2_000.0) * SHORT_BARS).toLong()
        return input.incomingSignature?.hasVocalsBetween(inStart, until) == true || intro.intro == IntroStyle.COLD
    }

    /** Due battute di rincorsa (una se il brano è lento), poi il nuovo brano parte sul primo battito. */
    private fun roll(
        input: PlanInput, outro: WindowAnalysis, intro: WindowAnalysis, outGrid: BeatGrid, inGrid: BeatGrid,
        outEnd: Long, inStart: Long, reason: String,
    ): MixPlan? {
        val kind = if (outGrid.bpm < SLOW_BPM) FxPlan.Kind.SHORT_ROLL else FxPlan.Kind.ROLL
        val length = kind.beats * outGrid.beatMs
        val spot = spot(input, outEnd, inStart, 0)
        val cut = spot?.out ?: exit(input, outro, outGrid, minOf(outEnd.toDouble(), input.outgoingDurationMs - MIN_AFTER_MS), length + outGrid.barMs) ?: return null
        val first = inGrid.downbeatAtOrAfter(inStart.toDouble())
        val entry = spot?.into ?: lights(intro, inGrid, first) ?: first
        // il nuovo brano gira già, muto e alla sua velocità, per arrivare giusto sullo stacco: quanto lo permette il suo inizio
        val lead = minOf(length, entry)
        val after = minOf(outGrid.barMs, input.outgoingDurationMs - cut).coerceAtLeast(MIN_AFTER_MS)
        return MixPlan(
            cueOutMs = (cut - lead).roundToLong(),
            cueInMs = (entry - lead).roundToLong().coerceAtLeast(0L),
            overlapMs = (lead + after).roundToLong(),
            shape = MixShape.CUT,
            style = TransitionStyle.HARMONIC_BEATMIX,
            beatLocked = true,
            bpm = outGrid.bpm,
            outGrid = outGrid,
            inGrid = inGrid,
            bars = kind.beats / 4,
            move = MixMove.ROLL,
            pivot = (lead / (lead + after)).toFloat(),
            fx = FxPlan(kind, cut - length, outGrid.beatMs),
            why = "$reason: rincorsa di ${if (kind == FxPlan.Kind.ROLL) "2 battute" else "una battuta"} e stacco${spot.why()}",
        )
    }

    private fun echo(
        input: PlanInput, outro: WindowAnalysis, outGrid: BeatGrid, inGrid: BeatGrid?, outEnd: Long, inStart: Long, reason: String,
    ): MixPlan? {
        val tail = FxPlan.Kind.ECHO.beats * outGrid.beatMs
        val spot = spot(input, outEnd, inStart, 2)
        val cut = spot?.out ?: exit(input, outro, outGrid, minOf(outEnd.toDouble(), input.outgoingDurationMs - tail), outGrid.barMs) ?: return null
        return MixPlan(
            cueOutMs = cut.roundToLong(),
            cueInMs = spot?.into?.roundToLong() ?: entry(input.incomingSignature?.intro, inGrid, inStart),
            overlapMs = tail.roundToLong(),
            shape = MixShape.CUT,
            style = TransitionStyle.PERCEPTUAL_FADE,
            bpm = outGrid.bpm,
            move = MixMove.ECHO,
            pivot = 0f,
            fx = FxPlan(FxPlan.Kind.ECHO, cut, outGrid.beatMs),
            why = "$reason: si esce con l'eco${spot.why()}",
        )
    }

    private fun brake(
        input: PlanInput, outro: WindowAnalysis, outGrid: BeatGrid, inGrid: BeatGrid?, outEnd: Long, inStart: Long, reason: String,
    ): MixPlan? {
        val length = FxPlan.Kind.BRAKE.beats * outGrid.beatMs
        val spot = spot(input, outEnd, inStart, 2)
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

    private fun spot(input: PlanInput, outEnd: Long, inStart: Long, tail: Int): Points? {
        val out = Maps.out(input) ?: return null
        val into = Maps.into(input)
        // il rullo comincia due battute prima dello stacco
        val lead = if (input.fromMs > 0 && tail == 0) (2 * out.barMs).toLong() else 0L
        val limits = Maps(out, into ?: out).limits(if (lead > 0) input.copy(fromMs = input.fromMs + lead) else input, outEnd, inStart, 1.0)
        val spot = MixScout.cut(out, into, limits, tail) ?: return null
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

    private const val SHORT_BARS = 8
    private const val SLOW_BPM = 110f
    private const val SEARCH_BARS = 16
    private const val MAX_SKIP_BARS = 16
    private const val MIN_AFTER_MS = 400.0
    private const val AFTER_BRAKE_MS = 1_000L
}

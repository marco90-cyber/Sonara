// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.AutoMixCamelotClassifier
import com.marco.mlplayer.automix.analysis.BAND_COLUMN_MS
import com.marco.mlplayer.automix.analysis.BAND_RANGE_DB
import com.marco.mlplayer.automix.analysis.BeatGrid
import com.marco.mlplayer.automix.analysis.EndingStyle
import com.marco.mlplayer.automix.analysis.HarmonicCompatibilityTier
import com.marco.mlplayer.automix.analysis.IntroStyle
import com.marco.mlplayer.automix.analysis.WindowAnalysis
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixShape
import com.marco.mlplayer.automix.api.TransitionStyle
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/**
 * Le canzoni, quando i due ritmi non si possono mettere a tempo. Qui non si taglia niente per fare un effetto: il
 * vecchio brano arriva alla fine, il nuovo comincia dal suo inizio, e si cerca solo quando farlo partire. Ogni momento
 * possibile viene provato decimo per decimo sui livelli veri dei due brani:
 * - due ritmi diversi non si devono sentire insieme;
 * - non devono restare secondi vuoti, né un crollo di volume: un'intro sottovoce va sotto al finale dell'altro;
 * - non si butta via musica del vecchio e non si copre troppo l'inizio del nuovo.
 */
internal object SongMix {
    /** Un capo di brano come lo sente l'orecchio: ampiezza (1 = i momenti pieni), ritmo sì o no, quanto è pieno il centro. */
    private class Ear(window: WindowAnalysis) {
        val startMs = window.startMs.toDouble()
        val size = window.bands.size
        val loud = FloatArray(size)
        val beat = BooleanArray(size)
        val middle = FloatArray(size)

        init {
            fun power(shift: Int) = DoubleArray(size) { 10.0.pow(((window.bands[it] shr shift and 255) / 255.0 - 1) * BAND_RANGE_DB / 10) }
            val low = power(16)
            val mid = power(8)
            val high = power(0)
            val all = smooth(DoubleArray(size) { low[it] + mid[it] + high[it] }, 2)
            val lows = smooth(low, 4)
            val mids = smooth(mid, 2)
            val fullAll = top(all)
            val fullLow = top(lows)
            val fullMid = top(mids)
            for (i in 0 until size) {
                loud[i] = sqrt(all[i] / fullAll).toFloat().coerceAtMost(1.2f)
                // il ritmo è quello che si sente in basso: cassa e basso
                beat[i] = lows[i] > fullLow * RHYTHM_POWER && lows[i] > all[i] * 0.02
                middle[i] = sqrt(mids[i] / fullMid).toFloat().coerceAtMost(1f)
            }
        }

        fun at(ms: Double): Int = ((ms - startMs) / BAND_COLUMN_MS).toInt().let { if (ms < startMs || it >= size) -1 else it }

        private fun smooth(values: DoubleArray, reach: Int) = DoubleArray(values.size) { i ->
            val from = maxOf(0, i - reach)
            val to = minOf(values.size, i + reach + 1)
            (from until to).sumOf { values[it] } / (to - from)
        }

        private fun top(values: DoubleArray) = values.sorted()[(values.size * 0.85).toInt().coerceAtMost(values.lastIndex)].coerceAtLeast(1e-9)
    }

    /** [anchor]: quando il vecchio lascia il posto; [lead]: da quanto il nuovo suona già sotto; [tail]: quanto il vecchio sfuma dopo. */
    private class Try(val anchor: Double, val lead: Double, val tail: Double, val echo: Boolean, val cost: Double)

    /** Un brano di cui non si sa niente: si fa conto che suoni forte dall'inizio alla fine, così nessuno si sovrappone. */
    private fun unknown(startMs: Long, endMs: Long) = WindowAnalysis(
        startMs = startMs, endMs = endMs, grid = null, camelotKey = null, keyConfidence = 0f, audibleStartMs = null, audibleEndMs = null,
        ending = EndingStyle.NATURAL, fadeStartMs = null, intro = IntroStyle.COLD,
        bands = List(((endMs - startMs) / BAND_COLUMN_MS).toInt()) { 0xFFFFFF },
    )

    /** Null se di tutti e due i brani manca l'analisi del volume. */
    fun plan(input: PlanInput, outEnd: Long, inStart: Long): MixPlan? {
        val knownOut = input.outgoingSignature?.outro?.takeIf { it.bands.size >= MIN_COLUMNS }
        val knownIn = input.incomingSignature?.intro?.takeIf { it.bands.size >= MIN_COLUMNS }
        if (knownOut == null && knownIn == null) return null
        // quasi tutte le canzoni hanno qualche secondo di coda in fondo
        val outro = knownOut ?: unknown((input.outgoingDurationMs - 60_000).coerceAtLeast(0), input.outgoingDurationMs - USUAL_TAIL_MS)
        val intro = knownIn ?: unknown(0, 60_000)
        val a = Ear(outro)
        val b = Ear(intro)
        val outGrid = outro.grid?.takeIf { it.confidence >= TransitionPlanner.MIN_BEAT_CONFIDENCE }
        val inGrid = intro.grid?.takeIf { it.confidence >= TransitionPlanner.MIN_BEAT_CONFIDENCE }
        val begin = inStart.toDouble()
        // dopo l'ultimo suono che si sente davvero non c'è più niente da aspettare
        val last = (a.size - 1 downTo 0).firstOrNull { a.loud[it] > FAINT }?.let { a.startMs + (it + 1) * BAND_COLUMN_MS } ?: outEnd.toDouble()
        val end = minOf(last, outEnd.toDouble())
        val earliest = maxOf(end - SEARCH_MS, input.outgoingDurationMs * 0.5, input.fromMs.toDouble(), outro.startMs.toDouble())
        val anchors = (if (outGrid != null) downbeats(outGrid, earliest, end) else steps(earliest, end, 500.0)) + end
        val leads = listOf(0.0) + (if (knownIn == null) emptyList() else if (inGrid != null) downbeats(inGrid, begin + 400, begin + MOST_LEAD_MS) else steps(begin + 500, begin + MOST_LEAD_MS, 500.0)).map { it - begin }
        // dove il nuovo prende ritmo (o volume, se ritmo non ne ha): è lì che deve restare solo
        val from = b.at(begin).coerceAtLeast(0)
        val arrival = (from until b.size - 20).firstOrNull { i -> (i until i + 20).count { b.beat[it] && b.loud[it] > 0.5f } >= 18 }
            ?.let { (it + 2 - from) * BAND_COLUMN_MS.toDouble() }?.takeIf { it >= 1_000 }
            ?.let { ms -> leads.minBy { abs(it - ms) }.takeIf { abs(it - ms) < 600 } } ?: -1_000.0
        val clash = clash(outro, intro)
        val cuts = outro.phrases.filter { it.shiftDb <= -2f }.map { it.ms.toDouble() }
        var best: Try? = null
        for (anchor in anchors.distinct()) {
            val left = input.outgoingDurationMs - anchor
            // dove il brano si svuota è il posto naturale per lasciarlo
            val bonus = if (cuts.any { abs(it - anchor) < 350 }) SECTION else 0.0
            for (lead in leads) {
                // il ritmo del nuovo che arriva giusto sul posto lasciato dal vecchio
                val lands = if (abs(lead - arrival) < 250) LANDS else 0.0
                if (anchor - lead < maxOf(input.fromMs.toDouble(), outro.startMs.toDouble())) continue
                for (tail in TAILS) {
                    val fade = minOf(tail, left)
                    if (fade < MIN_TAIL_MS && tail != TAILS.first()) continue
                    val cost = cost(a, b, anchor, begin, lead, fade.coerceAtLeast(MIN_TAIL_MS), end, false, clash, input) - bonus - lands
                    if (cost < (best?.cost ?: Double.MAX_VALUE)) best = Try(anchor, lead, fade.coerceIn(MIN_TAIL_MS, left.coerceAtLeast(MIN_TAIL_MS)), false, cost)
                }
            }
            // l'eco ha senso solo se il nuovo parte subito forte, e serve che l'audio del vecchio continui
            val tail = FxPlan.Kind.ECHO.beats * (outGrid?.beatMs ?: continue)
            if (!input.effects || left < tail) continue
            val cost = cost(a, b, anchor, begin, 0.0, tail, end, true, clash, input) - bonus + if (input.lastMove == MixMove.ECHO) AGAIN else ECHO_COST
            if (cost < (best?.cost ?: Double.MAX_VALUE)) best = Try(anchor, 0.0, tail, true, cost)
        }
        return best?.let { build(input, it, outGrid, inGrid, begin, b, end) }
    }

    private fun build(input: PlanInput, found: Try, outGrid: BeatGrid?, inGrid: BeatGrid?, begin: Double, b: Ear, end: Double): MixPlan {
        val reason = when {
            input.fromMs > 0 -> "mancano pochi secondi"
            input.incomingSignature?.intro == null -> "analisi del nuovo non ancora pronta"
            input.outgoingSignature?.outro == null -> "fine del vecchio non analizzata"
            inGrid == null -> "ritmo del nuovo non riconosciuto"
            outGrid == null -> "ritmo di chi esce non riconosciuto"
            abs(outGrid.bpm / inGrid.bpm - 1) < 0.06f -> "a tempo le due melodie si pesterebbero"
            else -> "BPM diversi, ${outGrid.bpm.roundToInt()} e ${inGrid.bpm.roundToInt()}"
        }
        if (found.echo) {
            return MixPlan(
                cueOutMs = found.anchor.roundToLong(), cueInMs = begin.roundToLong(), overlapMs = found.tail.roundToLong(),
                shape = MixShape.CUT, style = TransitionStyle.PERCEPTUAL_FADE, bpm = outGrid?.bpm, pivot = 0f, move = MixMove.ECHO,
                fx = FxPlan(FxPlan.Kind.ECHO, found.anchor, outGrid!!.beatMs), why = "$reason: il vecchio si chiude con l'eco e il nuovo parte da capo",
            )
        }
        val overlap = found.lead + found.tail
        val seconds = (found.lead / 1000).roundToInt()
        val arrives = b.at(begin + found.lead).let { it >= 0 && b.beat[it] }
        val span = if (seconds == 1) "1 secondo" else "$seconds secondi"
        val how = when {
            seconds < 1 -> if (found.anchor >= end - 400) "il nuovo comincia appena l'altro finisce" else "il nuovo comincia dove l'altro si svuota"
            arrives -> "l'inizio del nuovo va sotto per $span, e il suo ritmo parte quando l'altro finisce"
            else -> "l'inizio del nuovo va sotto per $span mentre l'altro finisce"
        }
        val swap = input.settings.spectralFilterSweepsEnabled
        return MixPlan(
            cueOutMs = (found.anchor - found.lead).roundToLong(),
            cueInMs = begin.roundToLong(),
            overlapMs = overlap.roundToLong(),
            shape = MixShape.UNDER,
            style = if (swap) TransitionStyle.SPECTRAL_SWEEP else TransitionStyle.PERCEPTUAL_FADE,
            // i bassi del nuovo sono già aperti quando arriva il suo primo colpo
            bassSwapAtMs = if (swap) (found.anchor - SWAP_MS).roundToLong().coerceAtLeast(0L) else null,
            bassSwapRampMs = SWAP_MS,
            pivot = (found.lead / overlap).toFloat(),
            move = MixMove.SONG,
            why = "$reason: $how",
        )
    }

    private fun cost(
        a: Ear, b: Ear, anchor: Double, begin: Double, lead: Double, tail: Double, end: Double, echo: Boolean, clash: Double, input: PlanInput,
    ): Double {
        val overlap = lead + tail
        val pivot = (lead / overlap).toFloat()
        val start = anchor - lead
        var cost = 0.0
        var before = 0.0
        var after = 0.0
        val outVocals = input.outgoingSignature?.vocals
        val inVocals = input.incomingSignature?.vocals
        var ms = start
        val until = maxOf(anchor + AFTER_MS, end)
        while (ms < until) {
            val p = ((ms - start) / overlap).toFloat()
            val (ga, gb) = when {
                echo -> (if (p >= 1) 0f else 0.9f * (1 - p).pow(1.4f)) to 1f
                p >= 1 -> 0f to 1f
                else -> MixCurve.gains(p, MixShape.UNDER, pivot)
            }
            val i = a.at(ms)
            val j = b.at(begin + ms - start)
            val la = if (i < 0) 0f else a.loud[i]
            val lb = if (j < 0) 0f else b.loud[j]
            val heard = sqrt(la * la * ga * ga + lb * lb * gb * gb)
            if (ms < anchor + AFTER_MS) {
                // secondi vuoti o sottovoce
                val db = 20 * log10(heard + 0.01)
                cost += EMPTY * (-6.0 - db).coerceIn(0.0, 14.0)
            }
            if (ms in anchor - 2_000..anchor) before += heard * heard
            if (ms in anchor + 400..anchor + 2_400) after += heard * heard
            if (i >= 0 && j >= 0) {
                // due ritmi diversi insieme; l'eco ripete un battito solo e sta nel tempo del vecchio, ma svanisce
                val turning = ms > anchor - TURN_MS && ms < anchor + TURN_MS
                if (a.beat[i] && b.beat[j] && !turning) cost += TWO_BEATS * ((minOf(ga, gb) - 0.25f) / 0.75f).coerceAtLeast(0f) * if (echo) 0.4 else 1.0
                cost += clash * ((minOf(ga * a.middle[i], gb * b.middle[j]) - 0.3f) / 0.7f).coerceAtLeast(0f)
                // l'inizio del nuovo c'è ma non si sente
                if (lb > 0.1f && gb * lb < 0.5f * ga * la) cost += HIDDEN
                val sings = outVocals?.any { ms >= it.startMs && ms < it.endMs } == true
                if (sings && inVocals?.any { val t = begin + ms - start; t >= it.startMs && t < it.endMs } == true && ga > 0.3f) cost += TWO_VOICES
                if (sings && ga < 0.7f) cost += CUT_VOICE
            }
            // musica del vecchio che non si sente più
            if (ms < end) cost += (1 - ga) * (if (la > 0.5f) LOST else if (la > 0.2f) LOST / 6 else 0.0)
            ms += STEP_MS
        }
        val fall = 10 * log10((before + 1e-3) / (after + 1e-3))
        return cost + FALL * (fall - 5).coerceAtLeast(0.0)
    }

    /** Quanto danno fastidio due melodie insieme: di più se le tonalità sono lontane o non si conoscono. */
    private fun clash(outro: WindowAnalysis, intro: WindowAnalysis): Double {
        val keys = TransitionPlanner.keyPair(outro, intro) ?: return TWO_TUNES
        return when (AutoMixCamelotClassifier.compatibility(keys.first, keys.second)) {
            HarmonicCompatibilityTier.DISSONANT -> TWO_TUNES * 1.6
            else -> TWO_TUNES * 0.7
        }
    }

    private fun downbeats(grid: BeatGrid, from: Double, to: Double): List<Double> =
        generateSequence(grid.downbeatAtOrAfter(from)) { it + grid.barMs }.takeWhile { it <= to }.toList()

    private fun steps(from: Double, to: Double, step: Double): List<Double> = generateSequence(from) { it + step }.takeWhile { it <= to }.toList()

    private const val MIN_COLUMNS = 100
    private const val USUAL_TAIL_MS = 2_500L
    /** Quanto prima della fine si può lasciare il vecchio, e per quanto il nuovo può suonargli sotto. */
    private const val SEARCH_MS = 24_000.0
    private const val MOST_LEAD_MS = 12_000.0
    private const val AFTER_MS = 10_000.0
    private val TAILS = listOf(600.0, 2_500.0, 5_000.0)
    private const val MIN_TAIL_MS = 300.0
    private const val STEP_MS = 200.0
    private const val SWAP_MS = 120L
    private const val TURN_MS = 700.0
    /** -18 dB dai momenti pieni: sotto non è più musica che si aspetta. */
    private const val FAINT = 0.126f
    private const val RHYTHM_POWER = 0.12
    // i costi, per ogni passo di 0,2 secondi
    private const val EMPTY = 0.014
    private const val TWO_BEATS = 0.4
    private const val TWO_TUNES = 0.14
    private const val TWO_VOICES = 0.5
    private const val CUT_VOICE = 0.3
    private const val HIDDEN = 0.018
    private const val LOST = 0.1
    // e quelli che si pagano una volta
    private const val FALL = 0.15
    private const val SECTION = 1.2
    private const val LANDS = 1.5
    private const val ECHO_COST = 0.5
    private const val AGAIN = 2.0
}

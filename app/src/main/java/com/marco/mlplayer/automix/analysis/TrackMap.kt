// SPDX-License-Identifier: GPL-3.0-or-later
// I nomi delle parti e il modo di dividerle vengono da Djing (src/deck/trackparts.cpp).
package com.marco.mlplayer.automix.analysis

import kotlin.math.abs
import kotlin.math.sqrt

/** Le parti di un brano, con i nomi di Djing. */
enum class PartKind(val label: String) {
    INTRO("Intro"),
    GROOVE("Groove"),
    BUILD("Salita"),
    DROP("Drop"),
    BREAK("Break"),
    OUTRO("Finale"),
}

/**
 * Un capo del brano battuta per battuta: cosa suona (cassa, bassi, medi, acuti, voce) rispetto ai momenti pieni di
 * tutto il brano, e in che parti si divide. È quello che serve per decidere dove entrare e uscire col mix.
 */
class TrackMap private constructor(
    val startMs: Double,
    val barMs: Double,
    val bars: List<Bar>,
    val parts: List<Part>,
    /** Si sa quando canta (testo sincronizzato). */
    val vocalsKnown: Boolean,
    private val shifts: List<Int>,
) {
    /** Livelli da 0 (silenzio, -24 dB) a 1 (come nei momenti pieni). [vocal]: quanta parte della battuta è cantata. */
    class Bar(val kick: Double, val low: Double, val mid: Double, val high: Double, val vocal: Double) {
        /** Quanto è piena: un drop è 1, la sola cassa coi piatti circa 0,6, un tappeto di accordi 0,4. */
        val density: Double get() = 0.25 * kick + 0.2 * low + 0.35 * mid + 0.2 * high
        val hasKick: Boolean get() = kick > KICK_ON
    }

    /** [change]: quanto cambia il suono all'inizio della parte (0..1); [rise]: se cresce (+) o cala (-). */
    class Part(val from: Int, val to: Int, val kind: PartKind, val change: Double, val rise: Double)

    fun msAt(bar: Int): Double = startMs + bar * barMs

    /** Di quanto i colpi veri di quella battuta sono dopo la griglia, in millisecondi. */
    fun shiftAt(bar: Int): Double = (shifts.getOrNull(Math.floorDiv(bar, 4)) ?: 0).toDouble()

    /** Dove suona davvero il primo colpo di quella battuta. */
    fun hitAt(bar: Int): Double = msAt(bar) + shiftAt(bar)
    fun partAt(bar: Int): Part? = parts.firstOrNull { bar >= it.from && bar < it.to }
    fun partStarting(bar: Int): Part? = parts.firstOrNull { it.from == bar }

    companion object {
        const val KICK_ON = 0.55
        private const val FLOOR_DB = 24.0
        private const val MIN_BARS = 8
        /** Sotto le 2 battute è un riempimento, non una parte. */
        private const val SHORTEST = 2
        private const val SPLIT = 0.3
        private const val LONGEST_MIX_PART = 32
        private const val CLEAR = 0.2

        /** La mappa di [window], con i livelli riferiti anche a [other], l'altro capo dello stesso brano. */
        fun of(window: WindowAnalysis?, other: WindowAnalysis?, vocals: List<VocalSpan>?, atStart: Boolean): TrackMap? {
            val grid = window?.grid ?: return null
            val levels = window.barLevels
            if (levels.size < MIN_BARS) return null
            val all = levels + other?.barLevels.orEmpty()
            // il momento pieno di ogni banda, in mezzi dB
            val full = IntArray(4) { b -> all.map { it.band(b) }.sorted()[(all.size * 0.9).toInt().coerceAtMost(all.lastIndex)] }
            // il primo inizio di battuta della finestra, lo stesso da cui partono i livelli
            val start = firstBar(grid, window.startMs.toDouble())
            val bars = levels.mapIndexed { i, packed ->
                fun level(b: Int) = (1 + (packed.band(b) - full[b]) / 2.0 / FLOOR_DB).coerceIn(0.0, 1.1)
                val from = start + i * grid.barMs
                val until = from + grid.barMs
                val sung = vocals?.sumOf { (minOf(it.endMs.toDouble(), until) - maxOf(it.startMs.toDouble(), from)).coerceAtLeast(0.0) } ?: 0.0
                Bar(level(0), level(1), level(2), level(3), (sung / grid.barMs).coerceAtMost(1.0))
            }
            return TrackMap(start, grid.barMs, bars, name(bars, split(bars), atStart), vocals != null, window.barShifts)
        }

        /** Da che battuta partono i livelli di una finestra che comincia a [startMs]: vale anche se il brano è un soffio in anticipo. */
        internal fun firstBar(grid: BeatGrid, startMs: Double): Double = grid.downbeatAtOrAfter(startMs - grid.beatMs / 8)

        private fun Int.band(b: Int) = this ushr (24 - 8 * b) and 255
        private fun Bar.values() = doubleArrayOf(kick, low, mid, high)

        private fun mean(bars: List<Bar>, from: Int, to: Int): DoubleArray {
            val out = DoubleArray(4)
            for (i in from until to) bars[i].values().forEachIndexed { b, v -> out[b] += v }
            for (b in 0 until 4) out[b] /= (to - from).coerceAtLeast(1)
            return out
        }

        private fun distance(a: DoubleArray, b: DoubleArray) = (0 until 4).sumOf { abs(a[it] - b[it]) }

        /** Divisione migliore: ogni parte costa quanto è disomogenea, più un prezzo che è minore per 4, 8 o 16 battute. */
        private fun split(bars: List<Bar>): List<IntRange> {
            val n = bars.size
            val sum = Array(n + 1) { DoubleArray(4) }
            val squares = Array(n + 1) { DoubleArray(4) }
            for (i in 0 until n) bars[i].values().forEachIndexed { b, v ->
                sum[i + 1][b] = sum[i][b] + v
                squares[i + 1][b] = squares[i][b] + v * v
            }
            val best = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
            val previous = IntArray(n + 1)
            best[0] = 0.0
            for (to in 1..n) for (from in 0 until to) {
                val length = to - from
                if (length < SHORTEST && to != n && from != 0) continue
                var spread = 0.0
                for (b in 0 until 4) {
                    val total = sum[to][b] - sum[from][b]
                    spread += squares[to][b] - squares[from][b] - total * total / length
                }
                val price = SPLIT * when {
                    from == 0 || to == n -> 1.0
                    length % 8 == 0 -> 0.75
                    length % 4 == 0 -> 0.9
                    length % 2 == 0 -> 1.1
                    else -> 1.4
                }
                val cost = best[from] + spread + price
                if (cost < best[to]) {
                    best[to] = cost
                    previous[to] = from
                }
            }
            val out = ArrayList<IntRange>()
            var to = n
            while (to > 0) {
                out += previous[to] until to
                to = previous[to]
            }
            return out.reversed()
        }

        private fun name(bars: List<Bar>, spans: List<IntRange>, atStart: Boolean): List<Part> {
            val level = spans.map { mean(bars, it.first, it.last + 1) }
            // pieno: cassa, bassi e strumenti come nei momenti forti del brano
            fun full(i: Int) = level[i].let { it[0] > 0.7 && it[1] > 0.7 && (it[2] + it[3]) / 2 > 0.75 }
            fun kick(i: Int) = level[i][0] > KICK_ON
            val firstFull = spans.indices.firstOrNull(::full)
            val lastFull = spans.indices.lastOrNull(::full)
            val kinds = spans.indices.map { i ->
                when {
                    atStart && (firstFull == null || i < firstFull) -> PartKind.INTRO
                    !atStart && (lastFull == null || i > lastFull) -> PartKind.OUTRO
                    full(i) -> if (i > 0 && !kick(i - 1)) PartKind.DROP else PartKind.GROOVE
                    kick(i) -> PartKind.GROOVE
                    else -> PartKind.BREAK
                }
            }.toMutableList()
            // quello che c'è prima di un drop, se cresce, è la salita
            for (i in 1 until spans.size) {
                if (kinds[i] != PartKind.DROP || kinds[i - 1] != PartKind.BREAK) continue
                val span = spans[i - 1]
                val quarter = maxOf(1, (span.last + 1 - span.first) / 4)
                val from = mean(bars, span.first, span.first + quarter)
                val to = mean(bars, span.last + 1 - quarter, span.last + 1)
                val before = if (i > 1) level[i - 2] else null
                val climbs = to[3] - from[3] + to[2] - from[2] > 0.25
                val louder = before != null && level[i - 1][3] > before[3] + 0.15 && !kick(i - 2)
                if (climbs || louder) kinds[i - 1] = PartKind.BUILD
            }
            fun rise(i: Int) = level[i].sum() - level[i - 1].sum()
            fun short(i: Int) = spans[i].last + 1 - spans[i].first <= LONGEST_MIX_PART
            // la cassa coi piatti prima che entri il resto è l'intro fatta apposta per mixare, e così il finale
            if (atStart && spans.size > 1 && kinds[0] == PartKind.GROOVE && short(0) && rise(1) > CLEAR) kinds[0] = PartKind.INTRO
            if (!atStart) {
                var i = spans.lastIndex
                while (i > 0 && (kinds[i] == PartKind.OUTRO || kinds[i] == PartKind.GROOVE && short(i) && rise(i) < -CLEAR)) kinds[i--] = PartKind.OUTRO
            }
            return spans.indices.map { i ->
                val change = if (i == 0) 0.0 else sqrt(distance(level[i - 1], level[i]) / 1.6).coerceAtMost(1.0)
                Part(spans[i].first, spans[i].last + 1, kinds[i], change, if (i == 0) 0.0 else rise(i))
            }
        }
    }
}

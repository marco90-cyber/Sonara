// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.analysis

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Dove cambia la musica (entra la cassa, si apre il break, comincia il finale), guardando bassi, volume e acuti
 * battito per battito. È il riconoscimento delle parti di Djing (src/deck/trackparts.cpp), usato qui solo sui pezzi
 * di inizio e fine che AutoMix ha già letto.
 */
internal object TrackParts {
    private const val BANDS = 3
    private const val BAR = 4
    /** Misure: sotto è un riempimento, non una parte. */
    private const val SHORTEST = 2
    /** Quanto deve cambiare il suono per aprire una parte nuova. */
    private const val SPLIT = 0.42
    private const val CLEAR_CHANGE = 0.12

    /**
     * Livelli per battito (valore efficace di bassi, tutto, acuti) riferiti ai momenti pieni del pezzo;
     * la radice li avvicina a come li sente l'orecchio.
     */
    fun normalize(raw: List<DoubleArray>): List<DoubleArray> {
        if (raw.isEmpty()) return raw
        val full = DoubleArray(BANDS) { b -> raw.map { it[b] }.sorted()[(raw.size * 0.9).toInt().coerceAtMost(raw.lastIndex)].coerceAtLeast(1e-5) }
        return raw.map { l -> DoubleArray(BANDS) { b -> sqrt(min(1.3, l[b] / full[b])) } }
    }

    private fun mean(v: List<DoubleArray>, from: Int, to: Int): DoubleArray {
        val out = DoubleArray(BANDS)
        for (i in from until to) for (b in 0 until BANDS) out[b] += v[i][b]
        for (b in 0 until BANDS) out[b] /= (to - from).coerceAtLeast(1)
        return out
    }

    private fun distance(a: DoubleArray, b: DoubleArray): Double = (0 until BANDS).sumOf { abs(a[it] - b[it]) }

    /**
     * Quanto ognuno dei quattro battiti fa da inizio di misura: i cambi di suono cadono quasi sempre sul primo.
     * Diverso da Djing: su un pezzo corto gli stacchi sono pochi, quindi contano solo i cambi netti e, di ognuno,
     * il battito in cui è più forte.
     */
    fun barStrength(beats: List<DoubleArray>): DoubleArray {
        val strength = DoubleArray(BAR)
        val change = DoubleArray(beats.size + 1) { i ->
            if (i < BAR || i + BAR > beats.size) 0.0 else {
                val wide = min(2 * BAR, min(i, beats.size - i))
                distance(mean(beats, i - wide, i), mean(beats, i, i + wide))
            }
        }
        for (i in change.indices) {
            if (change[i] < CLEAR_CHANGE) continue
            if ((maxOf(0, i - BAR)..min(change.lastIndex, i + BAR)).all { change[it] <= change[i] }) {
                strength[i % BAR] += change[i] * change[i] * change[i]
            }
        }
        return strength
    }

    /** Prime misure di ogni parte dopo la prima. Ogni parte costa quanto è disomogenea più un prezzo fisso. */
    fun boundaries(beats: List<DoubleArray>): List<Int> {
        val n = beats.size / BAR
        if (n < 2 * SHORTEST) return emptyList()
        val bars = List(n) { mean(beats, it * BAR, (it + 1) * BAR) }
        val sum = Array(n + 1) { DoubleArray(BANDS) }
        val squares = Array(n + 1) { DoubleArray(BANDS) }
        for (i in 0 until n) for (b in 0 until BANDS) {
            sum[i + 1][b] = sum[i][b] + bars[i][b]
            squares[i + 1][b] = squares[i][b] + bars[i][b] * bars[i][b]
        }
        val best = DoubleArray(n + 1) { Double.POSITIVE_INFINITY }
        val previous = IntArray(n + 1)
        best[0] = 0.0
        for (to in 1..n) for (from in 0 until to) {
            val length = to - from
            if (length < SHORTEST && to != n && from != 0) continue
            var spread = 0.0
            for (b in 0 until BANDS) {
                val total = sum[to][b] - sum[from][b]
                spread += squares[to][b] - squares[from][b] - total * total / length
            }
            // le parti da 4, 8 o 16 misure sono la norma; la prima e l'ultima sono tagliate dal pezzo letto
            val price = SPLIT * when {
                from == 0 || to == n -> 1.0
                length % 8 == 0 -> 0.75
                length % 4 == 0 -> 0.9
                length % 2 == 0 -> 1.1
                else -> 1.3
            }
            val cost = best[from] + spread + price
            if (cost < best[to]) {
                best[to] = cost
                previous[to] = from
            }
        }
        val out = ArrayList<Int>()
        var at = previous[n]
        while (at > 0) {
            out.add(at)
            at = previous[at]
        }
        return out.reversed()
    }
}

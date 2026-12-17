// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.analysis

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Dai battiti della rete a una griglia a tempo costante: la retta che passa
 * meglio per tutti i battiti (precisione molto oltre i 20 ms di un fotogramma);
 * l'«uno» è quello che la rete indica più spesso.
 */
object BeatGridFit {
    private const val MIN_BEATS = 16
    private const val TOLERANCE_MS = 70.0

    fun fit(beats: Beats, startMs: Double, dj: Boolean): BeatGrid? {
        val times = beats.beatsMs
        if (times.size < MIN_BEATS) return null
        val gaps = DoubleArray(times.size - 1) { times[it + 1] - times[it] }
        val median = gaps.sorted()[gaps.size / 2]
        if (median <= 0.0) return null
        var period = gaps.filter { abs(it / median - 1.0) <= 0.25 }.average()
        var index = IntArray(times.size)
        for (i in 1 until times.size) {
            index[i] = index[i - 1] + ((times[i] - times[i - 1]) / period).roundToInt().coerceAtLeast(1)
        }
        var origin = times[0]
        var inliers = times.indices.toList()
        repeat(4) {
            val meanX = inliers.map { index[it].toDouble() }.average()
            val meanY = inliers.map { times[it] }.average()
            var xy = 0.0
            var xx = 0.0
            for (i in inliers) {
                xy += (index[i] - meanX) * (times[i] - meanY)
                xx += (index[i] - meanX) * (index[i] - meanX)
            }
            if (xx <= 0.0) return null
            period = xy / xx
            origin = meanY - period * meanX
            index = IntArray(times.size) { ((times[it] - origin) / period).roundToInt() }
            inliers = times.indices.filter { abs(times[it] - origin - index[it] * period) <= TOLERANCE_MS }
            if (inliers.size < MIN_BEATS) return null
        }
        val votes = IntArray(BeatGrid.BEATS_PER_BAR)
        for (down in beats.downbeatsMs) {
            val n = ((down - origin) / period).roundToInt()
            if (abs(down - origin - n * period) <= TOLERANCE_MS) votes[n.mod(BeatGrid.BEATS_PER_BAR)]++
        }
        val phase = votes.indices.maxBy { votes[it] }
        var bpm = 60_000.0 / period
        // modalità DJ: musica da ballo, tra 100 e 175 BPM
        if (dj && bpm < 100.0) bpm *= 2
        if (dj && bpm > 175.0) bpm /= 2
        return BeatGrid(
            bpm = bpm.toFloat(),
            downbeatMs = startMs + origin + phase * period,
            confidence = (inliers.size.toDouble() / times.size).toFloat(),
            barConfidence = if (votes.sum() == 0) 0f else votes[phase].toFloat() / votes.sum(),
        )
    }
}

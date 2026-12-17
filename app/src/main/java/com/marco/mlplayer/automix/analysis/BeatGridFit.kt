// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
        val rough = gaps.filter { abs(it / median - 1.0) <= 0.25 }.average()
        // Periodo su cui più battiti cadono «in fase»: battiti mancanti, doppi o pause non spostano nulla.
        var period = rough
        var origin = 0.0
        var best = -1.0
        for (step in -200..200) {
            val candidate = rough * (1.0 + step / 10_000.0)
            var x = 0.0
            var y = 0.0
            for (t in times) {
                val angle = 2.0 * PI * t / candidate
                x += cos(angle)
                y += sin(angle)
            }
            val strength = x * x + y * y
            if (strength > best) {
                best = strength
                period = candidate
                origin = atan2(y, x) / (2.0 * PI) * candidate
            }
        }
        var inliers = emptyList<Int>()
        repeat(3) {
            val index = IntArray(times.size) { ((times[it] - origin) / period).roundToInt() }
            inliers = times.indices.filter { abs(times[it] - origin - index[it] * period) <= TOLERANCE_MS }
            if (inliers.size < MIN_BEATS) return null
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

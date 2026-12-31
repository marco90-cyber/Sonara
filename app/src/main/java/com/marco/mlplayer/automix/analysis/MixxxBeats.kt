// SPDX-License-Identifier: GPL-3.0-or-later
// Traduzione in Kotlin del riconoscimento del tempo di Mixxx (libreria QM DSP: DetectionFunction "complex SD" e
// TempoTrackV2). Copyright 2008-2009 Matthew Davies, Centre for Digital Music, Queen Mary, University of London.
// Licenza originale GPL-2.0-or-later, usata qui come GPL-3.0-or-later.
package com.marco.mlplayer.automix.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Il secondo parere sul tempo: segue i battiti uno per uno come fa Mixxx (e quindi Djing), con un metodo diverso
 * dal pettine di [TrackAnalyzer]. Quando i due sono d'accordo il tempo è sicuro.
 */
internal object MixxxBeats {
    /** [steady] 0..1: quanta parte del pezzo ha i battiti regolari a quel tempo. */
    class Tempo(val bpm: Double, val steady: Double)

    private const val STEP_SECONDS = 0.01161f
    private const val MAX_BIN_HZ = 50
    private const val PERIODS = 128
    private const val WINDOW = 512
    private const val HOP = 128
    private const val EPS = 0.0000008
    private const val RAYLEIGH = 60 * 44_100 / 512.0 / 120.0
    private const val ALPHA = 0.9
    private const val TIGHTNESS = 4.0

    /** I tempi dei battiti, in secondi dall'inizio di [pcm]. */
    fun beats(pcm: FloatArray, sampleRate: Int): DoubleArray {
        val step = (sampleRate * STEP_SECONDS).toInt()
        val detection = detection(pcm, sampleRate, step)
        var end = detection.size
        while (end > 0 && detection[end - 1] <= 0.0) end--
        if (end < 2 + WINDOW) return DoubleArray(0)
        val df = detection.copyOfRange(2, end)
        val periods = beatPeriods(df) ?: return DoubleArray(0)
        return follow(df, periods).map { (it * step + step / 2.0) / sampleRate }.toDoubleArray()
    }

    /** Il tempo costante che spiega i battiti, o null se non ce n'è uno. */
    fun tempo(pcm: FloatArray, sampleRate: Int): Tempo? {
        val beats = beats(pcm, sampleRate)
        if (beats.size < MIN_BEATS) return null
        val seconds = pcm.size.toDouble() / sampleRate
        // a pezzi: un break senza cassa non deve rovinare il resto
        val parts = maxOf(1, floor((seconds - PART_SECONDS) / (PART_SECONDS / 2)).toInt() + 1)
        val fits = (0 until parts).mapNotNull { i ->
            val from = i * PART_SECONDS / 2
            val until = if (parts == 1) seconds else from + PART_SECONDS
            steadyPeriod(beats.filter { it >= from && it < until })
        }
        val good = fits.filter { it.second >= STEADY }.sortedBy { it.first }
        if (good.isEmpty()) return null
        val median = good[good.size / 2].first
        val same = good.filter { abs(it.first / median - 1.0) < 0.006 }
        return Tempo(60.0 / same.map { it.first }.average(), same.size.toDouble() / parts)
    }

    /** Il periodo su cui [beats] cadono più regolari, e quanto (1 = tutti esatti). */
    private fun steadyPeriod(beats: List<Double>): Pair<Double, Double>? {
        if (beats.size < MIN_BEATS) return null
        val middle = beats.zipWithNext { a, b -> b - a }.sorted().let { it[it.size / 2] }
        var best = middle
        var bestScore = -1.0
        for (i in -150..150) {
            val period = middle * (1.0 + i * 1e-4)
            var re = 0.0
            var im = 0.0
            for (beat in beats) {
                re += cos(2 * PI * beat / period)
                im += sin(2 * PI * beat / period)
            }
            val score = hypot(re, im) / beats.size
            if (score > bestScore) {
                bestScore = score
                best = period
            }
        }
        return best to bestScore
    }

    /** Quanto cambia lo spettro da un passo all'altro, in ampiezza e fase. */
    private fun detection(pcm: FloatArray, sampleRate: Int, step: Int): DoubleArray {
        var size = 1
        while (size < sampleRate / MAX_BIN_HZ) size = size shl 1
        val half = size / 2 + 1
        val window = DoubleArray(size) { 0.5 - 0.5 * cos(2 * PI * it / size) }
        val magnitude = DoubleArray(half)
        val phase = DoubleArray(half)
        val older = DoubleArray(half)
        val re = DoubleArray(size)
        val im = DoubleArray(size)
        val out = ArrayList<Double>(pcm.size / step + 2)
        var start = -size / 2
        while (start + size / 2 < pcm.size) {
            for (i in 0 until size) {
                // la fase si legge al centro della finestra: le due metà si scambiano
                val at = start + i
                re[(i + size / 2) % size] = if (at in pcm.indices) pcm[at] * window[i] else 0.0
                im[i] = 0.0
            }
            TrackAnalyzer.fft(re, im)
            var sum = 0.0
            for (bin in 0 until half) {
                val m = sqrt(re[bin] * re[bin] + im[bin] * im[bin])
                val p = atan2(im[bin], re[bin])
                val turn = p - 2 * phase[bin] + older[bin]
                sum += hypot(magnitude[bin] - m * cos(turn), m * sin(turn))
                older[bin] = phase[bin]
                phase[bin] = p
                magnitude[bin] = m
            }
            out += sum
            start += step
        }
        return out.toDoubleArray()
    }

    /** Per ogni pezzo di 128 passi (1,5 s) la durata del battito, seguendo il percorso più probabile (Viterbi). */
    private fun beatPeriods(df: DoubleArray): IntArray? {
        val weight = DoubleArray(PERIODS) { i -> i / (RAYLEIGH * RAYLEIGH) * exp(-(i.toDouble() * i) / (2 * RAYLEIGH * RAYLEIGH)) }
        val columns = ArrayList<DoubleArray>()
        var at = -WINDOW / 2
        while (at < df.size - WINDOW / 2) {
            columns += resonance(DoubleArray(WINDOW) { i -> df.getOrElse(at + i) { 0.0 } }, weight)
            at += HOP
        }
        if (columns.size < 2) return null
        val near = Array(PERIODS) { i ->
            DoubleArray(PERIODS) { j ->
                if (i in 20 until PERIODS - 20 && j in 20 until PERIODS - 20) exp(-((j - i) * (j - i)) / 128.0) else 0.0
            }
        }
        var delta = normalized(DoubleArray(PERIODS) { weight[it] * columns[0][it] })
        val back = Array(columns.size) { IntArray(PERIODS) }
        for (t in 1 until columns.size) {
            val next = DoubleArray(PERIODS)
            for (j in 0 until PERIODS) {
                var best = 0.0
                for (i in 0 until PERIODS) {
                    val value = delta[i] * near[j][i]
                    if (value > best) {
                        best = value
                        back[t][j] = i
                    }
                }
                next[j] = best * columns[t][j]
            }
            delta = normalized(next)
        }
        val path = IntArray(df.size / HOP + 1)
        var state = strongest(delta)
        for (t in columns.lastIndex downTo 0) {
            if (t < path.size) path[t] = state
            if (t > 0) state = back[t][state]
        }
        for (t in columns.size until path.size) path[t] = path[columns.lastIndex]
        return path
    }

    /** Pettine sull'autocorrelazione: quanto torna regolare il pezzo per ogni durata di battito. */
    private fun resonance(frame: DoubleArray, weight: DoubleArray): DoubleArray {
        lift(frame)
        val acf = DoubleArray(WINDOW) { lag ->
            var sum = 0.0
            for (n in 0 until WINDOW - lag) sum += frame[n] * frame[n + lag]
            sum / (WINDOW - lag)
        }
        val out = DoubleArray(PERIODS)
        for (i in 2 until PERIODS) for (a in 1..4) for (b in 1 - a..a - 1) {
            out[i - 1] += acf[a * i + b - 1] * weight[i - 1] / (2.0 * a - 1.0)
        }
        lift(out)
        var sum = 0.0
        for (i in out.indices) {
            out[i] += EPS
            sum += out[i]
        }
        for (i in out.indices) out[i] /= sum + EPS
        return out
    }

    /** Toglie la media intorno, così restano solo le punte. */
    private fun lift(data: DoubleArray) {
        val smooth = DoubleArray(data.size) { i ->
            val first = maxOf(0, i - 8)
            val last = minOf(data.lastIndex, i + 7)
            var sum = 0.0
            for (k in first..last) sum += data[k]
            sum / (last - first + 1)
        }
        for (i in data.indices) data[i] = (data[i] - smooth[i]).coerceAtLeast(0.0)
    }

    private fun normalized(values: DoubleArray): DoubleArray {
        val sum = values.sum() + EPS
        for (i in values.indices) values[i] /= sum
        return values
    }

    private fun strongest(values: DoubleArray): Int {
        var best = 0
        for (i in values.indices) if (values[i] > values[best]) best = i
        return best
    }

    /** La catena di battiti che raccoglie più colpi restando vicina alla durata data (programmazione dinamica). */
    private fun follow(df: DoubleArray, periods: IntArray): List<Int> {
        val score = DoubleArray(df.size)
        val link = IntArray(df.size)
        var known = 0
        var weights = DoubleArray(0)
        for (i in df.indices) {
            val period = periods[i / HOP].coerceAtLeast(2)
            if (period != known) {
                known = period
                val count = -period / 2 + 2 * period + 1
                weights = DoubleArray(count) { j ->
                    val x = TIGHTNESS * ln(((2.0 * period).roundToInt() - j) / period.toDouble())
                    exp(-0.5 * x * x)
                }
            }
            var best = 0.0
            var from = 0
            for (j in weights.indices) {
                val k = i - 2 * period + j
                if (k < 0) continue
                val value = weights[j] * score[k]
                if (value > best) {
                    best = value
                    from = k
                }
            }
            score[i] = ALPHA * best + (1 - ALPHA) * df[i]
            link[i] = from
        }
        val tail = (df.size - periods.last()).coerceAtLeast(0)
        var at = tail
        for (i in tail until df.size) if (score[i] > score[at]) at = i
        val out = ArrayList<Int>()
        out += at
        while (link[at] > 0 && link[at] != at) {
            at = link[at]
            out += at
        }
        return out.asReversed()
    }

    private const val MIN_BEATS = 16
    private const val PART_SECONDS = 30.0
    /** Sotto questa regolarità il «tempo» è inventato (parlato, musica senza ritmo). */
    private const val STEADY = 0.9
}

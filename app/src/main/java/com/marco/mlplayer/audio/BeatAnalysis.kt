package com.marco.mlplayer.audio

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

/** Ritmo e silenzi di uno spezzone di brano. I tempi sono in ms dall'inizio dello spezzone. */
data class Beats(
    /** Battiti al minuto, 0 = ritmo non riconosciuto. */
    val bpm: Double,
    /** Posizione del primo battito. */
    val firstBeatMs: Long,
    /** Primo e ultimo istante in cui si sente qualcosa. */
    val soundStartMs: Long,
    val soundEndMs: Long,
) {
    val periodMs: Double get() = if (bpm > 0) 60_000.0 / bpm else 0.0
}

/** Come passare dal brano A al brano B. */
data class MixPlan(
    /** Posizione in A dove inizia il passaggio. */
    val startMs: Long,
    /** Durata del passaggio. */
    val overlapMs: Long,
    /** Posizione da cui parte B. */
    val inMs: Long,
    /** Velocità di A durante il passaggio per andare al tempo di B (1 = invariata). */
    val speedA: Float,
    /** Battiti di A e di B (posizione di un battito e periodo) da tenere allineati; periodo 0 = solo dissolvenza. */
    val beatA: Long = 0,
    val periodA: Double = 0.0,
    val beatB: Long = 0,
    val periodB: Double = 0.0,
) {
    val matched: Boolean get() = periodA > 0 && periodB > 0
}

object BeatAnalysis {
    private const val HOP_MS = 10
    private const val MIN_BPM = 70.0
    private const val MAX_BPM = 180.0
    /** Differenza di tempo massima che si corregge (oltre si sentirebbe troppo). */
    const val MAX_STRETCH = 0.08
    private const val PLAIN_MS = 6_000L

    fun analyze(pcm: FloatArray, rate: Int): Beats {
        val hop = rate * HOP_MS / 1000
        val n = if (hop > 0) pcm.size / hop else 0
        if (n == 0) return Beats(0.0, 0, 0, 0)
        val rms = DoubleArray(n)
        val high = DoubleArray(n)
        var prev = 0f
        for (i in 0 until n) {
            var e = 0.0
            var h = 0.0
            for (j in i * hop until (i + 1) * hop) {
                val v = pcm[j]
                e += v * v
                val d = v - prev
                h += d * d
                prev = v
            }
            rms[i] = sqrt(e / hop)
            high[i] = sqrt(h / hop)
        }
        val gate = max(0.008, rms.max() * 0.06)
        val first = rms.indexOfFirst { it > gate }
        val last = rms.indexOfLast { it > gate }
        if (first < 0) return Beats(0.0, 0, 0, 0)
        val start = first * HOP_MS.toLong()
        val end = (last + 1) * HOP_MS.toLong()

        // attacchi: quanto cresce il volume (intero e sulle alte frequenze) da un passo al successivo
        val onset = DoubleArray(n)
        for (i in 1 until n) {
            onset[i] = max(0.0, ln(rms[i] + 1e-3) - ln(rms[i - 1] + 1e-3)) +
                max(0.0, ln(high[i] + 1e-3) - ln(high[i - 1] + 1e-3))
        }
        val mean = onset.average()
        for (i in 0 until n) onset[i] = onset[i] - mean

        val minLag = (60_000.0 / MAX_BPM / HOP_MS).toInt()
        val maxLag = (60_000.0 / MIN_BPM / HOP_MS).roundToInt() + 1
        if (n < maxLag * 4) return Beats(0.0, 0, start, end)
        fun corr(lag: Int): Double {
            var s = 0.0
            for (i in lag until n) s += onset[i] * onset[i - lag]
            return s / (n - lag)
        }
        val zero = corr(0)
        if (zero <= 1e-9) return Beats(0.0, 0, start, end)
        var bestLag = 0
        var best = 0.0
        var bestScore = 0.0
        for (lag in minLag..maxLag) {
            // il doppio del periodo conferma il ritmo; lieve preferenza per i tempi vicini a 120
            val c = corr(lag)
            val bpm = 60_000.0 / (lag * HOP_MS)
            val score = (c + 0.5 * corr(lag * 2)) * (1.0 - 0.15 * abs(ln(bpm / 120.0)))
            if (score > bestScore) { bestScore = score; best = c; bestLag = lag }
        }
        if (bestLag == 0 || best / zero < 0.08) return Beats(0.0, 0, start, end)

        // periodo più preciso del passo, misurato su più battiti
        var k = 8
        while (k > 1 && bestLag * k + k >= n / 2) k /= 2
        var longLag = bestLag * k
        var longBest = corr(longLag)
        for (lag in bestLag * k - k / 2 - 1..bestLag * k + k / 2 + 1) {
            val c = corr(lag)
            if (c > longBest) { longBest = c; longLag = lag }
        }
        val period = longLag.toDouble() / k

        var phase = 0
        var phaseScore = -Double.MAX_VALUE
        for (p in 0 until period.toInt()) {
            var s = 0.0
            var x = p.toDouble()
            while (x < n) { s += onset[x.toInt()]; x += period }
            if (s > phaseScore) { phaseScore = s; phase = p }
        }
        return Beats(60_000.0 / (period * HOP_MS), phase * HOP_MS.toLong(), start, end)
    }

    /** Velocità da dare ad A per andare a tempo con B (considerando anche metà e doppio), null se troppo distanti. */
    fun speedFor(bpmA: Double, bpmB: Double): Double? {
        if (bpmA <= 0 || bpmB <= 0) return null
        return listOf(bpmB / bpmA, bpmB * 2 / bpmA, bpmB / 2 / bpmA)
            .filter { abs(it - 1) <= MAX_STRETCH }
            .minByOrNull { abs(it - 1) }
    }

    /**
     * [tail] è l'analisi della fine di A, iniziata a [tailStartMs]; [head] quella dell'inizio di B.
     * Senza analisi (null) si fa una dissolvenza incrociata di 6 secondi.
     */
    fun plan(durationA: Long, tail: Beats?, tailStartMs: Long, head: Beats?): MixPlan {
        // il silenzio in coda non conta: il passaggio finisce dove finisce la musica
        val endA = if (tail != null && tail.soundEndMs > 0) (tailStartMs + tail.soundEndMs).coerceAtMost(durationA) else durationA
        val silenceB = head?.soundStartMs ?: 0L
        val speed = if (tail != null && head != null) speedFor(tail.bpm, head.bpm) else null
        if (tail == null || head == null || speed == null) {
            return MixPlan((endA - PLAIN_MS - 300).coerceAtLeast(0), PLAIN_MS, silenceB, 1f)
        }
        val overlap = (head.periodMs * 16).roundToLong().coerceIn(6_000L, 14_000L)
        var start = (endA - (overlap * speed).toLong() - 300).coerceAtLeast(0)
        // parte su un battito di A e B entra sul suo primo battito
        val beatA = tailStartMs + tail.firstBeatMs
        val p = tail.periodMs
        start = (beatA + kotlin.math.floor((start - beatA) / p) * p).roundToLong().coerceAtLeast(0)
        var inB = head.firstBeatMs
        while (inB < silenceB - 50) inB += head.periodMs.roundToLong()
        return MixPlan(start, overlap, inB, speed.toFloat(), beatA, p, head.firstBeatMs, head.periodMs)
    }

    /** Scarto tra le fasi dei battiti di A e B, in frazioni di battito (-0,5..0,5): positivo = A è indietro. */
    fun phaseError(plan: MixPlan, posA: Long, posB: Long): Double {
        if (!plan.matched) return 0.0
        fun frac(v: Double) = v - kotlin.math.floor(v)
        val d = frac((posB - plan.beatB) / plan.periodB) - frac((posA - plan.beatA) / plan.periodA)
        return d - d.roundToInt()
    }
}

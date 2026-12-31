package com.marco.mlplayer.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/** Filtro K di ITU-R BS.1770: uno scaffale sugli alti e un passa-alto, i pesi con cui si misura il volume percepito. */
class KWeighting(private val sampleRate: Int) {
    /** b0 b1 b2 a1 a2 dei due stadi. */
    private val shelf: DoubleArray
    private val highPass: DoubleArray

    init {
        val k1 = tan(PI * 1681.974450955533 / sampleRate)
        val q1 = 0.7071752369554196
        val vh = 10.0.pow(3.999843853973347 / 20.0)
        val vb = vh.pow(0.4996667741545416)
        val a0 = 1.0 + k1 / q1 + k1 * k1
        shelf = doubleArrayOf(
            (vh + vb * k1 / q1 + k1 * k1) / a0, 2.0 * (k1 * k1 - vh) / a0, (vh - vb * k1 / q1 + k1 * k1) / a0,
            2.0 * (k1 * k1 - 1.0) / a0, (1.0 - k1 / q1 + k1 * k1) / a0,
        )
        val k2 = tan(PI * 38.13547087602444 / sampleRate)
        val q2 = 0.5003270373238773
        val d = 1.0 + k2 / q2 + k2 * k2
        highPass = doubleArrayOf(1.0, -2.0, 1.0, 2.0 * (k2 * k2 - 1.0) / d, (1.0 - k2 / q2 + k2 * k2) / d)
    }

    /** Memoria dei due stadi per un canale. */
    class Channel { internal val z = DoubleArray(4) }

    fun filter(x: Double, c: Channel): Double {
        val z = c.z
        val y = shelf[0] * x + z[0]
        z[0] = shelf[1] * x - shelf[3] * y + z[1]
        z[1] = shelf[2] * x - shelf[4] * y
        val o = highPass[0] * y + z[2]
        z[2] = highPass[1] * y - highPass[3] * o + z[3]
        z[3] = highPass[2] * y - highPass[4] * o
        return o
    }

    /** Peso in potenza (lineare) alla frequenza [hz]. */
    fun power(hz: Double): Double = gain2(shelf, hz) * gain2(highPass, hz)

    private fun gain2(c: DoubleArray, hz: Double): Double {
        val w = 2.0 * PI * hz / sampleRate
        val nr = c[0] + c[1] * cos(w) + c[2] * cos(2 * w)
        val ni = c[1] * sin(w) + c[2] * sin(2 * w)
        val dr = 1.0 + c[3] * cos(w) + c[4] * cos(2 * w)
        val di = c[3] * sin(w) + c[4] * sin(2 * w)
        return (nr * nr + ni * ni) / (dr * dr + di * di)
    }
}

/**
 * Volume percepito in LUFS (ITU-R BS.1770-4 / EBU R128): momentaneo (400 ms), breve (3 s) e integrato, cioè la
 * media dall'ultimo [reset] senza silenzi e passaggi molto bassi. Solo stereo; si usa da un thread alla volta.
 */
class LoudnessMeter {
    private var rate = 0
    private lateinit var k: KWeighting
    private var left = KWeighting.Channel()
    private var right = KWeighting.Channel()

    /** Energia degli ultimi 30 blocchi da 100 ms. */
    private val blocks = DoubleArray(SHORT_BLOCKS)
    private var blockCount = 0L
    private var sum = 0.0
    private var inBlock = 0
    private var blockSize = 1

    /** Istogramma a passi di 0,1 LU delle finestre da 400 ms, per l'integrato. */
    private val histEnergy = DoubleArray(BINS)
    private val histCount = LongArray(BINS)

    var momentary = SILENCE; private set
    var shortTerm = SILENCE; private set
    var integrated = SILENCE; private set

    fun reset() {
        left = KWeighting.Channel()
        right = KWeighting.Channel()
        blocks.fill(0.0)
        blockCount = 0
        sum = 0.0
        inBlock = 0
        histEnergy.fill(0.0)
        histCount.fill(0)
        momentary = SILENCE; shortTerm = SILENCE; integrated = SILENCE
    }

    fun push(l: FloatArray, r: FloatArray, n: Int, sampleRate: Int) {
        if (sampleRate <= 0) return
        if (sampleRate != rate) {
            rate = sampleRate
            k = KWeighting(sampleRate)
            blockSize = (sampleRate / 10).coerceAtLeast(1)
            reset()
        }
        for (i in 0 until n) {
            val a = k.filter(l[i].toDouble(), left)
            val b = k.filter(r[i].toDouble(), right)
            sum += a * a + b * b
            if (++inBlock >= blockSize) endBlock()
        }
    }

    private fun endBlock() {
        blocks[(blockCount % SHORT_BLOCKS).toInt()] = sum / blockSize
        blockCount++
        sum = 0.0
        inBlock = 0
        if (blockCount < MOMENTARY_BLOCKS) return
        val m = mean(MOMENTARY_BLOCKS)
        momentary = lufs(m)
        shortTerm = lufs(mean(minOf(blockCount, SHORT_BLOCKS.toLong()).toInt()))
        if (momentary <= ABSOLUTE_GATE) return
        val bin = ((momentary - ABSOLUTE_GATE) * 10).toInt().coerceIn(0, BINS - 1)
        histEnergy[bin] += m
        histCount[bin]++
        integrated = gatedMean()
    }

    private fun mean(n: Int): Double {
        var s = 0.0
        for (i in 1..n) s += blocks[((blockCount - i) % SHORT_BLOCKS).toInt()]
        return s / n
    }

    /** Media delle finestre sopra la soglia relativa (10 LU sotto la media). */
    private fun gatedMean(): Float {
        val gate = lufs(histEnergy.sum() / histCount.sum()) - 10f
        val from = ((gate - ABSOLUTE_GATE) * 10).toInt().coerceIn(0, BINS - 1)
        var e = 0.0
        var c = 0L
        for (i in from until BINS) { e += histEnergy[i]; c += histCount[i] }
        return if (c == 0L) SILENCE else lufs(e / c)
    }

    companion object {
        /** Valore di «niente da misurare». */
        const val SILENCE = -120f
        private const val ABSOLUTE_GATE = -70f
        private const val MOMENTARY_BLOCKS = 4
        private const val SHORT_BLOCKS = 30
        private const val BINS = 800

        private fun lufs(energy: Double): Float =
            if (energy <= 1e-12) SILENCE else (-0.691 + 10.0 * log10(energy)).toFloat()

        /**
         * Quanto cambia il volume percepito passando da una curva di equalizzazione ([db] alle frequenze [freqs],
         * a passi uguali in ottave): media pesata K su uno spettro simile al rumore rosa, vicino a quello della musica.
         */
        fun curveLoudness(freqs: DoubleArray, db: DoubleArray): Double {
            if (freqs.isEmpty() || freqs.size != db.size) return 0.0
            val k = KWeighting(48_000)
            var flat = 0.0
            var shaped = 0.0
            for (i in freqs.indices) {
                val w = k.power(freqs[i])
                flat += w
                shaped += w * 10.0.pow(db[i] / 10.0)
            }
            return 10.0 * log10(shaped / flat)
        }
    }
}

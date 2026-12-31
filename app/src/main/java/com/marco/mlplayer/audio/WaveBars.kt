package com.marco.mlplayer.audio

import kotlin.math.pow
import kotlin.math.sqrt

/** Altezze delle barre della forma d'onda di un brano, riempite a pezzi mentre si decodifica. */
class WaveBars(private val durationMs: Long, private val count: Int = COUNT) {
    private val energy = DoubleArray(count)
    private val samples = LongArray(count)

    /** Aggiunge un pezzo mono che comincia a [startMs]. */
    fun add(pcm: FloatArray, sampleRate: Int, startMs: Double) {
        if (durationMs <= 0 || sampleRate <= 0) return
        val barsPerSample = count * 1000.0 / sampleRate / durationMs
        val first = startMs * count / durationMs
        for (i in pcm.indices) {
            val b = (first + i * barsPerSample).toInt()
            if (b !in 0 until count) continue
            energy[b] += pcm[i].toDouble() * pcm[i]
            samples[b]++
        }
    }

    /** Aggiunge un pezzetto già misurato: somma dei quadrati di [n] campioni che cominciano a [startMs]. */
    fun addEnergy(sum: Double, n: Int, startMs: Double) {
        if (durationMs <= 0) return
        val b = (startMs * count / durationMs).toInt()
        if (b !in 0 until count) return
        synchronized(this) {
            energy[b] += sum
            samples[b] += n.toLong()
        }
    }

    /** Ogni quanti millisecondi prendere un assaggio: almeno uno per barra, uno ogni secondo e mezzo al massimo. */
    val everyMs: Long
        get() {
            val bar = durationMs.toDouble() / count
            return (bar / maxOf(1.0, Math.round(bar / 1_500.0).toDouble())).toLong().coerceAtLeast(1L)
        }

    /** Barre 0..1 rispetto alla più forte trovata finora; 0 dove il brano non è ancora stato letto. */
    @Synchronized
    fun heights(): FloatArray {
        val rms = DoubleArray(count) { if (samples[it] == 0L) 0.0 else sqrt(energy[it] / samples[it]) }
        val top = rms.max()
        // un po' di contrasto: le parti forti di un brano compresso altrimenti sembrano tutte uguali
        return FloatArray(count) { if (top <= 0.0) 0f else (rms[it] / top).pow(1.4).toFloat() }
    }

    companion object {
        const val COUNT = 120
        /** Quanto dura un assaggio: circa un battito, così ogni barra comprende una cassa. */
        const val KEEP_MS = 480L

        fun toBytes(h: FloatArray) = ByteArray(h.size) { (h[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte() }
        fun fromBytes(b: ByteArray): FloatArray? =
            if (b.size != COUNT) null else FloatArray(COUNT) { (b[it].toInt() and 0xFF) / 255f }
    }
}

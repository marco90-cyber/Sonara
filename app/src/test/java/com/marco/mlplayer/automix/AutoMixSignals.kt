// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Synthetic music with a known answer: tempo, bar phase, key and level contour. */
internal object AutoMixSignals {
    const val RATE = 11_025

    /**
     * Drums plus a chord pad. Kick on beat 1 (loud) and 3 (soft), snare on
     * 2 and 4; the pad cycles Am-F-C-G, diatonic to A minor / C major (8A/8B).
     */
    fun song(
        bpm: Double,
        seconds: Double,
        firstDownbeatS: Double = 0.0,
        leadSilenceS: Double = 0.0,
        tailSilenceS: Double = 0.0,
        fadeOutS: Double = 0.0,
        padLevel: Double = 0.06,
        seed: Int = 1,
    ): FloatArray {
        val total = ((leadSilenceS + seconds + tailSilenceS) * RATE).toInt()
        val out = FloatArray(total)
        val random = Random(seed)
        val musicStart = (leadSilenceS * RATE).toInt()
        val musicEnd = ((leadSilenceS + seconds) * RATE).toInt()
        val beat = 60.0 / bpm
        // Beats from the first downbeat, plus any pickup beats before it.
        var k = -kotlin.math.floor(firstDownbeatS / beat).toInt()
        while (true) {
            val t = leadSilenceS + firstDownbeatS + k * beat
            if (t >= leadSilenceS + seconds) break
            if (t >= leadSilenceS) {
                val slot = Math.floorMod(k, 4)
                when (slot) {
                    0 -> kick(out, t, 0.7, musicEnd)
                    2 -> kick(out, t, 0.35, musicEnd)
                    else -> snare(out, t, 0.22, random, musicEnd)
                }
            }
            k++
        }
        val chords = arrayOf(
            doubleArrayOf(110.0, 130.81, 164.81, 220.0),
            doubleArrayOf(87.31, 110.0, 130.81, 174.61),
            doubleArrayOf(130.81, 164.81, 196.0, 261.63),
            doubleArrayOf(98.0, 123.47, 146.83, 196.0),
        )
        for (i in musicStart until musicEnd) {
            val t = (i - musicStart).toDouble() / RATE
            val chord = chords[((t / 2.0).toInt()) % chords.size]
            var pad = 0.0
            for (f in chord) pad += sin(2 * PI * f * t)
            out[i] += (pad * padLevel / chord.size + random.nextDouble(-0.004, 0.004)).toFloat()
        }
        if (fadeOutS > 0) {
            val fadeStart = musicEnd - (fadeOutS * RATE).toInt()
            for (i in fadeStart until musicEnd) {
                val dB = -60.0 * (i - fadeStart) / (musicEnd - fadeStart)
                out[i] = (out[i] * Math.pow(10.0, dB / 20)).toFloat()
            }
        }
        return out
    }

    private fun kick(out: FloatArray, t: Double, amp: Double, end: Int) {
        val start = (t * RATE).toInt()
        for (i in 0 until (0.25 * RATE).toInt()) {
            val index = start + i
            if (index >= end) break
            val s = i.toDouble() / RATE
            out[index] += (amp * exp(-s / 0.08) * sin(2 * PI * (55.0 + 60.0 * exp(-s / 0.02)) * s)).toFloat()
        }
    }

    private fun snare(out: FloatArray, t: Double, amp: Double, random: Random, end: Int) {
        val start = (t * RATE).toInt()
        for (i in 0 until (0.12 * RATE).toInt()) {
            val index = start + i
            if (index >= end) break
            out[index] += (amp * exp(-i.toDouble() / RATE / 0.03) * random.nextDouble(-1.0, 1.0)).toFloat()
        }
    }

    /** Musica da ballo: cassa su ogni battito, rullante su 2 e 4 e un piatto in levare molto più brillante della cassa. */
    fun dance(bpm: Double, seconds: Double, firstDownbeatS: Double, seed: Int = 3, kicks: Boolean = true): FloatArray {
        val out = FloatArray((seconds * RATE).toInt())
        val random = Random(seed)
        val beat = 60.0 / bpm
        var k = -kotlin.math.floor(firstDownbeatS / beat).toInt()
        while (firstDownbeatS + k * beat < seconds) {
            val t = firstDownbeatS + k * beat
            if (t >= 0) {
                if (kicks) kick(out, t, 0.7, out.size)
                if (kicks && Math.floorMod(k, 2) == 1) snare(out, t, 0.25, random, out.size)
                var last = 0.0
                val start = ((t + beat / 2) * RATE).toInt()
                for (i in 0 until (0.14 * RATE).toInt()) {
                    if (start + i >= out.size) break
                    val n = random.nextDouble(-1.0, 1.0)
                    out[start + i] += (0.25 * exp(-i.toDouble() / RATE / 0.05) * (n - last)).toFloat()
                    last = n
                }
            }
            k++
        }
        for (i in out.indices) out[i] += random.nextDouble(-0.004, 0.004).toFloat()
        return out
    }

    fun noise(seconds: Double, seed: Int = 7): FloatArray {
        val random = Random(seed)
        return FloatArray((seconds * RATE).toInt()) { (random.nextDouble(-0.3, 0.3)).toFloat() }
    }

    fun sine(hz: Double, seconds: Double, rate: Int, amp: Double = 0.5): FloatArray =
        FloatArray((seconds * rate).toInt()) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }

    /**
     * Un brano da ballo con una scaletta nota. Ogni parte: quante battute e cosa suona (K cassa, H piatti, B basso in
     * levare, P accordi, L melodia, N rumore che sale). Per le canzoni: k cassa su 1 e 3 e rullante su 2 e 4, R ritmo
     * reggaeton, G chitarra sottovoce, F la parte sfuma fino a sparire. Il primo battito è a [firstS].
     */
    fun arrangement(bpm: Double, parts: List<Pair<Int, String>>, firstS: Double = 0.3, seed: Int = 11): FloatArray {
        val beat = 60.0 / bpm
        val total = firstS + parts.sumOf { it.first } * 4 * beat + 0.5
        val out = FloatArray((total * RATE).toInt())
        val random = Random(seed)
        fun add(at: Double, seconds: Double, wave: (Double) -> Double) {
            val from = (at * RATE).toInt()
            for (i in 0 until (seconds * RATE).toInt()) if (from + i in out.indices) out[from + i] += wave(i.toDouble() / RATE).toFloat()
        }
        fun tone(hz: Double, t: Double, harmonics: Int) = (1..harmonics).sumOf { sin(2 * PI * hz * it * t) / it }
        var bar = 0
        for ((bars, what) in parts) {
            for (b in 0 until bars) for (q in 0 until 4) {
                val at = firstS + ((bar + b) * 4 + q) * beat
                fun boom(at: Double) = add(at, 0.25) { 0.7 * exp(-it / 0.08) * sin(2 * PI * (50 * it + 1.2 * (1 - exp(-it / 0.02)))) + 0.15 * exp(-it / 0.004) * random.nextDouble(-1.0, 1.0) }
                fun clap(at: Double) = add(at, 0.15) { 0.35 * exp(-it / 0.05) * random.nextDouble(-1.0, 1.0) }
                if ('k' in what) if (q % 2 == 0) boom(at) else clap(at)
                if ('R' in what) { boom(at); clap(at + beat * if (q % 2 == 0) 0.75 else 0.5) }
                if ('G' in what) for (h in 0..1) add(at + h * beat / 2, beat / 2) { 0.035 * exp(-it / 0.3) * tone(if ((q + h) % 2 == 0) 196.0 else 293.7, it, 4) }
                if ('K' in what) add(at, 0.25) { 0.7 * exp(-it / 0.08) * sin(2 * PI * (50 * it + 1.2 * (1 - exp(-it / 0.02)))) + 0.15 * exp(-it / 0.004) * random.nextDouble(-1.0, 1.0) }
                if ('H' in what) add(at + beat / 2, 0.1) { 0.2 * exp(-it / 0.04) * random.nextDouble(-1.0, 1.0) }
                if ('B' in what) add(at + beat / 2, beat * 0.4) { 0.25 * exp(-it / 0.25) * tone(49.0, it, 5) }
                if ('P' in what && q == 0) for (hz in listOf(196.0, 233.1, 293.7)) add(at, beat * 3.8) { 0.06 * minOf(1.0, it / 0.02) * tone(hz, it, 4) }
                if ('L' in what) for (h in 0..1) add(at + h * beat / 2, beat * 0.4) { 0.12 * exp(-it / 0.2) * tone(587.0 * (if ((q + h) % 3 == 0) 1.0 else 1.19), it, 3) }
                if ('N' in what) add(at, beat) { (0.01 + 0.14 * (b * 4 + q) / (bars * 4)) * random.nextDouble(-1.0, 1.0) }
            }
            if ('F' in what) {
                val from = ((firstS + bar * 4 * beat) * RATE).toInt()
                val length = (bars * 4 * beat * RATE).toInt()
                for (i in from until out.size) out[i] *= Math.pow(10.0, -2.0 * (i - from) / length).toFloat()
            }
            bar += bars
        }
        for (i in out.indices) out[i] = (out[i] * 0.7f + random.nextFloat() * 0.0006f).coerceIn(-1f, 1f)
        return out
    }
}

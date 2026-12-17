package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.analysis.BeatGridFit
import com.marco.mlplayer.automix.analysis.BeatThis
import com.marco.mlplayer.automix.analysis.Beats
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

class BeatThisTest {
    private val rate = BeatThis.SAMPLE_RATE

    /** Cassa su ogni quarto, rullante su 2 e 4, charleston, accordo che cambia a ogni battuta. */
    private fun dance(bpm: Double, seconds: Int, first: Double): FloatArray {
        val random = Random(1)
        val pcm = FloatArray(rate * seconds) { (random.nextFloat() - 0.5f) * 0.01f }
        fun add(at: Int, length: Int, value: (Double, Int) -> Double) {
            for (i in 0 until length) if (at + i < pcm.size) pcm[at + i] += value(i.toDouble() / rate, i).toFloat()
        }
        val beat = 60.0 / bpm
        var k = 0
        while (first + k * beat < seconds - 0.5) {
            val at = ((first + k * beat) * rate).toInt()
            add(at, 3000) { t, _ -> 0.8 * sin(2 * PI * 55 * t) * exp(-t * 25) }
            if (k % 2 == 1) add(at, 1500) { _, i -> 0.25 * (random.nextDouble() - 0.5) * 3 * exp(-i / 300.0) }
            add(at + (beat / 2 * rate).toInt(), 600) { _, i -> 0.15 * (random.nextDouble() - 0.5) * 3 * exp(-i / 100.0) }
            val chord = if ((k / 4) % 2 == 0) doubleArrayOf(220.0, 261.6, 329.6) else doubleArrayOf(174.6, 220.0, 261.6)
            add(at, (beat * rate).toInt()) { t, _ -> chord.sumOf { 0.05 * sin(2 * PI * it * t) } }
            k++
        }
        return pcm
    }

    @Test fun networkFindsTempoAndBarStart() {
        val assets = File("src/main/assets/beat")
        BeatThis(File(assets, "mel_spectrogram.onnx").readBytes(), File(assets, "beat_this_small.onnx").readBytes()).use {
            // 70 s: copre anche l'unione dei pezzi da 30 s
            val grid = BeatGridFit.fit(it.track(dance(128.0, 70, 0.3)), 0.0, false)!!
            assertEquals(128.0, grid.bpm.toDouble(), 0.1)
            val off = (grid.downbeatMs - 300.0).mod(grid.barMs)
            assertEquals(0.0, minOf(off, grid.barMs - off), 40.0)
        }
    }

    @Test fun fitIgnoresOutliersAndGaps() {
        val times = (0 until 100).filter { it !in 40..55 }.map { 500.0 + it * 468.75 + if (it == 10) 200.0 else 0.0 }
        val downs = times.filter { abs((it - 500.0) % 1875.0) < 1.0 }
        val grid = BeatGridFit.fit(Beats(times.toDoubleArray(), downs.toDoubleArray()), 1000.0, true)!!
        assertEquals(128.0, grid.bpm.toDouble(), 0.01)
        assertEquals(1500.0, grid.downbeatMs, 1.0)
    }

    @Test fun fitSurvivesExtraAndOffbeatDetections() {
        val times = ArrayList<Double>()
        for (k in 0 until 280) {
            times += 200.0 + k * 480.0
            if (k % 9 == 0) times += 200.0 + k * 480.0 + 240.0
            if (k % 13 == 0) times += 200.0 + k * 480.0 + 150.0
        }
        val grid = BeatGridFit.fit(Beats(times.toDoubleArray(), doubleArrayOf(200.0, 2120.0)), 0.0, true)!!
        assertEquals(125.0, grid.bpm.toDouble(), 0.01)
        assert(grid.confidence > 0.8f)
    }
}

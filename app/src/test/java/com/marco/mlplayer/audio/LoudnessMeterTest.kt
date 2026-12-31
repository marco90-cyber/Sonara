package com.marco.mlplayer.audio

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LoudnessMeterTest {
    private fun sine(seconds: Double, rate: Int, dbfs: Double, hz: Double = 1000.0) =
        FloatArray((seconds * rate).toInt()) { (10.0.pow(dbfs / 20) * sin(2 * PI * hz * it / rate)).toFloat() }

    private fun LoudnessMeter.feed(x: FloatArray, rate: Int) {
        // a pezzi irregolari, come arrivano dall'analizzatore
        var i = 0
        while (i < x.size) {
            val n = minOf(1477, x.size - i)
            val part = x.copyOfRange(i, i + n)
            push(part, part, n, rate)
            i += n
        }
    }

    /** EBU Tech 3341, casi 1 e 2: un tono a 1 kHz stereo a -23 dBFS misura -23 LUFS. */
    @Test
    fun referenceTone_readsItsLevel() {
        for (rate in listOf(44_100, 48_000, 96_000, 192_000)) for (level in listOf(-23.0, -33.0)) {
            val m = LoudnessMeter()
            m.feed(sine(5.0, rate, level), rate)
            assertEquals("$rate", level, m.momentary.toDouble(), 0.1)
            assertEquals("$rate", level, m.shortTerm.toDouble(), 0.1)
            assertEquals("$rate", level, m.integrated.toDouble(), 0.1)
        }
    }

    /** EBU Tech 3341, caso 3: le parti molto più basse non abbassano l'integrato. */
    @Test
    fun quietParts_areGatedOut() {
        val m = LoudnessMeter()
        m.feed(sine(10.0, 48_000, -36.0), 48_000)
        m.feed(sine(60.0, 48_000, -23.0), 48_000)
        m.feed(sine(10.0, 48_000, -36.0), 48_000)
        assertEquals(-23.0, m.integrated.toDouble(), 0.1)
    }

    @Test
    fun silence_hasNoReading() {
        val m = LoudnessMeter()
        m.feed(FloatArray(48_000 * 2), 48_000)
        assertEquals(LoudnessMeter.SILENCE, m.integrated, 0f)
        m.feed(sine(2.0, 48_000, -20.0), 48_000)
        m.reset()
        assertEquals(LoudnessMeter.SILENCE, m.momentary, 0f)
    }

    @Test
    fun curveLoudness_followsTheCurve() {
        val f = DoubleArray(160) { 20.0 * 1000.0.pow(it / 159.0) }
        assertEquals(0.0, LoudnessMeter.curveLoudness(f, DoubleArray(160)), 1e-9)
        assertEquals(-4.0, LoudnessMeter.curveLoudness(f, DoubleArray(160) { -4.0 }), 1e-9)
        val bass = LoudnessMeter.curveLoudness(f, DoubleArray(160) { if (f[it] < 60) 6.0 else 0.0 })
        val presence = LoudnessMeter.curveLoudness(f, DoubleArray(160) { if (f[it] in 2000.0..5000.0) 6.0 else 0.0 })
        assertTrue("bassi $bass presenza $presence", bass in 0.1..1.5 && presence > bass)
    }
}

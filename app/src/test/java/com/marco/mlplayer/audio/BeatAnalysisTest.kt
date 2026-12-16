package com.marco.mlplayer.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class BeatAnalysisTest {
    private val rate = 16_000

    /** Colpi di rumore a tempo, con silenzio prima e dopo. */
    private fun clicks(bpm: Double, leadMs: Int = 0, tailMs: Int = 0, seconds: Int = 30): FloatArray {
        val pcm = FloatArray(rate * seconds)
        val r = Random(1)
        val period = rate * 60.0 / bpm
        var x = leadMs * rate / 1000.0
        val end = pcm.size - tailMs * rate / 1000
        while (x < end) {
            for (i in 0 until 800) {
                val k = x.toInt() + i
                if (k < end) pcm[k] = (r.nextFloat() - 0.5f) * (1f - i / 800f) + 0.1f * sin(i * 0.05f)
            }
            x += period
        }
        return pcm
    }

    @Test fun findsTempoAndPhase() {
        for (bpm in listOf(90.0, 120.0, 128.0, 140.0)) {
            val b = BeatAnalysis.analyze(clicks(bpm, leadMs = 500), rate)
            assertEquals(bpm, b.bpm, 1.0)
            val off = (b.firstBeatMs - 500) / b.periodMs
            assertTrue("fase a $bpm", abs(off - Math.round(off)) < 0.08)
        }
    }

    @Test fun findsSilence() {
        val b = BeatAnalysis.analyze(clicks(120.0, leadMs = 2000, tailMs = 4000), rate)
        assertTrue(abs(b.soundStartMs - 2000) <= 30)
        assertTrue(b.soundEndMs in 25_000..26_050)
        assertEquals(0.0, BeatAnalysis.analyze(FloatArray(rate * 10), rate).bpm, 0.0)
    }

    @Test fun speedIncludesHalfAndDouble() {
        assertEquals(1.05, BeatAnalysis.speedFor(120.0, 126.0)!!, 1e-9)
        assertEquals(1.0, BeatAnalysis.speedFor(140.0, 70.0)!!, 1e-9)
        assertNull(BeatAnalysis.speedFor(100.0, 125.0))
    }

    @Test fun planWithoutAnalysisIsPlainCrossfade() {
        val p = BeatAnalysis.plan(200_000, null, 170_000, null)
        assertFalse(p.matched)
        assertEquals(6_000, p.overlapMs)
        assertEquals(1f, p.speedA)
        assertEquals(193_700, p.startMs)
    }

    @Test fun planStartsOnBeatBeforeSilence() {
        val tail = Beats(120.0, 100, 0, 25_000)
        val head = Beats(123.0, 40, 30, 30_000)
        val p = BeatAnalysis.plan(200_000, tail, 170_000, head)
        assertTrue(p.matched)
        assertEquals(0, (p.startMs - 170_100) % 500)
        assertTrue(p.startMs + p.overlapMs * p.speedA < 195_100)
        assertEquals(40, p.inMs)
        assertEquals(0.0, BeatAnalysis.phaseError(p, p.beatA, p.beatB), 1e-9)
    }
}

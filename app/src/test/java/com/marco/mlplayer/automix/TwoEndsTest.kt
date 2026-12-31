package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.AutoMixSignals.RATE
import com.marco.mlplayer.automix.analysis.BeatGrid
import com.marco.mlplayer.automix.analysis.MixxxBeats
import com.marco.mlplayer.automix.analysis.TrackAnalyzer
import com.marco.mlplayer.automix.analysis.TwoEnds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/** Il secondo parere di Mixxx e l'accordo tra inizio e fine del brano. */
class TwoEndsTest {
    private val bpm = 126.0
    private val beat = 60_000.0 / bpm

    /** Inizio e fine di un brano a tempo costante: la fine comincia a [startBeats] battiti dall'inizio. */
    private fun ends(startBeats: Double): Pair<TrackAnalyzer.Reading, TrackAnalyzer.Reading> {
        val first = TrackAnalyzer.read(AutoMixSignals.dance(bpm, 60.0, 0.4), RATE, 0.0, dj = true)
        val last = TrackAnalyzer.read(AutoMixSignals.dance(bpm, 60.0, 0.4), RATE, startBeats * beat, dj = true)
        return first to last
    }

    private fun beatsApart(a: BeatGrid?, b: BeatGrid?) = (b!!.downbeatMs - a!!.downbeatMs) / beat

    @Test
    fun mixxx_readsTheTempo_andRefusesNoise() {
        for (bpm in listOf(92.0, 124.0, 138.5)) {
            val tempo = MixxxBeats.tempo(AutoMixSignals.dance(bpm, 60.0, 0.3), RATE)
            assertNotNull("$bpm", tempo)
            val ratio = tempo!!.bpm / bpm
            assertTrue("$bpm letto ${tempo.bpm}", listOf(0.5, 1.0, 2.0).any { abs(ratio / it - 1) < 0.005 })
        }
        val random = Random(3)
        assertNull(MixxxBeats.tempo(FloatArray(60 * RATE) { random.nextFloat() * 0.2f - 0.1f }, RATE)?.takeIf { it.steady > 0.9 })
        assertNull(MixxxBeats.tempo(FloatArray(60 * RATE), RATE))
    }

    @Test
    fun aligned_staysAsItIs() {
        val (a, b) = ends(256.0)
        val result = TwoEnds.reconcile(a, b)
        assertNull(result.note)
        assertEquals(a.grid, result.intro?.grid)
        assertEquals(b.grid, result.outro?.grid)
    }

    /** Un capo letto sul levare: contando i battiti in mezzo si corregge quello meno sicuro. */
    @Test
    fun halfABeatOff_isMovedBack() {
        val (a, b) = ends(256.0)
        val wrong = b.otherSide()
        assertTrue(wrong.side < b.side)
        val result = TwoEnds.reconcile(a, wrong)
        val apart = beatsApart(result.intro?.grid, result.outro?.grid)
        assertEquals(0.0, abs(apart - Math.round(apart)), 0.06)
        assertEquals(a.grid!!.downbeatMs, result.intro!!.grid!!.downbeatMs, 1.0)
    }

    /** I due capi non sono d'accordo su dove comincia la battuta: dopo devono esserlo. */
    @Test
    fun barStart_becomesTheSame() {
        for (turn in 1..3) {
            val (a, b) = ends(256.0)
            val result = TwoEnds.reconcile(a, b.turned(turn))
            val apart = Math.round(beatsApart(result.intro?.grid, result.outro?.grid))
            assertEquals("girato di $turn", 0L, Math.floorMod(apart, 4L))
        }
    }

    /** Tempo diverso tra inizio e fine (dal vivo): non si tocca niente. */
    @Test
    fun differentTempo_isLeftAlone() {
        val a = TrackAnalyzer.read(AutoMixSignals.dance(124.0, 60.0, 0.4), RATE, 0.0, dj = true)
        val b = TrackAnalyzer.read(AutoMixSignals.dance(125.0, 60.0, 0.4), RATE, 180_000.0, dj = true)
        val result = TwoEnds.reconcile(a, b)
        assertEquals(a.grid, result.intro?.grid)
        assertEquals(b.grid, result.outro?.grid)
    }
}

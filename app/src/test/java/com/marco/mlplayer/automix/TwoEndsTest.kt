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

    /** Un capo letto sul levare o su un sedicesimo: contando i battiti in mezzo si corregge quello che sbaglia. */
    @Test
    fun offTheBeat_isMovedBack() {
        for (quarters in 1..3) {
            val (a, b) = ends(256.0)
            val wrong = b.shifted(quarters)
            assertTrue("${wrong.sides.toList()}", wrong.sides.max() > 0)
            val result = TwoEnds.reconcile(a, wrong)
            val apart = beatsApart(result.intro?.grid, result.outro?.grid)
            assertEquals("$quarters", 0.0, abs(apart - Math.round(apart)), 0.06)
            assertEquals(a.grid!!.downbeatMs, result.intro!!.grid!!.downbeatMs, 1.0)
        }
    }

    /** Piatti sui sedicesimi e cassa: il battito è la cassa, non un sedicesimo. */
    @Test
    fun sixteenthHats_doNotStealTheBeat() {
        val pcm = AutoMixSignals.dance(bpm, 60.0, 0.4)
        val random = Random(5)
        var t = 0.4 + beat / 4000
        while (t < 59.5) {
            for (k in 0..1) {
                val from = ((t + k * beat / 2000) * RATE).toInt()
                for (i in 0 until RATE / 25) pcm[from + i] += (0.3 * Math.exp(-i / (RATE * 0.012)) * (random.nextDouble() * 2 - 1)).toFloat()
            }
            t += beat / 1000
        }
        val grid = TrackAnalyzer.analyze(pcm, RATE, 0.0, dj = true).grid!!
        val off = (grid.downbeatMs - 400.0) / beat
        assertEquals("fuori di $off battiti", 0.0, abs(off - Math.round(off)), 0.06)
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

    /** Lo stesso tempo contato una volta intero e una doppio: dopo i due capi usano lo stesso numero. */
    @Test
    fun octaves_becomeTheSame() {
        val (a, b) = ends(256.0)
        val result = TwoEnds.reconcile(a, b.at(bpm * 2))
        assertEquals(result.intro!!.grid!!.bpm, result.outro!!.grid!!.bpm, 0.05f)
        assertEquals(bpm.toFloat(), result.outro!!.grid!!.bpm, 0.05f)
    }

    /** Un'intro suonata 45 ms in ritardo sul resto del brano: la griglia resta quella del brano e lo scarto si misura. */
    @Test
    fun lateIntro_isMeasured() {
        val late = 0.045
        val split = (16 * 4 * beat / 1000 + 0.3).let { (it * RATE).toInt() }
        val pcm = AutoMixSignals.dance(bpm, 80.0, 0.4)
        AutoMixSignals.dance(bpm, 80.0, 0.4 + late).copyInto(pcm, 0, 0, split)
        val window = TrackAnalyzer.read(pcm, RATE, 0.0, dj = true).analysis
        val off = (window.grid!!.downbeatMs - 400.0) / beat
        assertEquals("fuori di $off battiti", 0.0, abs(off - Math.round(off)), 0.03)
        val shifts = window.barShifts
        assertTrue("$shifts", shifts.take(3).all { abs(it - 45) <= 8 } && shifts.drop(5).all { it == 0 })
        // e un brano tutto sulla griglia non ne ha
        assertTrue(TrackAnalyzer.read(AutoMixSignals.dance(bpm, 80.0, 0.4), RATE, 0.0, dj = true).analysis.barShifts.all { it == 0 })
    }

    /** Un finale con pochi colpi chiari in mezzo ad altri a caso: da solo non basta, ma l'inizio dice lo stesso tempo. */
    @Test
    fun unclearEnd_isConfirmedByTheStart() {
        val first = TrackAnalyzer.read(AutoMixSignals.dance(bpm, 60.0, 0.4), RATE, 0.0, dj = true)
        var unclear = 0
        var saved = 0
        for (seed in 1..24) {
            val random = Random(seed)
            val pcm = AutoMixSignals.dance(bpm, 60.0, 0.4)
            for (i in pcm.indices) pcm[i] *= 0.02f + 0.01f * (seed % 6)
            repeat(500) {
                val from = (random.nextDouble() * 59 * RATE).toInt()
                val loud = 0.1 + 0.5 * random.nextDouble()
                for (i in 0 until RATE / 20) pcm[from + i] += (loud * Math.exp(-i / (RATE * 0.015)) * (random.nextDouble() * 2 - 1)).toFloat()
            }
            val last = TrackAnalyzer.read(pcm, RATE, 256 * beat, dj = true)
            if ((last.grid?.confidence ?: 0f) >= 0.6f) continue
            unclear++
            val grid = TwoEnds.reconcile(first, last).outro?.grid?.takeIf { it.confidence >= 0.6f } ?: continue
            saved++
            val off = (grid.downbeatMs - 400.0) / beat
            assertEquals("$seed: fuori di $off battiti", 0.0, abs(off - Math.round(off)), 0.1)
        }
        assertTrue("$unclear incerti, $saved confermati", unclear > 2 && saved * 2 > unclear)
    }

    /** Solo rumore: nessuno può confermarlo. */
    @Test
    fun noise_isNeverConfirmed() {
        val first = TrackAnalyzer.read(AutoMixSignals.dance(bpm, 60.0, 0.4), RATE, 0.0, dj = true)
        val wrong = (1..12).count { seed ->
            val random = Random(seed)
            val pcm = FloatArray(60 * RATE)
            repeat(300) {
                val from = (random.nextDouble() * 59 * RATE).toInt()
                for (i in 0 until RATE / 20) pcm[from + i] += (0.5 * Math.exp(-i / (RATE * 0.015)) * (random.nextDouble() * 2 - 1)).toFloat()
            }
            (TwoEnds.reconcile(first, TrackAnalyzer.read(pcm, RATE, 256 * beat, dj = true)).outro?.grid?.confidence ?: 0f) >= 0.6f
        }
        assertTrue("$wrong", wrong <= 1)
    }
}

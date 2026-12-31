package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.analysis.TrackAnalyzer
import com.marco.mlplayer.automix.analysis.TrackParts
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackPartsTest {
    /** Il brano «house» dei test di Djing: battute, bassi, volume e acuti (inizio e fine) di ogni parte. */
    private val house = listOf(
        listOf(16.0, .5, .35, .1, .1), listOf(32.0, .9, .8, .6, .6), listOf(16.0, .02, .3, .1, .1), listOf(8.0, .02, .4, .3, .9),
        listOf(32.0, 1.0, 1.0, 1.0, 1.0), listOf(8.0, .02, .3, .1, .1), listOf(8.0, .02, .4, .3, .9), listOf(32.0, 1.0, 1.0, 1.0, 1.0),
        listOf(16.0, .45, .35, .2, .2),
    )

    private fun beatsOf(plan: List<List<Double>>) = plan.flatMap { (bars, bass, total, treble, trebleEnd) ->
        val n = bars.toInt() * 4
        List(n) { i ->
            val wobble = 1 + (if (i % 4 == 0) 0.05 else 0.0) - (if (i % 3 == 0) 0.03 else 0.0)
            doubleArrayOf(bass * wobble, total * wobble, (treble + (trebleEnd - treble) * i / n) * wobble)
        }
    }

    @Test
    fun everyPart_startsOnItsBar() {
        val found = TrackParts.boundaries(TrackParts.normalize(beatsOf(house)))
        var at = 0
        for (p in house.dropLast(1)) {
            at += p[0].toInt()
            assertTrue("$at in $found", found.any { abs(it - at) <= 1 })
        }
    }

    @Test
    fun aSteadyPart_isNotSplit() {
        assertEquals(emptyList<Int>(), TrackParts.boundaries(TrackParts.normalize(beatsOf(listOf(listOf(32.0, .9, .8, .6, .6))))))
        assertEquals(emptyList<Int>(), TrackParts.boundaries(emptyList()))
    }

    @Test
    fun changes_tellTheFirstBeat() {
        for (lead in 0..3) {
            val beats = List(lead) { doubleArrayOf(.5, .35, .1) } + beatsOf(house)
            val s = TrackParts.barStrength(TrackParts.normalize(beats))
            assertEquals(lead, s.indices.maxByOrNull { s[it] })
        }
    }

    /** Dal suono: un break di 8 misure dentro la musica da ballo si trova al battito giusto. */
    @Test
    fun aBreak_isFoundInTheAudio() {
        val bpm = 126.0
        val pcm = AutoMixSignals.dance(bpm, 60.0, 0.41)
        val bar = 4 * 60.0 / bpm
        val from = ((0.41 + 8 * bar) * AutoMixSignals.RATE).toInt()
        val to = ((0.41 + 16 * bar) * AutoMixSignals.RATE).toInt()
        for (i in from until to) pcm[i] *= 0.15f
        val marks = TrackAnalyzer.analyze(pcm, AutoMixSignals.RATE, 0.0, dj = true).phrases
        assertTrue("$marks", marks.any { abs(it.ms - (410 + 8 * bar * 1000)) < 120 && it.shiftDb < -6 })
        assertTrue("$marks", marks.any { abs(it.ms - (410 + 16 * bar * 1000)) < 120 && it.shiftDb > 6 })
    }
}

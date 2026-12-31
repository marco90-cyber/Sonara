// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.AutoMixSignals.RATE
import com.marco.mlplayer.automix.analysis.EndingStyle
import com.marco.mlplayer.automix.analysis.IntroStyle
import com.marco.mlplayer.automix.analysis.TrackAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TrackAnalyzerTest {

    @Test
    fun steadyBeat_recoversTempoBarPhaseAndConfidence() {
        val firstDownbeat = 0.37
        val analysis = TrackAnalyzer.analyze(AutoMixSignals.song(124.0, 30.0, firstDownbeat), RATE, 0.0)
        val grid = requireNotNull(analysis.grid) { "no grid" }
        assertEquals(124.0, grid.bpm.toDouble(), 124.0 * 0.01)
        assertTrue("confidence ${grid.confidence}", grid.confidence >= 0.6f)
        // The fitted downbeat must sit on a true bar start (any whole bar away).
        val barMs = 4 * 60_000.0 / 124.0
        val offset = ((grid.downbeatMs - firstDownbeat * 1000) % barMs + barMs) % barMs
        val error = minOf(offset, barMs - offset)
        assertTrue("downbeat off by ${error}ms", error <= 30.0)
    }

    @Test
    fun longDjWindow_keepsTheGridLockedToTheEnd() {
        val analysis = TrackAnalyzer.analyze(AutoMixSignals.song(129.0, 140.0, 0.37), RATE, 0.0, dj = true)
        val grid = requireNotNull(analysis.grid) { "no grid" }
        assertEquals(129.0, grid.bpm.toDouble(), 129.0 * 0.001)
        assertTrue("confidence ${grid.confidence}", grid.confidence >= 0.6f)
        val beat = 60_000.0 / 129.0
        val lastBeat = 370.0 + 290 * beat
        val offset = ((lastBeat - grid.downbeatMs) % grid.beatMs + grid.beatMs) % grid.beatMs
        assertTrue("last beat off by ${minOf(offset, grid.beatMs - offset)}ms", minOf(offset, grid.beatMs - offset) <= 40.0)
    }

    /** Il piatto in levare fa più rumore della cassa: la griglia deve restare sulla cassa, non mezzo battito dopo. */
    @Test
    fun offBeatHats_doNotStealTheBeat() {
        for ((dj, seconds) in listOf(false to 40.0, true to 60.0)) for (bpm in listOf(121.7, 128.0, 138.0)) {
            val grid = requireNotNull(TrackAnalyzer.analyze(AutoMixSignals.dance(bpm, seconds, 0.41), RATE, 0.0, dj).grid) { "no grid" }
            assertEquals(bpm, grid.bpm.toDouble(), bpm * 0.002)
            assertTrue("confidence ${grid.confidence}", grid.confidence >= 0.6f)
            val beat = 60_000.0 / bpm
            val offset = ((grid.downbeatMs - 410.0) % beat + beat) % beat
            assertTrue("$bpm: off by ${minOf(offset, beat - offset)}ms", minOf(offset, beat - offset) <= 30.0)
        }
    }

    /** Metà finestra senza cassa (un break col solo piatto): il tempo resta sicuro. */
    @Test
    fun aHalfWithoutKicks_keepsTheConfidence() {
        val full = AutoMixSignals.dance(126.0, 120.0, 0.41)
        val quiet = AutoMixSignals.dance(126.0, 120.0, 0.41, kicks = false)
        for (i in full.size / 2 until full.size) full[i] = quiet[i]
        val grid = requireNotNull(TrackAnalyzer.analyze(full, RATE, 0.0, dj = true).grid) { "no grid" }
        assertEquals(126.0, grid.bpm.toDouble(), 0.2)
        assertTrue("confidence ${grid.confidence}", grid.confidence >= 0.6f)
    }

    /** Col tempo dell'altro capo del brano la griglia si affina; con un tempo che non c'entra non deve sembrare sicura. */
    @Test
    fun hint_isRefinedButNotInvented() {
        val pcm = AutoMixSignals.dance(131.0, 60.0, 0.41)
        val good = TrackAnalyzer.analyze(pcm, RATE, 0.0, dj = true, hintBpm = 130.2).grid!!
        assertEquals(131.0, good.bpm.toDouble(), 0.2)
        assertTrue(good.confidence >= 0.6f)
        val wrong = TrackAnalyzer.analyze(pcm, RATE, 0.0, dj = true, hintBpm = 113.0).grid
        assertTrue("wrong ${wrong?.confidence}", (wrong?.confidence ?: 0f) < 0.6f)
    }

    /** Un errore di tempo piccolo si accumula: dopo 40 secondi la griglia deve essere ancora sulla cassa. */
    @Test
    fun normalWindow_staysOnTheBeatToTheEnd() {
        for (bpm in listOf(97.3, 123.46, 127.93)) {
            val analysis = TrackAnalyzer.analyze(AutoMixSignals.song(bpm, 40.0, 0.37), RATE, 0.0)
            val grid = requireNotNull(analysis.grid) { "no grid" }
            assertEquals(bpm, grid.bpm.toDouble(), bpm * 0.0004)
        }
    }

    @Test
    fun timestampsFollowTheWindowStart() {
        val analysis = TrackAnalyzer.analyze(AutoMixSignals.song(120.0, 30.0, 0.0), RATE, 200_000.0)
        val grid = analysis.grid!!
        val offset = ((grid.downbeatMs - 200_000.0) % grid.barMs + grid.barMs) % grid.barMs
        assertTrue("downbeat off by ${minOf(offset, grid.barMs - offset)}ms", minOf(offset, grid.barMs - offset) <= 30.0)
        assertTrue(analysis.startMs == 200_000L)
    }

    @Test
    fun noise_isNotTrustedAsABeat() {
        val analysis = TrackAnalyzer.analyze(AutoMixSignals.noise(30.0), RATE, 0.0)
        val confidence = analysis.grid?.confidence ?: 0f
        assertTrue("noise confidence $confidence", confidence < 0.6f)
    }

    @Test
    fun diatonicPad_landsOnCamelotEight() {
        val analysis = TrackAnalyzer.analyze(AutoMixSignals.song(120.0, 30.0, padLevel = 0.3), RATE, 0.0)
        val key = requireNotNull(analysis.camelotKey) { "no key" }
        assertEquals("key $key", "8", key.dropLast(1))
    }

    @Test
    fun silence_isTrimmedFromBothEnds() {
        val pcm = AutoMixSignals.song(120.0, 25.0, leadSilenceS = 2.0, tailSilenceS = 3.0)
        val analysis = TrackAnalyzer.analyze(pcm, RATE, 0.0)
        assertTrue("start ${analysis.audibleStartMs}", abs(analysis.audibleStartMs!! - 2_000L) <= 60L)
        assertTrue("end ${analysis.audibleEndMs}", abs(analysis.audibleEndMs!! - 27_000L) <= 300L)
    }

    @Test
    fun endings_areClassified() {
        val fading = TrackAnalyzer.analyze(AutoMixSignals.song(120.0, 30.0, fadeOutS = 10.0), RATE, 0.0)
        assertEquals(EndingStyle.FADE_OUT, fading.ending)
        assertTrue("fade start ${fading.fadeStartMs}", abs(fading.fadeStartMs!! - 20_000L) <= 2_500L)

        val cold = TrackAnalyzer.analyze(AutoMixSignals.song(120.0, 28.0, tailSilenceS = 2.0), RATE, 0.0)
        assertEquals(EndingStyle.COLD, cold.ending)
        assertEquals(IntroStyle.COLD, cold.intro)
    }

    @Test
    fun sectionChange_isAPhraseStart() {
        val barS = 4 * 60.0 / 124
        val quiet = AutoMixSignals.song(124.0, 16 * barS, seed = 8)
        val loud = AutoMixSignals.song(124.0, 16 * barS, seed = 9)
        val pcm = FloatArray(quiet.size + loud.size)
        for (i in quiet.indices) pcm[i] = quiet[i] * 0.3f
        loud.copyInto(pcm, quiet.size)
        val analysis = TrackAnalyzer.analyze(pcm, RATE, 0.0)
        val boundary = quiet.size * 1000L / RATE
        val mark = analysis.phrases.maxByOrNull { it.shiftDb }
        assertTrue("phrases ${analysis.phrases}", mark != null && abs(mark.ms - boundary) <= 150 && mark.shiftDb >= 5f)
    }

    @Test
    fun bands_coverTheWindow() {
        val analysis = TrackAnalyzer.analyze(AutoMixSignals.song(120.0, 20.0), RATE, 0.0)
        assertTrue("columns ${analysis.bands.size}", abs(analysis.bands.size - 200) <= 2)
        assertTrue(analysis.bands.any { (it shr 16) and 0xFF > 150 })
    }
}

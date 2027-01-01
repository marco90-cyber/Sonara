package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.AutoMixSignals.RATE
import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.TrackAnalyzer
import com.marco.mlplayer.automix.analysis.TwoEnds
import com.marco.mlplayer.automix.api.AutoMixSettings
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixShape
import com.marco.mlplayer.automix.engine.MixCurve
import com.marco.mlplayer.automix.engine.MixPlan
import com.marco.mlplayer.automix.engine.PlanInput
import com.marco.mlplayer.automix.engine.TransitionPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10

/** Le canzoni che non si possono mettere a tempo: il vecchio finisce, il nuovo comincia dall'inizio, niente vuoti. */
class SongMixTest {
    private class Song(val bpm: Double, vararg val parts: Pair<Int, String>) {
        val pcm = AutoMixSignals.arrangement(bpm, parts.toList())
        val signature: AcousticSignature
        val bar = 240_000 / bpm

        init {
            val window = minOf(pcm.size, 80 * RATE)
            val from = pcm.size - window
            val both = TwoEnds.reconcile(
                TrackAnalyzer.read(pcm.copyOf(window), RATE, 0.0, dj = true),
                TrackAnalyzer.read(pcm.copyOfRange(from, pcm.size), RATE, from * 1000.0 / RATE, dj = true),
            )
            signature = AcousticSignature(key = "x", durationMs = pcm.size * 1000L / RATE, intro = both.intro?.analysis, outro = both.outro?.analysis, vocals = null)
        }

        /** Dove comincia la parte numero [n], in millisecondi. */
        fun at(n: Int) = 300 + parts.take(n).sumOf { it.first } * bar
    }

    // come nel video: Barrio, Ostia Lido, D'estate non vale
    private val pop = Song(122.0, 6 to "PL", 16 to "KHBPL", 16 to "KHPL", 16 to "KHBPL", 8 to "PL", 24 to "KHBPL", 1 to "P")
    private val quietStart = Song(109.0, 3 to "G", 16 to "kHBPL", 16 to "kHPL", 24 to "kHBPL", 16 to "kHBPL", 5 to "kHBPLF")
    private val reggaeton = Song(90.0, 5 to "P", 8 to "RPL", 16 to "RBPL", 8 to "RPL", 16 to "RBPL", 2 to "PL", 1 to "G")
    private val loudStart = Song(150.0, 32 to "kHBPL", 16 to "kHBP", 32 to "kHBPL", 16 to "kHBP", 32 to "kHBPL")

    private fun plan(out: Song, into: Song, dj: Boolean = true, fromMs: Long = 0) = TransitionPlanner.plan(
        PlanInput(
            PlayableTrack("a", "A"), PlayableTrack("b", "B"), out.signature.durationMs, into.signature.durationMs, out.signature, into.signature,
            AutoMixSettings(autoMixEnabled = true, djMode = dj), 1f, 1f, effects = dj, fromMs = fromMs,
        ),
    ) as MixPlan

    private fun anchor(plan: MixPlan) = plan.cueOutMs + plan.pivot.toDouble() * plan.overlapMs

    /** Il volume di quello che si sente, in dB, ogni secondo da tre prima del passaggio a otto dopo. */
    private fun levels(out: Song, into: Song, plan: MixPlan): List<Double> = (-3 until (plan.overlapMs / 1000).toInt() + 8).map { second ->
        var sum = 0.0
        for (i in 0 until RATE) {
            val ms = second * 1000 + i * 1000.0 / RATE
            val (a, b) = if (ms < 0) 1f to 0f else if (ms >= plan.overlapMs) 0f to 1f else MixCurve.gains((ms / plan.overlapMs).toFloat(), plan.shape, plan.pivot)
            val x = out.pcm.getOrElse(((plan.cueOutMs + ms) * RATE / 1000).toInt()) { 0f } * a +
                if (ms < 0) 0f else into.pcm.getOrElse(((plan.cueInMs + ms) * RATE / 1000).toInt()) { 0f } * b
            sum += x * x
        }
        10 * log10(sum / RATE + 1e-9)
    }

    @Test
    fun quietIntro_goesUnderTheEnd_withoutAHole() {
        for (out in listOf(pop, reggaeton, loudStart)) {
            val plan = plan(out, quietStart)
            assertEquals(MixMove.SONG, plan.move)
            // parte da capo, e il suo ritmo arriva quando l'altro ha finito
            assertTrue("$plan", plan.cueInMs < 500)
            assertEquals("$plan", quietStart.at(1), plan.cueInMs + plan.pivot.toDouble() * plan.overlapMs, 400.0)
            val heard = levels(out, quietStart, plan)
            assertTrue("$heard", heard.min() > heard.max() - 8)
        }
    }

    /** Il vecchio non viene mai tagliato a metà: si lascia quando il suo ritmo è finito, o alla fine. */
    @Test
    fun theOldSong_isHeardToItsEnd() {
        for (into in listOf(quietStart, reggaeton, loudStart)) {
            val plan = plan(pop, into)
            assertEquals(MixMove.SONG, plan.move)
            assertTrue("${anchor(plan)}: $plan", anchor(plan) >= pop.at(6) - 500)
            assertTrue("$plan", plan.endOutMs <= pop.signature.durationMs + 400)
        }
    }

    /** Due ritmi diversi non si sentono insieme: se il nuovo parte subito forte, aspetta che l'altro abbia finito. */
    @Test
    fun loudStart_waitsForItsTurn() {
        for (out in listOf(pop, reggaeton)) assertTrue(plan(out, loudStart).let { it.pivot * it.overlapMs } < 400)
    }

    @Test
    fun withoutDjMode_itIsTheSame() {
        val plan = plan(pop, quietStart, dj = false)
        assertEquals(MixMove.SONG, plan.move)
        assertNull(plan.fx)
    }

    /** Spostandosi negli ultimi secondi il passaggio si sceglie con quello che resta. */
    @Test
    fun lateStart_usesWhatIsLeft() {
        val from = pop.signature.durationMs - 7_000
        val plan = plan(pop, quietStart, fromMs = from)
        assertTrue("$plan", plan.cueOutMs >= from && plan.move == MixMove.SONG)
    }

    /** La musica da ballo resta com'è: a tempo, col cambio sul drop. */
    @Test
    fun danceMusic_isStillBeatMatched() {
        val dance = Song(138.0, 8 to "P", 16 to "KHBPL", 24 to "PL", 32 to "KHBPL", 8 to "PL", 24 to "KHBPL", 2 to "P")
        assertEquals(MixMove.DROP, plan(dance, dance).move)
    }

    /** 180 BPM con la cassa un battito sì e uno no sono 90. */
    @Test
    fun doubleCount_isHalved() {
        val slow = TrackAnalyzer.read(AutoMixSignals.arrangement(90.0, listOf(24 to "RPL")), RATE, 0.0, dj = true).at(180.0)
        assertTrue(slow.countedDouble)
        val both = TwoEnds.reconcile(slow, slow)
        assertEquals(90f, both.intro!!.grid!!.bpm, 0.2f)
        assertFalse(TrackAnalyzer.read(AutoMixSignals.arrangement(175.0, listOf(40 to "KHBPL")), RATE, 0.0, dj = true).at(175.0).countedDouble)
    }

    @Test
    fun curve_hasNoSteps() {
        for (pivot in listOf(0.3f, 0.7f, 0.95f)) {
            val curve = (0..1_000).map { MixCurve.gains(it / 1_000f, MixShape.UNDER, pivot) }
            assertEquals(0f, curve.first().second, 1e-6f)
            assertEquals(1f, curve.last().second, 1e-6f)
            assertEquals(0f, curve.last().first, 1e-5f)
            for ((a, b) in curve.zipWithNext()) assertTrue("$pivot $a $b", b.second >= a.second - 1e-5f && b.second - a.second < 0.03f && a.first - b.first in -1e-5f..0.05f)
        }
    }

    private fun AcousticSignature.half(intro: Boolean) = if (intro) copy(outro = null) else copy(intro = null)

    private fun partial(out: AcousticSignature?, into: AcousticSignature?) = TransitionPlanner.plan(
        PlanInput(
            PlayableTrack("a", "A"), PlayableTrack("b", "B"), pop.signature.durationMs, quietStart.signature.durationMs, out, into,
            AutoMixSettings(autoMixEnabled = true, djMode = true), 1f, 1f, effects = true,
        ),
    ) as MixPlan

    /** Il nuovo non è ancora analizzato (ci si è spostati subito verso la fine): niente eco, si aspetta che il vecchio finisca. */
    @Test
    fun unknownNewSong_waitsForTheEnd() {
        val plan = partial(pop.signature, null)
        assertEquals(MixMove.SONG, plan.move)
        assertNull(plan.fx)
        assertTrue("$plan", anchor(plan) >= pop.at(6) - 500 && plan.pivot * plan.overlapMs < 400)
    }

    /** Del vecchio manca la fine: il nuovo entra negli ultimi secondi, con la sua intro sotto, senza filtri. */
    @Test
    fun unknownEnding_usesTheLastSeconds() {
        val plan = partial(pop.signature.half(intro = true), quietStart.signature.half(intro = true))
        assertEquals(MixMove.SONG, plan.move)
        assertNull(plan.outFilter)
        assertTrue("$plan", anchor(plan) >= pop.signature.durationMs - 5_000 && plan.endOutMs <= pop.signature.durationMs)
    }

    @Test
    fun nothingKnown_isAPlainFade() {
        val plan = partial(null, null)
        assertEquals(MixMove.FADE, plan.move)
        assertNull(plan.fx)
        assertNull(plan.outFilter)
    }

    /** Anche con la dance, se ci si sposta agli ultimi secondi: niente dissolvenza qualunque, il nuovo parte quando l'altro finisce. */
    @Test
    fun danceWithFewSecondsLeft_startsAtTheEnd() {
        val dance = Song(138.0, 8 to "P", 16 to "KHBPL", 24 to "PL", 32 to "KHBPL", 8 to "PL", 24 to "KHBPL", 2 to "P")
        val from = dance.signature.durationMs - 5_000
        val plan = plan(dance, dance, fromMs = from)
        assertEquals("$plan", MixMove.SONG, plan.move)
        assertTrue("$plan", plan.cueOutMs >= from && plan.cueInMs < 500)
    }
}

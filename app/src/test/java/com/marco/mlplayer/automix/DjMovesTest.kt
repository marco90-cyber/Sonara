package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.BeatGrid
import com.marco.mlplayer.automix.analysis.EndingStyle
import com.marco.mlplayer.automix.analysis.IntroStyle
import com.marco.mlplayer.automix.analysis.PhraseMark
import com.marco.mlplayer.automix.analysis.VocalSpan
import com.marco.mlplayer.automix.analysis.WindowAnalysis
import com.marco.mlplayer.automix.api.AutoMixSettings
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixShape
import com.marco.mlplayer.automix.engine.MixPlan
import com.marco.mlplayer.automix.engine.PlanInput
import com.marco.mlplayer.automix.engine.TransitionPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Quale passaggio sceglie la modalità DJ guardando i due brani, e se i tempi tornano. */
class DjMovesTest {
    private val outMs = 300_000L
    private val inMs = 280_000L
    private fun bar(bpm: Float) = 4 * 60_000.0 / bpm

    private fun outro(
        bpm: Float?, phrases: List<PhraseMark> = emptyList(), ending: EndingStyle = EndingStyle.NATURAL, key: String? = null,
        fadeStart: Long? = null,
    ) = WindowAnalysis(
        startMs = 165_000, endMs = outMs, grid = bpm?.let { BeatGrid(it, 165_300.0, 0.95f, 0.6f) }, camelotKey = key,
        keyConfidence = if (key == null) 0f else 0.9f, audibleStartMs = 165_000, audibleEndMs = 299_000, ending = ending,
        fadeStartMs = fadeStart, intro = IntroStyle.BUILD, phrases = phrases,
    )

    private fun intro(
        bpm: Float?, phrases: List<PhraseMark> = emptyList(), start: IntroStyle = IntroStyle.BUILD, key: String? = null, first: Double = 400.0,
    ) = WindowAnalysis(
        startMs = 0, endMs = 135_000, grid = bpm?.let { BeatGrid(it, first, 0.95f, 0.6f) }, camelotKey = key,
        keyConfidence = if (key == null) 0f else 0.9f, audibleStartMs = 200, audibleEndMs = 135_000, ending = EndingStyle.NATURAL,
        fadeStartMs = null, intro = start, phrases = phrases,
    )

    private fun plan(
        outro: WindowAnalysis?, intro: WindowAnalysis?, outVocals: List<VocalSpan>? = emptyList(), inVocals: List<VocalSpan>? = emptyList(),
        effects: Boolean = true, dj: Boolean = true, last: MixMove? = null,
    ) = TransitionPlanner.plan(
        PlanInput(
            PlayableTrack("a", "A"), PlayableTrack("b", "B"), outMs, inMs,
            outro?.let { AcousticSignature(key = "o", durationMs = outMs, intro = null, outro = it, vocals = outVocals) },
            intro?.let { AcousticSignature(key = "i", durationMs = inMs, intro = it, outro = null, vocals = inVocals) },
            AutoMixSettings(autoMixEnabled = true, djMode = dj), 1f, 1f, effects, last,
        ),
    ) as MixPlan

    /** Le cose che devono valere sempre, qualunque passaggio. */
    private fun check(plan: MixPlan) {
        assertTrue("$plan", plan.cueInMs >= 0 && plan.overlapMs > 0 && plan.pivot in 0f..1f)
        assertTrue("oltre la fine: $plan", plan.endOutMs <= outMs + 5)
        plan.fx?.let { fx ->
            assertTrue("effetto oltre la fine: $plan", fx.endMs <= outMs + 5)
            // il brano nuovo si apre quando finisce il freno
            assertEquals("$plan", fx.endMs, (plan.cueOutMs + plan.pivot * plan.overlapMs).toDouble(), 3.0)
            // e l'effetto comincia su un inizio di battuta
            val grid = BeatGrid(plan.bpm!!, 165_300.0, 1f, 1f)
            assertEquals(0.0, abs(fx.atMs - grid.downbeatAtOrBefore(fx.atMs + 5)), 3.0)
        }
    }

    @Test
    fun instrumentalEnds_getALongBlend() {
        val plan = plan(outro(124f), intro(126f))
        check(plan)
        assertEquals(MixMove.BLEND, plan.move)
        assertTrue("${plan.bars}", plan.bars!! >= 32)
        assertNull(plan.fx)
    }

    @Test
    fun incomingDrop_endsTheMix() {
        val drop = 400 + 32 * bar(124f)
        val plan = plan(outro(124f), intro(124f, listOf(PhraseMark(drop.toLong(), 7f))))
        check(plan)
        assertEquals(MixMove.DROP, plan.move)
        assertEquals(MixShape.TAKEOVER, plan.shape)
        assertEquals(32, plan.bars)
        assertEquals(drop, plan.incomingTimeFor((plan.cueOutMs + plan.pivot * plan.overlapMs).toLong()).toDouble(), 5.0)
        // la volta dopo, a parità di brani, si allunga la miscela e i bassi passano sul drop
        val again = plan(outro(124f), intro(124f, listOf(PhraseMark(drop.toLong(), 7f))), last = MixMove.DROP)
        check(again)
        assertEquals(MixMove.BLEND, again.move)
        assertEquals(64, again.bars)
        assertEquals(drop, again.incomingTimeFor(again.bassSwapAtMs!!).toDouble(), 5.0)
        // il cambio sul drop è fatto solo di volumi e bassi: niente effetti, e non serve accenderli
        assertNull(plan.fx)
        assertEquals(MixMove.DROP, plan(outro(124f), intro(124f, listOf(PhraseMark(drop.toLong(), 7f))), effects = false).move)
    }

    /** Il brano nuovo si riempie a metà strada: i bassi passano proprio lì. */
    @Test
    fun riseInTheMiddle_movesTheBassSwap() {
        val rise = 400 + 40 * bar(124f)
        val plan = plan(outro(124f), intro(124f, listOf(PhraseMark(rise.toLong(), 5f), PhraseMark((rise + 24 * bar(124f)).toLong(), 1f))))
        check(plan)
        if (plan.move == MixMove.BLEND) assertEquals(rise, plan.incomingTimeFor(plan.bassSwapAtMs!!).toDouble(), 5.0)
        else assertEquals(MixMove.DROP, plan.move)
    }

    @Test
    fun clashingKeys_useTheFilter() {
        val plan = plan(outro(124f, key = "8A"), intro(126f, key = "2B"))
        assertEquals(MixMove.FILTER, plan.move)
        assertTrue(plan.outFilter!!.highPass && plan.outFilter!!.targetHz > 2_000)
    }

    /** Il freno solo se il nuovo parte forte, e solo ogni tanto: di solito un brano finisce e l'altro comincia. */
    @Test
    fun farTempos_brakeOnlyNowAndThen() {
        val strong = intro(90f, start = IntroStyle.COLD)
        val plan = plan(outro(128f), strong, last = MixMove.SONG)
        check(plan)
        assertEquals(MixMove.BRAKE, plan.move)
        assertFalse(plan.beatLocked)
        assertTrue(plan.why!!, plan.why!!.contains("128") && plan.why!!.contains("90"))
        for (last in listOf(null, MixMove.BRAKE, MixMove.DROP, MixMove.BLEND)) assertNull(plan(outro(128f), strong, last = last).fx)
        // un inizio morbido dopo il freno sembrerebbe un buco
        assertNull(plan(outro(128f), intro(90f), last = MixMove.SONG).fx)
        assertNull(plan(outro(128f), strong, effects = false, last = MixMove.SONG).fx)
        // a BPM vicini non serve mai
        assertNull(plan(outro(124f), intro(126f, start = IntroStyle.COLD), last = MixMove.SONG).fx)
    }

    /** Il freno non taglia una frase cantata se poco prima c'è un punto libero. */
    @Test
    fun brake_waitsForTheSinger() {
        val line = VocalSpan(288_000, 293_000)
        val plan = plan(outro(128f), intro(90f, start = IntroStyle.COLD), outVocals = listOf(line), last = MixMove.SONG)
        check(plan)
        assertTrue("$plan", plan.fx!!.atMs <= line.startMs + 300 || plan.fx!!.atMs >= line.endMs - 300)
    }

    @Test
    fun fadingEnd_isLeftBeforeItDies() {
        val plan = plan(outro(128f, ending = EndingStyle.FADE_OUT, fadeStart = 280_000), intro(90f, start = IntroStyle.COLD), last = MixMove.SONG)
        check(plan)
        assertTrue("${plan.fx}", plan.fx!!.atMs <= 280_000 + bar(128f))
    }

    @Test
    fun withoutEffectsOrDjMode_nothingChanges() {
        for (plan in listOf(plan(outro(128f), intro(90f), effects = false), plan(outro(128f), intro(90f), dj = false), plan(null, null))) {
            assertNull(plan.fx)
            assertTrue(plan.move in listOf(MixMove.FADE, MixMove.ENDING))
        }
    }
}

package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.AutoMixSignals.RATE
import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.PartKind
import com.marco.mlplayer.automix.analysis.TrackAnalyzer
import com.marco.mlplayer.automix.analysis.TrackMap
import com.marco.mlplayer.automix.analysis.TwoEnds
import com.marco.mlplayer.automix.analysis.VocalSpan
import com.marco.mlplayer.automix.api.AutoMixSettings
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.engine.MixPlan
import com.marco.mlplayer.automix.engine.PlanInput
import com.marco.mlplayer.automix.engine.TransitionPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Dalle parti del brano al punto dove entrare e uscire, su brani costruiti di cui si conosce la scaletta. */
class MixScoutTest {
    private val club = listOf(16 to "KH", 16 to "KHBP", 8 to "PL", 8 to "PN", 24 to "KHBPL", 8 to "PL", 16 to "KHBPL", 16 to "KH")
    private val bar = 4 * 60_000.0 / BPM

    private class Song(val signature: AcousticSignature, val intro: TrackMap, val outro: TrackMap)

    private fun song(parts: List<Pair<Int, String>>, bpm: Double = BPM, vocals: List<VocalSpan>? = emptyList()): Song {
        val pcm = AutoMixSignals.arrangement(bpm, parts)
        val window = minOf(pcm.size, 80 * RATE)
        val from = pcm.size - window
        val both = TwoEnds.reconcile(
            TrackAnalyzer.read(pcm.copyOf(window), RATE, 0.0, dj = true),
            TrackAnalyzer.read(pcm.copyOfRange(from, pcm.size), RATE, from * 1000.0 / RATE, dj = true),
        )
        val intro = both.intro!!.analysis
        val outro = both.outro!!.analysis
        return Song(
            AcousticSignature(key = "x", durationMs = pcm.size * 1000L / RATE, intro = intro, outro = outro, vocals = vocals),
            TrackMap.of(intro, outro, vocals, atStart = true)!!, TrackMap.of(outro, intro, vocals, atStart = false)!!,
        )
    }

    private fun plan(out: Song, into: Song, last: MixMove? = null) = TransitionPlanner.plan(
        PlanInput(
            PlayableTrack("a", "A"), PlayableTrack("b", "B"), out.signature.durationMs, into.signature.durationMs, out.signature, into.signature,
            AutoMixSettings(autoMixEnabled = true, djMode = true), 1f, 1f, effects = true, lastMove = last,
        ),
    ) as MixPlan

    /** Battuta del brano (0 = la prima) in cui cade [ms]. */
    private fun barOf(ms: Double) = (ms - 300.0) / bar

    @Test
    fun parts_startWhereTheMusicChanges() {
        val song = song(club)
        fun starts(map: TrackMap) = map.parts.drop(1).map { Math.round(barOf(map.msAt(it.from))).toInt() }
        // inizio: intro 0-16, groove 16-32, break 32
        assertEquals(PartKind.INTRO, song.intro.parts[0].kind)
        assertTrue("${starts(song.intro)}", starts(song.intro).containsAll(listOf(16, 32)))
        // fine: il drop finisce a 72, riparte a 80, il finale comincia a 96
        assertTrue("${starts(song.outro)}", starts(song.outro).containsAll(listOf(80, 96)))
        val outro = song.outro.parts.first { Math.round(barOf(song.outro.msAt(it.from))) == 96L }
        assertEquals(PartKind.OUTRO, outro.kind)
        assertEquals(PartKind.DROP, song.outro.parts.first { Math.round(barOf(song.outro.msAt(it.from))) == 80L }.kind)
        // la cassa c'è nell'intro e non nel break
        assertTrue(song.intro.bars.subList(1, 15).all { it.hasKick })
        assertTrue(song.intro.bars.subList(33, 38).none { it.hasKick })
    }

    /** Due brani da club: l'ultimo drop tiene i suoi bassi fino in fondo, e il nuovo si riempie su un cambio di parte del vecchio. */
    @Test
    fun clubTracks_mixOutroIntoIntro() {
        val plan = plan(song(club), song(club))
        val swap = plan.bassSwapAtMs!!.toDouble()
        assertTrue("$plan", barOf(swap) > 95.9)
        assertEquals("$plan", 0.0, barOf(plan.cueInMs.toDouble()), 0.1)
        // il groove del nuovo (battuta 16) comincia quando il vecchio passa al finale, o quando finisce
        val groove = barOf(plan.cueOutMs + (300 + 16 * bar - plan.cueInMs) / plan.tempoRatio)
        assertTrue("groove a $groove: $plan", abs(groove - 96) < 0.1 || abs(groove - 112) < 0.1)
    }

    /** Il finale perde la cassa a metà: i bassi passano al nuovo prima che manchino, così il ritmo non si ferma. */
    @Test
    fun kickLeaving_handsOverTheBass() {
        val ambient = club.dropLast(1) + listOf(8 to "KH", 16 to "P")
        val plan = plan(song(ambient), song(club))
        val swap = barOf(plan.bassSwapAtMs!!.toDouble())
        assertTrue("$plan", swap in 95.9..104.1)
        assertTrue(barOf(plan.incomingTimeFor(plan.bassSwapAtMs!!).toDouble()) < 32)
    }

    /** Un'intro senza cassa va sotto al vecchio brano, non dopo. */
    @Test
    fun beatlessIntro_goesUnderTheOldSong() {
        val into = song(listOf(16 to "P") + club)
        val plan = plan(song(club), into)
        // quando il vecchio ha finito, il nuovo ha già la cassa
        val end = into.intro.bars[((plan.incomingTimeFor(plan.cueOutMs + plan.bars!! * bar.toLong()) - into.intro.startMs) / bar).toInt().coerceIn(0, into.intro.bars.lastIndex)]
        assertTrue("$plan", end.hasKick)
    }

    /** Canzoni cantate: le due voci non si sovrappongono e il ritornello finale si sente tutto. */
    @Test
    fun singers_neverOverlap() {
        val pop = listOf(4 to "PL", 8 to "KHP", 8 to "KHBPL", 8 to "KHP", 8 to "KHBPL", 8 to "PL", 16 to "KHBPL", 4 to "P")
        fun lines(vararg spans: IntRange) = spans.flatMap { span -> (span step 2).map { VocalSpan((300 + it * bar).toLong(), (300 + (it + 1.6) * bar).toLong()) } }
        val vocals = lines(4 until 36, 44 until 60)
        val out = song(pop, vocals = vocals)
        val plan = plan(out, song(pop, vocals = vocals))
        val lastLine = vocals.last().endMs
        assertTrue("$plan", plan.cueOutMs + plan.pivot * plan.overlapMs >= lastLine - 1.2 * bar)
        val firstNew = plan.cueOutMs + (vocals.first().startMs - plan.cueInMs) / plan.tempoRatio
        assertTrue("$plan", firstNew >= lastLine - 100)
    }

    /** Tempi lontani: si stacca alla fine di una parte e si entra dove c'è la cassa. */
    @Test
    fun farTempos_cutAtTheEndOfAPart() {
        val slow = song(listOf(16 to "P", 16 to "KHB", 24 to "KHBPL", 16 to "KH"), bpm = 92.0)
        val plan = plan(song(club), slow)
        assertEquals(MixMove.ECHO, plan.move)
        val exit = barOf(plan.fx!!.atMs)
        assertTrue("esce a $exit", listOf(96.0, 104.0).any { abs(exit - it) < 0.1 })
        val entry = (plan.cueInMs - 300) / (240_000.0 / 92.0)
        assertEquals("entra a $entry", 16.0, entry, 0.1)
    }

    /** La ricerca prova migliaia di passaggi: deve restare nell'ordine dei decimi di secondo. */
    @Test
    fun search_isQuick() {
        val a = song(club)
        val b = song(club)
        plan(a, b)
        val began = System.nanoTime()
        repeat(5) { plan(a, b) }
        val each = (System.nanoTime() - began) / 5e6
        assertTrue("$each ms", each < 300)
    }

    private companion object {
        const val BPM = 124.0
    }
}

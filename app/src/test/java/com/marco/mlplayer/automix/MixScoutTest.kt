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

    private fun plan(out: Song, into: Song, last: MixMove? = null, dj: Boolean = true, fromMs: Long = 0) = TransitionPlanner.plan(
        PlanInput(
            PlayableTrack("a", "A"), PlayableTrack("b", "B"), out.signature.durationMs, into.signature.durationMs, out.signature, into.signature,
            AutoMixSettings(autoMixEnabled = true, djMode = dj), 1f, 1f, effects = dj, lastMove = last, fromMs = fromMs,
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

    /** Tempi lontani, quando tocca al freno: si lascia alla fine di una parte e si entra dove c'è la cassa. */
    @Test
    fun farTempos_cutAtTheEndOfAPart() {
        val fast = song(listOf(16 to "P", 16 to "KHB", 24 to "KHBPL", 16 to "KH"), bpm = 158.0)
        assertEquals(MixMove.SONG, plan(song(club), fast).move)
        val plan = plan(song(club), fast, last = MixMove.SONG)
        assertEquals(MixMove.BRAKE, plan.move)
        val exit = barOf(plan.fx!!.atMs)
        assertTrue("esce a $exit", listOf(96.0, 104.0).any { abs(exit - it) < 0.1 })
        val entry = (plan.cueInMs - 300) / (240_000.0 / 158.0)
        assertEquals("entra a $entry", 16.0, entry, 0.1)
    }

    /**
     * Da ballo e a BPM vicini, ma cantati tutti e due da cima a fondo: insieme si pestano. Niente tagli a metà ritornello
     * e niente effetti: il vecchio arriva alla fine e il nuovo comincia dal suo inizio.
     */
    @Test
    fun badBlend_letsTheOldSongFinish() {
        fun sung(bpm: Double, vararg parts: Pair<Int, String>): Song {
            val long = 240_000.0 / bpm
            return song(parts.toList(), bpm, (0 until parts.sumOf { it.first } - 2 step 2).map { VocalSpan((300 + it * long).toLong(), (300 + (it + 1.8) * long).toLong()) })
        }
        val old = sung(134.0, 8 to "PL", 16 to "KHBPL", 8 to "PL", 16 to "KHBPL", 8 to "PL", 32 to "KHBPL", 2 to "P")
        for (new in listOf(
            sung(124.0, 8 to "PL", 16 to "KHBPL", 8 to "PL", 32 to "KHBPL", 8 to "PL", 16 to "KHBPL"),
            sung(126.0, 8 to "P", 16 to "KHBP", 8 to "PL", 32 to "KHBPL", 8 to "PL", 16 to "KHBPL"),
        )) {
            val plan = plan(old, new)
            assertEquals(MixMove.SONG, plan.move)
            assertEquals(null, plan.fx)
            assertTrue("$plan", plan.cueInMs < 2_500)
            assertTrue("$plan", plan.cueOutMs + plan.pivot * plan.overlapMs >= old.signature.durationMs - 3 * 240_000 / 134)
        }
    }

    /** Canzoni a BPM vicini, piene fino all'ultimo e dal primo secondo: si passa sempre a tempo, mai una dopo l'altra. */
    @Test
    fun closeTempos_areAlwaysInTime() {
        val kolors = song(listOf(8 to "PL", 16 to "KHBPL", 16 to "KHPL", 16 to "KHBPL", 8 to "PL", 24 to "KHBPL", 4 to "PL", 1 to "P"), 127.0)
        val kuduro = song(listOf(4 to "RBPL", 16 to "RHBPL", 8 to "RPL", 16 to "RHBPL", 8 to "RPL", 24 to "RHBPL", 6 to "RHBPLF"), 130.0)
        val makeba = song(listOf(8 to "PL", 16 to "KHBPL", 8 to "PL", 32 to "KHBPL"), 124.0)
        val amore = song(listOf(2 to "PL", 16 to "RHBPL", 16 to "RHPL", 16 to "RHBPL", 8 to "PL", 24 to "RHBPL", 2 to "PL"), 118.0)
        val alors = song(listOf(4 to "P", 8 to "KP", 16 to "KHBPL", 16 to "KHPL", 16 to "KHBPL", 8 to "PL", 24 to "KHBPL", 4 to "KHBPLF"), 120.0)
        val queue = listOf(kolors, kuduro, makeba, amore, alors, makeba)
        for ((a, b) in queue.zipWithNext()) {
            val plan = plan(a, b)
            assertTrue("$plan", plan.beatLocked && plan.bars!! >= 4)
            assertTrue("$plan", plan.move == MixMove.BLEND || plan.move == MixMove.DROP || plan.move == MixMove.FILTER)
            // del vecchio si sente quasi tutto, e il nuovo comincia vicino al suo inizio
            assertTrue("$plan", plan.cueOutMs + plan.overlapMs >= a.signature.durationMs - 22_000)
            assertTrue("$plan", plan.cueInMs < 10_000)
        }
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

    /** Senza Modalità DJ le parti scelgono il punto, ma il passaggio resta corto e dei brani si perde poco. */
    @Test
    fun plainListening_staysShort() {
        val plan = plan(song(club), song(listOf(24 to "P") + club), dj = false)
        assertEquals(MixMove.BLEND, plan.move)
        assertTrue("$plan", plan.bars!! in 4..8)
        assertTrue("$plan", barOf(plan.cueInMs.toDouble()) <= 4.1)
        assertTrue("$plan", barOf(plan.cueOutMs.toDouble()) >= 112 - 8 - 8.1)
    }

    /** Un'intro fuori griglia: chi entra viene spostato di quanto serve, battuta per battuta, e poi torna a posto. */
    @Test
    fun lateIntro_isFollowed() {
        val into = song(club)
        val late = into.signature.copy(intro = into.signature.intro!!.copy(barShifts = listOf(40, 40) + List(20) { 0 }))
        val straight = plan(song(club), into)
        val followed = plan(song(club), Song(late, into.intro, into.outro))
        assertTrue(straight.drift.isEmpty())
        fun extra(bars: Double) = (followed.cueOutMs + bars * bar).toLong().let { at ->
            followed.incomingTimeFor(at) - followed.cueInMs - (at - followed.cueOutMs) * followed.tempoRatio
        }
        assertEquals(40f, extra(2.0).toFloat(), 1.5f)
        assertEquals(0f, extra(12.0).toFloat(), 1.5f)
        // il cambio non è uno scalino
        val steps = (0..120).map { extra(it / 10.0) }.zipWithNext { a, b -> abs(b - a) }
        assertTrue("$steps", steps.max() < 6f)
    }

    // le versioni radio: intro corta, niente finale su cui mixare, e l'ultimo drop che non dura per forza un multiplo di 8
    private val shortIntro = listOf(8 to "P", 16 to "KHBPL", 24 to "PL", 8 to "PN", 32 to "KHBPL", 8 to "PL", 24 to "KHBPL", 2 to "P")
    private val longIntro = listOf(20 to "HPL", 16 to "KHBP", 16 to "PL", 32 to "KHBPL", 16 to "PL", 17 to "KHBPL", 2 to "P")

    /** La battuta di chi entra nel momento in cui resta solo, e quella di chi esce. */
    private fun leftAlone(plan: MixPlan): Pair<Double, Double> {
        val at = plan.cueOutMs + (if (plan.move == MixMove.DROP) plan.pivot.toDouble() else 1.0) * plan.overlapMs
        return barOf(at) to barOf(plan.incomingTimeFor(at.toLong()).toDouble())
    }

    /** Intro corta: sta tutta sotto alla fine del vecchio, e il nuovo parte dove l'altro finisce. */
    @Test
    fun shortIntro_dropsWhenTheOldSongEnds() {
        val plan = plan(song(shortIntro), song(shortIntro))
        assertEquals(MixMove.DROP, plan.move)
        assertEquals(0.0, barOf(plan.cueInMs.toDouble()), 0.1)
        val (out, into) = leftAlone(plan)
        assertEquals("chi esce", 120.0, out, 0.1)
        assertEquals("chi entra", 8.0, into, 0.1)
    }

    /** Dopo un cambio sul drop si varia: il nuovo fa il suo drop sotto all'ultimo del vecchio, e apre il break quando resta solo. */
    @Test
    fun afterADrop_opensItsBreakWhenTheOldSongEnds() {
        val (out, into) = leftAlone(plan(song(shortIntro), song(shortIntro), last = MixMove.DROP))
        assertEquals("chi esce", 120.0, out, 0.1)
        assertEquals("chi entra", 24.0, into, 0.1)
    }

    /** Intro lunga: il drop del nuovo parte dove finisce quello del vecchio, non una battuta prima. */
    @Test
    fun longIntro_dropsWhereTheOldDropEnds() {
        val plan = plan(song(longIntro), song(longIntro))
        assertEquals(MixMove.DROP, plan.move)
        val (out, into) = leftAlone(plan)
        assertEquals("chi esce", 117.0, out, 0.1)
        assertEquals("chi entra", 20.0, into, 0.1)
    }

    /** Ci si sposta a passaggio già cominciato: quello nuovo è più corto ma finisce ancora su un cambio di parte. */
    @Test
    fun lateStart_keepsThePartsInLine() {
        val a = song(shortIntro)
        val b = song(shortIntro)
        for (left in listOf(21, 17, 11)) {
            val from = (300 + (120 - left) * bar).toLong()
            val plan = plan(a, b, fromMs = from)
            assertTrue("$left: $plan", plan.cueOutMs >= from - 50)
            val (out, into) = leftAlone(plan)
            assertEquals("$left chi esce", 120.0, out, 0.1)
            assertTrue("$left chi entra $into", abs(into - 24) < 0.1 || abs(into - 8) < 0.1)
        }
    }

    /** Il nuovo parte subito pieno: il suo break comincia insieme al finale del vecchio, che duri 2 battute o 9. */
    @Test
    fun shortFinale_meetsTheBreak() {
        val into = song(listOf(20 to "KHBPL", 16 to "BPL", 32 to "KHBPL", 8 to "PL", 24 to "KHBPL"))
        for (finale in listOf(2 to "P", 4 to "HPL", 8 to "PL", 8 to "KH", 9 to "HBPL")) {
            val (out, at) = leftAlone(plan(song(shortIntro.dropLast(1) + finale), into))
            assertEquals("$finale chi esce", 120.0, out, 0.1)
            assertEquals("$finale chi entra", 20.0, at, 0.1)
        }
    }

    /** Un'intro di 7 battute, o di 11: il drop parte comunque dove comincia il finale dell'altro. */
    @Test
    fun oddIntro_stillLandsOnTheFinale() {
        for (intro in listOf(7, 11)) {
            val plan = plan(song(shortIntro), song(listOf(intro to "P") + shortIntro.drop(1)))
            val (out, at) = leftAlone(plan)
            assertEquals("$intro: $plan", 120.0, out, 0.1)
            assertEquals("$intro: $plan", intro.toDouble(), at, 0.1)
        }
    }

    /** Finale lungo col ritmo: ci si mixa sopra, e il break del nuovo arriva quando il vecchio è finito del tutto. */
    @Test
    fun longFinale_isMixedOver() {
        val out = song(shortIntro.dropLast(1) + (15 to "KHB") + (4 to "HP"))
        val (end, at) = leftAlone(plan(out, song(listOf(4 to "P", 12 to "KHBPL", 8 to "HPL", 32 to "KHBPL", 16 to "PL", 16 to "KHBPL"))))
        assertEquals("chi esce", 139.0, end, 1.0)
        assertEquals("chi entra", 16.0, at, 0.1)
    }
}

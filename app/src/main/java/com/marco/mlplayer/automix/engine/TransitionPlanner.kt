// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.MediaType
import com.marco.mlplayer.automix.PlayableTrack
import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.AutoMixCamelotClassifier
import com.marco.mlplayer.automix.analysis.BeatGrid
import com.marco.mlplayer.automix.analysis.EndingStyle
import com.marco.mlplayer.automix.analysis.HarmonicCompatibilityTier
import com.marco.mlplayer.automix.analysis.IntroStyle
import com.marco.mlplayer.automix.analysis.WindowAnalysis
import com.marco.mlplayer.automix.api.AutoMixSettings
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixShape
import com.marco.mlplayer.automix.api.CamelotKey
import com.marco.mlplayer.automix.api.TransitionDurationMode
import com.marco.mlplayer.automix.api.TransitionStyle
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToLong

sealed interface MixDecision

/** No mix: the queue advances exactly as it would without AutoMix. */
data class MixBypass(val reason: String) : MixDecision

/**
 * One transition. All times are media ms; outgoing times are on the
 * outgoing song's timeline, incoming ones on the incoming song's.
 */
data class MixPlan(
    /** Where the fade begins on the outgoing song. */
    val cueOutMs: Long,
    /** The incoming position heard at [cueOutMs]. */
    val cueInMs: Long,
    /** Length of the fade, in outgoing time. */
    val overlapMs: Long,
    val shape: MixShape,
    val style: TransitionStyle,
    /** Incoming playback speed while beat-locked; 1 otherwise. */
    val tempoRatio: Float = 1f,
    val beatLocked: Boolean = false,
    /** Outgoing time at which the low end moves to the incoming deck. */
    val bassSwapAtMs: Long? = null,
    val bassSwapRampMs: Long = 0L,
    val bpm: Float? = null,
    val keyPair: String? = null,
    /** False only when lyrics say both songs sing during the overlap. */
    val vocalSafe: Boolean = true,
    /** Beat-locked mixes: the grids the lock aligns, and the phrase length in bars. */
    val outGrid: BeatGrid? = null,
    val inGrid: BeatGrid? = null,
    val bars: Int? = null,
    /** Modalità DJ: filtri da console sui due deck. */
    val outFilter: DjFilter? = null,
    val inFilter: DjFilter? = null,
    /** Sonara: il tipo di passaggio e perché è stato scelto. */
    val move: MixMove = MixMove.FADE,
    val why: String? = null,
    /** A che punto (0..1) il comando passa al brano in entrata. */
    val pivot: Float = 0.5f,
    /** Vedi [driftAt]: vuota quando i due brani stanno sulla griglia, cioè quasi sempre. */
    val drift: List<Double> = emptyList(),
    /** Effetto sul brano in uscita: può cominciare prima di [cueOutMs]. */
    val fx: FxPlan? = null,
) : MixDecision {
    val endOutMs: Long get() = cueOutMs + overlapMs

    /**
     * La corsa del filtro su chi esce. Se toglie i bassi comincia quando passano all'altro, se no per un pezzo non li
     * avrebbe nessuno; se ovatta può cominciare subito. Prima del drop: la rincorsa delle ultime 4 battute.
     */
    fun sweepOut(): EqAutomation? {
        val filter = outFilter ?: return null
        val turn = cueOutMs + (overlapMs * pivot).toLong()
        val (from, length) = when {
            shape == MixShape.TAKEOVER -> minOf(turn - cueOutMs, (4 * (outGrid?.barMs ?: 2_000.0)).toLong()).let { turn - it to it }
            filter.highPass && bassSwapAtMs != null -> turn to minOf(overlapMs * 3 / 10, endOutMs - turn)
            else -> cueOutMs to overlapMs * 6 / 10
        }
        return EqAutomation(from * 1000, 1f, 0f, length.coerceAtLeast(1L) * 1000)
    }

    /** Il filtro su chi entra si apre; se gli toglieva i bassi, è aperto quando tocca a lui portarli. */
    fun sweepIn(): EqAutomation? {
        val filter = inFilter ?: return null
        val part = if (filter.highPass && bassSwapAtMs != null) pivot.toDouble() else 0.6
        return EqAutomation(cueInMs * 1000, 0f, 1f, (overlapMs * tempoRatio * part * 1000).toLong().coerceAtLeast(1L))
    }

    /** Incoming position that lines up with outgoing position [outgoingMs]. */
    fun incomingTimeFor(outgoingMs: Long): Long = cueInMs + ((outgoingMs - cueOutMs) * tempoRatio + driftAt(outgoingMs)).roundToLong()

    /** Dove i colpi veri dei due brani non stanno sulla loro griglia, quanto spostare chi entra: una voce per battuta. */
    private fun driftAt(outgoingMs: Long): Double {
        val grid = outGrid
        if (drift.isEmpty() || grid == null) return 0.0
        val at = ((outgoingMs - cueOutMs) / grid.barMs - 0.5).coerceIn(0.0, drift.lastIndex.toDouble())
        val before = at.toInt()
        val after = minOf(before + 1, drift.lastIndex)
        return drift[before] + (drift[after] - drift[before]) * (at - before)
    }
}

data class PlanInput(
    val outgoing: PlayableTrack,
    val incoming: PlayableTrack,
    val outgoingDurationMs: Long,
    /** 0 when not known yet. */
    val incomingDurationMs: Long,
    val outgoingSignature: AcousticSignature?,
    val incomingSignature: AcousticSignature?,
    val settings: AutoMixSettings,
    val userSpeed: Float,
    val userPitch: Float,
    /** Il freno si può usare: acceso, e l'audio passa dagli effetti di Sonara. */
    val effects: Boolean = false,
    /** Il passaggio di prima, per non ripetere sempre lo stesso effetto. */
    val lastMove: MixMove? = null,
    /** Il passaggio non può cominciare prima di qui: serve quando ci si è spostati nel brano. */
    val fromMs: Long = 0L,
)

/**
 * Chooses how two songs meet. A beat-matched mix happens only when both
 * grids are confident and the tempos are within a pitch-safe stretch;
 * anything uncertain gets a fade shaped by how the outgoing song actually
 * ends, because a confidently wrong beatmix sounds worse than a clean fade.
 */
object TransitionPlanner {
    const val MIN_TRACK_MS = 30_000L
    internal const val MIN_BEAT_CONFIDENCE = 0.6f
    private const val MIN_KEY_CONFIDENCE = 0.5f
    private const val MAX_TEMPO_STRETCH = 0.06f
    // Sonara, modalità DJ
    internal const val DJ_MAX_TEMPO_STRETCH = 0.20f
    /** Una voce accelerata di più si sente. */
    private const val SONG_MAX_TEMPO_STRETCH = 0.08f
    private const val DANCE_BEATS = 0.45f
    private const val DJ_INSTRUMENTAL_SLACK_BARS = 4
    private const val MAX_INTRO_TRIM_MS = 10_000L
    private const val MAX_OUTRO_TRIM_MS = 20_000L
    private const val AUTO_BEATMIX_MAX_MS = 20_000L
    private const val UNKNOWN_FADE_MS = 8_000L

    fun plan(input: PlanInput): MixDecision {
        if (input.outgoing.mediaType != MediaType.SONG || input.incoming.mediaType != MediaType.SONG) {
            return MixBypass("not a song")
        }
        if (input.outgoingDurationMs < MIN_TRACK_MS ||
            input.incomingDurationMs in 1 until MIN_TRACK_MS
        ) {
            return MixBypass("short track")
        }
        if (isAlbumSequence(input.outgoing, input.incoming)) return MixBypass("album sequence plays gapless")
        val outro = input.outgoingSignature?.outro
        val intro = input.incomingSignature?.intro
        val outEnd = outro?.audibleEndMs
            ?.coerceIn(input.outgoingDurationMs - MAX_OUTRO_TRIM_MS, input.outgoingDurationMs)
            ?: input.outgoingDurationMs
        val inStart = intro?.audibleStartMs?.coerceIn(0L, MAX_INTRO_TRIM_MS) ?: 0L
        val mix = beatmix(input, outro, intro, outEnd, inStart)
        val dance = input.settings.djMode && isDance(input)
        if (mix == null) {
            // a tempo non si può: un brano finisce e l'altro comincia (il freno solo ogni tanto, con la musica da ballo)
            (if (dance && input.effects) DjMoves.brake(input, outEnd, inStart) else null)?.let { return it }
            SongMix.plan(input, outEnd, inStart)?.let { return it }
        }
        val plan = mix ?: fade(input, outro, intro, outEnd, inStart)
        // le canzoni restano pulite: niente filtri, tranne la rincorsa prima del drop
        if (!input.settings.djMode || !dance && plan.move != MixMove.DROP || plan.overlapMs < MIN_FILTER_MS || plan.shape == MixShape.CUT) return plan
        // Il filtro vale anche per i passaggi non a tempo. Chi chiude da solo (finale secco) non si tocca.
        val out = when (plan.move) {
            MixMove.FILTER -> DjFilter.THIN
            MixMove.DROP -> DjFilter.LIFT
            else -> DjFilter.outgoing(input.outgoingSignature, input.incomingSignature, plan)
        }
        return plan.copy(
            outFilter = out.takeIf { plan.shape != MixShape.HOLD_OUTGOING },
            inFilter = DjFilter.incoming(out, input.incomingSignature, plan),
        )
    }

    /**
     * DJ, oltre 16 battute: il passaggio deve stare su parti strumentali (a
     * parte le ultime/prime battute). Senza testo sincronizzato non si sa, e
     * ci si ferma a 32.
     */
    private fun instrumentalEnough(candidate: Candidate, barMs: Double, ratio: Float, input: PlanInput): Boolean {
        if (candidate.bars <= 16) return true
        val outVocals = input.outgoingSignature?.vocals
        val inVocals = input.incomingSignature?.vocals
        // senza testo, oltre 32 battute solo se entrambi sono dichiarati «Extended»
        val extended = listOf(input.outgoing, input.incoming).all { it.title.contains("extended", ignoreCase = true) }
        if (candidate.bars > 32 && (outVocals == null || inVocals == null) && !extended) return false
        val slack = DJ_INSTRUMENTAL_SLACK_BARS * barMs
        val outFree = outVocals == null || outVocals.none { it.endMs > candidate.cueOut + slack }
        val inFree = inVocals == null ||
            inVocals.none { it.endMs > candidate.cueIn && it.startMs < candidate.cueIn + (candidate.overlap - slack) * ratio }
        return outFree && inFree
    }

    /** The next track of the same album: the artist sequenced that join, keep it. */
    private fun isAlbumSequence(outgoing: PlayableTrack, incoming: PlayableTrack): Boolean {
        val album = outgoing.album?.trim()?.lowercase().orEmpty()
        val outNumber = outgoing.trackNumber ?: return false
        val inNumber = incoming.trackNumber ?: return false
        return album.isNotEmpty() && album == incoming.album?.trim()?.lowercase() && inNumber == outNumber + 1
    }

    private fun beatmix(
        input: PlanInput,
        outro: WindowAnalysis?,
        intro: WindowAnalysis?,
        outEnd: Long,
        inStart: Long,
    ): MixPlan? {
        // Tempo matching changes the speed; never fight a user-chosen speed or pitch.
        if (input.userSpeed != 1f || input.userPitch != 1f || outro == null || intro == null) return null
        val outGrid = outro.grid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE } ?: return null
        val inGrid = intro.grid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE } ?: return null
        val dj = input.settings.djMode
        val dance = isDance(input)
        val ratio = tempoRatio(outGrid, inGrid, if (!dj) MAX_TEMPO_STRETCH else if (dance) DJ_MAX_TEMPO_STRETCH else SONG_MAX_TEMPO_STRETCH) ?: return null
        val keys = keyPair(outro, intro)
        val dissonant = keys?.let {
            AutoMixCamelotClassifier.compatibility(it.first, it.second) == HarmonicCompatibilityTier.DISSONANT
        } == true
        val clash = !dj && dissonant
        val barMs = outGrid.barMs
        val preferred = if (dj) 64 else when (input.settings.durationMode) {
            TransitionDurationMode.AUTO -> if (8 * barMs <= AUTO_BEATMIX_MAX_MS) 8 else 4
            TransitionDurationMode.MANUAL -> listOf(4, 8, 16).minBy { abs(it * barMs - input.settings.targetDurationSeconds * 1000.0) }
        }
        // con le parti dei due brani si sceglie da quelle; senza Modalità DJ restano le durate brevi di sempre
        // due canzoni a tempo stanno insieme il tempo di un'intro, non mezzo minuto
        val together = if (dj && !dance) (SONG_BLEND_MS / barMs).toInt().coerceIn(4, 16) else preferred
        Maps.of(input)?.let { return scouted(input, it, if (clash) 4 else together, outGrid, inGrid, ratio, keys, dissonant, outEnd, inStart) }
        val swapEnabled = input.settings.spectralFilterSweepsEnabled
        val shape = if (swapEnabled) MixShape.BASS_SWAP else MixShape.EQUAL_POWER
        fun bestOf(lengths: List<Int>) = lengths.flatMap { bars ->
            val overlap = bars * barMs
            val latest = outGrid.downbeatAtOrBefore(outEnd - overlap)
            val cueOuts = (0..if (dj) DJ_PHRASE_SEARCH_BARS else MAX_PHRASE_SEARCH_BARS).map { latest - it * barMs }
                .filter { it >= outro.startMs && it >= input.outgoingDurationMs * 0.5 && it >= input.fromMs }
            cueIns(inGrid, intro, inStart, overlap * ratio).flatMap { cueIn ->
                cueOuts.map { cueOut ->
                    Candidate(bars, cueOut, cueIn, overlap, ((latest - cueOut) / barMs).roundToLong().toInt())
                }
            }
        }.filter { !dj || instrumentalEnough(it, barMs, ratio, input) }
            .map { candidate ->
                candidate to score(candidate, preferred, ratio, shape, outro, intro, input)
            }.maxByOrNull { it.second.total }
            ?.takeIf { it.second.clashMs <= MAX_BEATMIX_CLASH_MS }
        // DJ: lungo se intro e finale lo permettono, ma un passaggio più corto che finisce sul drop vale di più.
        val best = if (dj) {
            bestOf(DJ_LENGTHS)
        } else {
            // Clashing keys get the shortest phrase so the two harmonies barely meet.
            bestOf(listOf(16, 8, 4).filter { it <= if (clash) 4 else preferred })
        } ?: return null
        val (chosen, verdict) = best
        if (dj) return djPlan(input, chosen, verdict, outGrid, inGrid, intro, ratio, keys, dissonant, shape)
        val swapAt = if (swapEnabled) (chosen.cueOut + chosen.bars / 2 * barMs).roundToLong() else null
        return MixPlan(
            cueOutMs = chosen.cueOut.roundToLong(),
            cueInMs = chosen.cueIn.roundToLong(),
            overlapMs = chosen.overlap.roundToLong(),
            shape = shape,
            style = TransitionStyle.HARMONIC_BEATMIX,
            tempoRatio = ratio,
            beatLocked = true,
            bassSwapAtMs = swapAt,
            bassSwapRampMs = outGrid.beatMs.roundToLong(),
            bpm = outGrid.bpm,
            keyPair = keys?.let { "${it.first} \u2192 ${it.second}" },
            vocalSafe = verdict.vocalsKnown && verdict.clashMs == 0.0 && !verdict.cutsLine,
            outGrid = outGrid,
            inGrid = inGrid,
            bars = chosen.bars,
            move = MixMove.BLEND,
        )
    }

    /** Con le parti dei due brani: il passaggio migliore tra quelli immaginati da [MixScout], o null se insieme stanno male. */
    private fun scouted(
        input: PlanInput, maps: Maps, longest: Int, outGrid: BeatGrid, inGrid: BeatGrid, ratio: Float, keys: Pair<CamelotKey, CamelotKey>?, dissonant: Boolean,
        outEnd: Long, inStart: Long,
    ): MixPlan? {
        val pace = outGrid.barMs * ratio / inGrid.barMs
        val limits = maps.limits(input, outEnd, inStart, pace, longest)
        val shape = if (input.settings.spectralFilterSweepsEnabled) MixShape.BASS_SWAP else MixShape.EQUAL_POWER
        fun best(limits: MixScout.Limits, most: Int) = MixScout.blends(maps.out, maps.into, limits, most).mapNotNull { spot ->
            val overlap = spot.bars * outGrid.barMs
            val candidate = Candidate(spot.bars, maps.out.msAt(spot.out), maps.into.msAt(spot.into).coerceAtLeast(0.0), overlap, 0)
            if (spot.drop && !tailFits(candidate, input)) return@mapNotNull null
            // le voci al millesimo, non alla battuta
            val vocals = VocalCheck.of(input.outgoingSignature, input.incomingSignature, candidate.cueOut, candidate.cueIn, overlap, ratio, MixShape.BASS_SWAP)
            if (vocals.clashMs > MAX_BEATMIX_CLASH_MS) return@mapNotNull null
            Triple(spot, candidate to vocals, spot.score - (if (vocals.cutsLine) 1.5 else 0.0) - (if (vocals.hidesEntry) 1.0 else 0.0))
        }.maxByOrNull { it.third }
        // sotto questo voto i due brani insieme a lungo si danno fastidio: se i BPM sono vicini restano a tempo solo il
        // finale di uno e l'inizio dell'altro
        val close = abs(ratio - 1f) <= SONG_MAX_TEMPO_STRETCH && input.settings.djMode
        val best = best(limits, 24)?.takeIf { it.third >= if (limits.songs) WORST_SONG_BLEND else WORST_BLEND }
            ?: (if (close) best(limits.atTheEnds(), 200)?.takeIf { it.third >= WORST_SHORT_BLEND } else null) ?: return null
        val (spot, found) = best
        val (candidate, vocals) = found
        val why = MixScout.explain(maps.out, maps.into, spot, pace) + if (dissonant && !spot.drop && input.settings.djMode && !limits.songs) "; tonalità lontane, chi esce perde le note" else ""
        val drift = List(spot.bars + 1) { maps.into.shiftAt(spot.into + ((it + 0.5) * pace).toInt()) - maps.out.shiftAt(spot.out + it) * ratio }
        return blend(
            input, candidate, spot.swap.toDouble(), spot.drop, outGrid, inGrid, ratio, keys, dissonant, shape, why,
            vocals.known && vocals.clashMs == 0.0 && !vocals.cutsLine,
        ).copy(drift = if (drift.all { it == 0.0 }) emptyList() else drift)
    }

    /** Modalità DJ: il passaggio prende forma da quello che fa il brano in entrata mentre sale. */
    private fun djPlan(
        input: PlanInput, chosen: Candidate, verdict: Verdict, outGrid: BeatGrid, inGrid: BeatGrid, intro: WindowAnalysis,
        ratio: Float, keys: Pair<CamelotKey, CamelotKey>?, dissonant: Boolean, shape: MixShape,
    ): MixPlan {
        val rise = riseIn(intro, chosen, ratio)
        // il drop alla fine: chi esce lascia il posto e sfuma in una battuta
        val drop = rise != null && rise.at > 0.97 && rise.full && tailFits(chosen, input)
        // se il brano nuovo si riempie a metà strada i bassi passano lì, se no a metà passaggio
        val middle = rise != null && rise.at in 0.35..0.85
        val bar = if (drop) chosen.bars.toDouble() else if (middle) Math.round(rise!!.at * chosen.bars).toDouble() else chosen.bars / 2.0
        val why = when {
            drop -> "${chosen.bars} battute, e il nuovo brano esplode quando l'altro sparisce"
            dissonant -> "${chosen.bars} battute, tonalità lontane: chi esce perde le note e tiene il ritmo"
            middle -> "${chosen.bars} battute, i bassi passano quando il nuovo brano si riempie"
            else -> "${chosen.bars} battute, intro e finale stanno bene insieme"
        }
        return blend(input, chosen, bar, drop, outGrid, inGrid, ratio, keys, dissonant, shape, why, verdict.vocalsKnown && verdict.clashMs == 0.0 && !verdict.cutsLine)
    }

    /** Il passaggio a tempo di [chosen], coi bassi che cambiano mano alla battuta [bar]. */
    private fun blend(
        input: PlanInput, chosen: Candidate, bar: Double, drop: Boolean, outGrid: BeatGrid, inGrid: BeatGrid, ratio: Float,
        keys: Pair<CamelotKey, CamelotKey>?, dissonant: Boolean, shape: MixShape, why: String, vocalSafe: Boolean,
    ): MixPlan {
        val barMs = outGrid.barMs
        val overlap = chosen.overlap + if (drop) barMs else 0.0
        val turn = chosen.cueOut + bar * barMs
        val swapEnabled = input.settings.spectralFilterSweepsEnabled
        val ramp = if (drop) DROP_RAMP_MS else outGrid.beatMs.roundToLong()
        return MixPlan(
            cueOutMs = chosen.cueOut.roundToLong(),
            cueInMs = chosen.cueIn.roundToLong(),
            overlapMs = overlap.roundToLong(),
            shape = if (drop) MixShape.TAKEOVER else shape,
            style = TransitionStyle.HARMONIC_BEATMIX,
            tempoRatio = ratio,
            beatLocked = true,
            // sul drop i bassi devono essere già tornati quando arriva la cassa
            bassSwapAtMs = if (swapEnabled) (if (drop) turn - DROP_RAMP_MS else turn).roundToLong() else null,
            bassSwapRampMs = ramp,
            bpm = outGrid.bpm,
            keyPair = keys?.let { "${it.first} \u2192 ${it.second}" },
            vocalSafe = vocalSafe,
            outGrid = outGrid,
            inGrid = inGrid,
            bars = chosen.bars,
            pivot = ((turn - chosen.cueOut) / overlap).toFloat(),
            move = if (drop) MixMove.DROP else if (dissonant && input.settings.djMode && isDance(input)) MixMove.FILTER else MixMove.BLEND,
            why = why,
        )
    }

    /** Dopo il drop resta una battuta in cui chi esce sfuma. */
    private fun tailFits(candidate: Candidate, input: PlanInput): Boolean =
        candidate.cueOut + candidate.overlap * (1 + 1.0 / candidate.bars) <= input.outgoingDurationMs

    /** La salita più forte del brano in entrata durante il passaggio, e a che punto cade (0..1). */
    private class Rise(val at: Double, val db: Double, /** Dopo il brano è davvero pieno: un drop, non un piano che diventa mezzo forte. */ val full: Boolean)

    private fun riseIn(intro: WindowAnalysis, candidate: Candidate, ratio: Float): Rise? {
        val span = candidate.overlap * ratio
        val slack = span / candidate.bars / 4
        return intro.phrases.filter { it.shiftDb >= DROP_DB && it.ms > candidate.cueIn + slack && it.ms <= candidate.cueIn + span + slack }
            .maxByOrNull { it.shiftDb }
            ?.let { Rise(((it.ms - candidate.cueIn) / span).coerceAtMost(1.0), it.shiftDb.toDouble(), intro.isFullAt(it.ms.toDouble(), slack * 16)) }
    }

    private class Candidate(val bars: Int, val cueOut: Double, val cueIn: Double, val overlap: Double, val barsBack: Int)

    private class Verdict(val total: Double, val clashMs: Double, val cutsLine: Boolean, val vocalsKnown: Boolean)

    /**
     * Where the incoming song may enter: its first downbeat after any silence,
     * or a later downbeat chosen so one of its energy rises (a drop or chorus)
     * lands exactly as the mix ends. Never more than [MAX_INTRO_SKIP_BARS] in,
     * and only while its grid is still the analysed one.
     */
    private fun cueIns(grid: BeatGrid, intro: WindowAnalysis, inStart: Long, incomingSpan: Double): List<Double> {
        val first = grid.downbeatAtOrAfter(inStart.toDouble())
        val latest = first + MAX_INTRO_SKIP_BARS * grid.barMs
        val dropAligned = intro.phrases.filter { it.shiftDb > 0 }
            .map { grid.downbeatAtOrBefore(it.ms - incomingSpan + grid.barMs / 4) }
            .filter { it in first..latest }
        return (listOf(first) + dropAligned).distinct().filter { it + incomingSpan <= intro.endMs }
    }

    /**
     * Judges a candidate the way a DJ listens: start on a section change,
     * let the incoming drop hit as the old song leaves, never sing over
     * singing, never turn a line down mid-word, never hide a new vocal under
     * the old song, and keep as much of the outgoing outro as possible.
     */
    private fun score(
        candidate: Candidate,
        preferredBars: Int,
        ratio: Float,
        shape: MixShape,
        outro: WindowAnalysis,
        intro: WindowAnalysis,
        input: PlanInput,
    ): Verdict {
        val bar = candidate.overlap / candidate.bars
        val sectionAtStart = outro.phrases.filter { abs(it.ms - candidate.cueOut) <= bar / 4 }
            .maxOfOrNull { abs(it.shiftDb).toDouble() } ?: 0.0
        val incomingEnd = candidate.cueIn + candidate.overlap * ratio
        val dropAtEnd = intro.phrases.filter { it.shiftDb > 0 && abs(it.ms - incomingEnd) <= bar / 4 }
            .maxOfOrNull { it.shiftDb.toDouble() } ?: 0.0
        val vocals = VocalCheck.of(
            input.outgoingSignature, input.incomingSignature,
            candidate.cueOut, candidate.cueIn, candidate.overlap, ratio, shape,
        )
        val dj = input.settings.djMode
        val inside = if (dj) riseIn(intro, candidate, ratio) else null
        val riseValue = when {
            inside == null || inside.at > 0.97 && !inside.full -> 0.0
            // il cambio sul drop è il più d'effetto, ma non due volte di fila
            inside.at > 0.97 -> if (!tailFits(candidate, input) || input.lastMove == MixMove.DROP) -DROP_BONUS else DROP_BONUS
            // il brano nuovo è già pieno mentre l'altro ha ancora i bassi: si pestano
            inside.at < 0.35 -> -EARLY_RISE_COST
            inside.at <= 0.85 -> inside.db.coerceAtMost(PHRASE_SCORE_CAP) * 0.6
            else -> 0.0
        }
        val shortness = if (dj) DJ_LENGTH_VALUE * ln(DJ_LENGTHS.first().toDouble() / candidate.bars)
            else (preferredBars / candidate.bars - 1) * SHORTER_PHRASE_COST
        val total = sectionAtStart.coerceAtMost(PHRASE_SCORE_CAP) +
            dropAtEnd.coerceAtMost(PHRASE_SCORE_CAP) + riseValue -
            candidate.barsBack * LOST_BAR_COST -
            shortness -
            vocals.clashMs / 1000.0 * CLASH_COST_PER_SECOND -
            (offPhrase(outro, candidate.cueOut, bar) + offPhrase(intro, candidate.cueIn, bar * ratio)) *
            (if (dj) DJ_OFF_PHRASE_COST else OFF_PHRASE_COST) -
            (if (vocals.cutsLine) CUT_LINE_COST else 0.0) -
            (if (vocals.hidesEntry) HIDDEN_ENTRY_COST else 0.0) -
            (candidate.cueIn - intro.startMs).coerceAtLeast(0.0) / bar * SKIPPED_INTRO_BAR_COST
        return Verdict(total, vocals.clashMs, vocals.cutsLine, vocals.known)
    }

    /** 1 se [ms] non cade a gruppi di 8 battute dal cambio di sezione più netto della finestra. */
    private fun offPhrase(window: WindowAnalysis, ms: Double, barMs: Double): Int {
        val anchor = window.phrases.maxByOrNull { abs(it.shiftDb) } ?: return 0
        return if (((ms - anchor.ms) / barMs).roundToLong().mod(8L) == 0L) 0 else 1
    }

    private fun fade(
        input: PlanInput,
        outro: WindowAnalysis?,
        intro: WindowAnalysis?,
        outEnd: Long,
        inStart: Long,
    ): MixPlan {
        var shape = MixShape.EQUAL_POWER
        var overlap = when {
            input.settings.durationMode == TransitionDurationMode.MANUAL ->
                input.settings.targetDurationSeconds * 1000L
            outro == null -> UNKNOWN_FADE_MS
            outro.ending == EndingStyle.FADE_OUT ->
                (outEnd - (outro.fadeStartMs ?: outEnd)).coerceIn(6_000L, 12_000L)
            outro.ending == EndingStyle.COLD -> {
                // Let the last hit land: the next song rises under it and takes over at the stop.
                shape = MixShape.HOLD_OUTGOING
                if (intro?.intro == IntroStyle.COLD) 500L else 2_000L
            }
            else -> 6_000L
        }
        overlap = overlap.coerceAtMost((input.outgoingDurationMs * 0.4).toLong()).coerceAtLeast(500L)
        var cueOut = (outEnd - overlap).coerceAtLeast(0L)
        val outSig = input.outgoingSignature
        val inSig = input.incomingSignature
        // Wait for the singer: a line still running while the old song turns
        // down is cut mid-word, so the fade starts when that line ends.
        val lineEnd = outSig?.vocals
            ?.filter { it.startMs < cueOut + overlap * 3 / 4 && it.endMs > cueOut }
            ?.maxOfOrNull { it.endMs }
        if (lineEnd != null && shape != MixShape.HOLD_OUTGOING) {
            cueOut = minOf(lineEnd, outEnd - MIN_VOCAL_FADE_MS)
            overlap = outEnd - cueOut
        }
        // A new vocal should not start while the next song is still faint under the old one.
        val firstLine = inSig?.vocals?.firstOrNull { it.endMs > inStart }?.startMs
        if (firstLine != null && firstLine < inStart + overlap / 2) {
            overlap = maxOf(MIN_VOCAL_FADE_MS, (firstLine - inStart) * 2).coerceAtMost(outEnd - cueOut)
            cueOut = outEnd - overlap
        }
        val outVocals = outSig?.hasVocalsBetween(cueOut, outEnd)
        val inVocals = inSig?.hasVocalsBetween(inStart, inStart + overlap)
        if (outVocals == true && inVocals == true && overlap > VOCAL_CLASH_MS) {
            overlap = VOCAL_CLASH_MS
            cueOut = outEnd - overlap
        }
        val swap = input.settings.spectralFilterSweepsEnabled && when (shape) {
            MixShape.HOLD_OUTGOING -> overlap >= 1_500L
            else -> overlap >= 6_000L
        }
        if (swap && shape == MixShape.EQUAL_POWER) shape = MixShape.BASS_SWAP
        return MixPlan(
            cueOutMs = cueOut,
            cueInMs = inStart,
            overlapMs = overlap,
            shape = shape,
            style = if (swap) TransitionStyle.SPECTRAL_SWEEP else TransitionStyle.PERCEPTUAL_FADE,
            bassSwapAtMs = when {
                !swap -> null
                shape == MixShape.BASS_SWAP -> cueOut + overlap / 2
                else -> cueOut + overlap
            },
            bassSwapRampMs = if (shape == MixShape.BASS_SWAP) 1_500L else 250L,
            keyPair = keyPair(outro, intro)?.let { "${it.first} → ${it.second}" },
            vocalSafe = !(outVocals == true && inVocals == true) && outVocals != null && inVocals != null,
            move = if (shape == MixShape.HOLD_OUTGOING) MixMove.ENDING else MixMove.FADE,
        )
    }

    /** Incoming speed that matches the outgoing tempo, allowing half/double time, or null if too far. */
    internal fun tempoRatio(outGrid: BeatGrid, inGrid: BeatGrid, maxStretch: Float): Float? =
        listOf(0.5f, 1f, 2f)
            .map { factor -> outGrid.bpm / (inGrid.bpm * factor) }
            .minBy { abs(it - 1f) }
            .takeIf { abs(it - 1f) <= maxStretch }

    /** Musica da ballo: cassa dritta su tutti i battiti e un tempo da ballo, in tutti e due i brani. Senza analisi della cassa si dà per buono. */
    internal fun isDance(input: PlanInput): Boolean = listOf(
        input.outgoing to input.outgoingSignature, input.incoming to input.incomingSignature,
    ).filter { (_, signature) -> signature?.intro != null || signature?.outro != null }.let { known ->
        // di un brano non ancora analizzato non si sa niente: decide l'altro
        known.isNotEmpty() && known.all { (track, signature) -> isDance(track, signature) }
    }

    private fun isDance(track: PlayableTrack, signature: AcousticSignature?): Boolean {
        val club = CLUB_TITLE.containsMatchIn(track.title) || (signature?.durationMs ?: 0) > CLUB_MS
        val ends = listOfNotNull(signature?.intro, signature?.outro)
        val grids = ends.mapNotNull { it.grid }.filter { it.confidence >= MIN_BEAT_CONFIDENCE }
        return ends.all { it.bands.isEmpty() } || grids.any { it.bpm in (if (club) CLUB_BPM else DANCE_BPM) } && ends.maxOf { it.fourFloor } >= DANCE_BEATS
    }

    private val DANCE_BPM = 123f..165f
    /** La house lenta si riconosce dalla versione lunga: a 120 BPM con la cassa dritta c'è anche molto pop. */
    private val CLUB_BPM = 112f..165f
    private val CLUB_TITLE = Regex("extended|club|original mix|dub mix", RegexOption.IGNORE_CASE)
    private const val CLUB_MS = 330_000L

    internal fun keyPair(outro: WindowAnalysis?, intro: WindowAnalysis?): Pair<CamelotKey, CamelotKey>? {
        val out = outro?.camelotKey?.takeIf { outro.keyConfidence >= MIN_KEY_CONFIDENCE } ?: return null
        val incoming = intro?.camelotKey?.takeIf { intro.keyConfidence >= MIN_KEY_CONFIDENCE } ?: return null
        return CamelotKey(out) to CamelotKey(incoming)
    }

    private val DJ_LENGTHS = listOf(64, 48, 32, 24, 16, 8)
    /** Ogni dimezzamento della lunghezza costa circa 2,5 punti: un drop da 5 dB in fondo vale di più. */
    private const val DJ_LENGTH_VALUE = 3.6
    /** Da quanti dB in su una salita è un ingresso vero (cassa, drop, ritornello). */
    internal const val DROP_DB = 3f
    private const val EARLY_RISE_COST = 5.0
    private const val DROP_BONUS = 3.0
    private const val WORST_BLEND = -3.0
    private const val WORST_SONG_BLEND = 2.0
    private const val WORST_SHORT_BLEND = -12.0
    private const val SONG_BLEND_MS = 17_000.0
    private const val DROP_RAMP_MS = 60L
    private const val VOCAL_CLASH_MS = 4_000L
    private const val MIN_VOCAL_FADE_MS = 3_000L
    // Each bar earlier drops that much of the outgoing outro; four bars is a DJ-sized trade.
    private const val MAX_PHRASE_SEARCH_BARS = 4
    private const val MAX_INTRO_SKIP_BARS = 8
    private const val MIN_FILTER_MS = 2_000L
    private const val DJ_PHRASE_SEARCH_BARS = 8
    private const val OFF_PHRASE_COST = 4.0
    private const val DJ_OFF_PHRASE_COST = 12.0
    private const val MAX_BEATMIX_CLASH_MS = 1_500.0
    // Score weights, in "dB of phrase change" so each trades off against phrasing.
    private const val PHRASE_SCORE_CAP = 8.0
    private const val LOST_BAR_COST = 1.5
    private const val SHORTER_PHRASE_COST = 2.0
    private const val CLASH_COST_PER_SECOND = 4.0
    private const val CUT_LINE_COST = 6.0
    private const val HIDDEN_ENTRY_COST = 4.0
    private const val SKIPPED_INTRO_BAR_COST = 0.75
}

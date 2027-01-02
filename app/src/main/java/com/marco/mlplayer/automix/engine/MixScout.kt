// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.PartKind
import com.marco.mlplayer.automix.analysis.TrackMap
import com.marco.mlplayer.automix.api.MixShape
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Modalità DJ: cerca dove uscire da un brano e dove entrare nell'altro. Per ogni passaggio possibile immagina battuta
 * per battuta quello che si sentirebbe (chi ha la cassa, i bassi, la melodia, la voce) e gli dà un voto, come farebbe un
 * DJ che conosce i due brani:
 * - la cassa non deve mancare e il livello non deve crollare a metà;
 * - due melodie piene o due voci insieme no;
 * - non si butta via un ritornello di chi esce, né la parte buona di chi entra;
 * - si entra, si scambiano i bassi e si esce dove cambia una parte;
 * - quando il vecchio finisce, il nuovo apre il suo drop o il suo break: mai a metà di uno dei due.
 */
internal object MixScout {
    /**
     * [out] e [into]: battute (delle rispettive mappe) dove comincia il passaggio, [bars] quanto dura, [swap] dopo quante
     * passano i bassi. [drop]: chi esce sparisce sul colpo alla fine. [bars] = 0: nessuna sovrapposizione, solo il cambio.
     */
    class Spot(val out: Int, val into: Int, val bars: Int, val swap: Int, val drop: Boolean, val score: Double)

    class Limits(
        /** Oltre quante battute non andare (per esempio se non si sa dove cantano). */
        val longest: Int,
        /** Ultima battuta di chi esce in cui si sente qualcosa, e prima in cui si può cominciare. */
        val outEnd: Int, val outFrom: Int,
        /** Prima battuta di chi entra in cui si sente qualcosa, e quante se ne possono saltare. */
        val intoFrom: Int, val mostSkip: Int,
        /** Quante battute di chi entra passano in una di chi esce (0,5 o 2 se un BPM è il doppio dell'altro). */
        val pace: Double,
        /** Canzoni, non musica da ballo: due melodie (e forse due voci) insieme danno più fastidio. */
        val songs: Boolean,
        val allowDrop: Boolean,
        /** Il passaggio di prima era già un cambio sul drop. */
        val droppedBefore: Boolean,
    ) {
        /** Solo le ultime battute del vecchio sotto all'inizio vero del nuovo: dei due brani non si perde niente. */
        fun atTheEnds() = Limits(
            SHORT, outEnd, maxOf(outFrom, outEnd - SHORT - LONGEST_TAIL), intoFrom, 0, pace, songs, allowDrop, droppedBefore,
        )
    }

    private val LENGTHS = listOf(4, 8, 12, 16, 20, 24, 32, 48, 64)

    /** I passaggi migliori con sovrapposizione, dal più convincente. */
    fun blends(out: TrackMap, into: TrackMap, limits: Limits, most: Int): List<Spot> {
        val found = ArrayList<Spot>()
        val outLoss = loss(out, limits.outEnd)
        val intoSkip = skip(into, limits.intoFrom)
        val outAnchor = anchor(out)
        val intoAnchor = anchor(into)
        val close = closing(out, limits.outEnd)
        // oltre alle lunghezze solite, quelle che portano dall'inizio di chi entra al suo drop e al suo break: un'intro può durare 7 battute
        val own = listOfNotNull(
            into.parts.firstOrNull { it.from > limits.intoFrom && (it.kind == PartKind.DROP || it.kind == PartKind.GROOVE) },
            into.parts.firstOrNull { opensBreak(into, it.from) },
        ).map { ((it.from - limits.intoFrom) / limits.pace).roundToInt() }
        for (bars in (LENGTHS + own).distinct()) {
            if (bars !in 4..limits.longest) continue
            val span = (bars * limits.pace).roundToInt()
            for (o in limits.outFrom..limits.outEnd - bars) {
                // si comincia a gruppi di 4 battute contate da dove il brano cambia parte, o contandole all'indietro dalla sua fine
                if ((o - outAnchor).mod(4) != 0 && out.partStarting(o) == null && o + bars != close) continue
                for (i in limits.intoFrom..minOf(limits.intoFrom + limits.mostSkip, into.bars.size - span)) {
                    if ((i - intoAnchor).mod(4) != 0 && i != limits.intoFrom) continue
                    val fixed = edges(out, into, o, i, bars, span, outAnchor, intoAnchor, close) + LENGTH_VALUE * ln(bars / 4.0) / LN2 - (if (bars > 4 && bars % 8 != 0) ODD_LENGTH else 0.0) - outLoss[o + bars] - intoSkip[i]
                    val swaps = LinkedHashSet<Int>().apply {
                        add(bars / 2)
                        for (p in out.parts) add(p.from - o)
                        for (p in into.parts) add(((p.from - i) / limits.pace).roundToInt())
                    }
                    // se canta fino all'ultimo, abbassarlo lì taglia la frase: meglio lasciarlo finire
                    val singing = o + bars == close && (o + bars - 2 until o + bars).any { (out.bars.getOrNull(it)?.vocal ?: 0.0) > 0.5 }
                    for (swap in swaps) {
                        if (swap < bars / 4 || swap > bars * 7 / 8 || swap < 2) continue
                        found += Spot(o, i, bars, swap, false, fixed + swapValue(out, into, o, i, swap, limits.pace) - (if (singing) TOGETHER else 0.0) - heard(out, into, o, i, bars, swap, false, limits))
                    }
                    if (limits.allowDrop && (bars >= 8 || bars >= (if (limits.songs) 4 else SHORTEST_DROP) && o + bars == close) && o + bars < limits.outEnd + 1 && lands(into, i + span)) {
                        // meglio di tutto se parte dove il vecchio finisce; con poche battute sotto vale solo lì, e non due volte di fila
                        val value = if (limits.droppedBefore || bars < 16 && o + bars != close || !firstFull(into, i + span)) 0.0 else DROP_VALUE
                        // aspettare il drop mentre il vecchio sta già svanendo fa un buco
                        val fading = TAIL_BAR * 2 * (o + bars - close).coerceAtLeast(0)
                        found += Spot(o, i, bars, bars, true, fixed + value - fading - heard(out, into, o, i, bars, bars, true, limits))
                    }
                }
            }
        }
        return found.sortedByDescending { it.score }.take(most)
    }

    /** Il punto migliore per lasciare un brano di colpo ed entrare nell'altro, senza sovrapporli. [tail]: battute che servono all'effetto. */
    fun cut(out: TrackMap, into: TrackMap?, limits: Limits, tail: Int): Spot? {
        val outLoss = loss(out, limits.outEnd)
        val outAnchor = anchor(out)
        val exit = (limits.outFrom..limits.outEnd - tail).filter { (it - outAnchor).mod(4) == 0 || out.partStarting(it) != null }.maxByOrNull { o ->
            val part = out.partStarting(o)
            // meglio alla fine di una parte piena, e mai con una frase a metà
            val singing = o > 0 && o < out.bars.size && out.bars[o - 1].vocal > 0.6 && out.bars[o].vocal > 0.6
            // il freno su un pezzo già quasi muto non si sente
            val faint = if (o > 0) 3 * (0.6 - out.bars[o - 1].density).coerceAtLeast(0.0) else 0.0
            -faint + (part?.let { 3 * it.change } ?: 0.0) + (if ((o - outAnchor).mod(8) == 0) 1.0 else 0.0) - outLoss[o] - (if (singing) 3.0 else 0.0)
        } ?: return null
        if (into == null) return Spot(exit, 0, 0, 0, false, 0.0)
        val intoSkip = skip(into, limits.intoFrom)
        val entry = (limits.intoFrom..minOf(limits.intoFrom + limits.mostSkip, into.bars.size - 4)).filter { it == limits.intoFrom || into.partStarting(it) != null }.maxByOrNull { i ->
            // dopo un'uscita di colpo serve qualcosa che regga: la cassa, o almeno un brano già pieno
            val ahead = into.bars.subList(i, i + 4)
            3 * ahead.map { it.density }.average() + (if (ahead.all { it.hasKick }) 1.5 else 0.0) - intoSkip[i]
        } ?: limits.intoFrom
        return Spot(exit, entry, 0, 0, false, 0.0)
    }

    /** Quanto costa quello che di [map] non si sente più se si esce alla battuta b. Le parti vuote costano poco. */
    private fun loss(map: TrackMap, end: Int): DoubleArray {
        val out = DoubleArray(map.bars.size + 2)
        for (b in map.bars.indices.reversed()) out[b] = out[b + 1] + if (b < end) worth(map.bars[b]) else 0.0
        return out
    }

    /** Quanto costa saltare l'inizio di [map] ed entrare alla battuta b. */
    private fun skip(map: TrackMap, from: Int): DoubleArray {
        val out = DoubleArray(map.bars.size + 1)
        for (b in map.bars.indices) out[b + 1] = out[b] + if (b >= from) worth(map.bars[b]) else 0.0
        return out
    }

    private fun worth(bar: TrackMap.Bar) = 0.04 + 0.4 * ((bar.density - 0.6) / 0.4).coerceIn(0.0, 1.0) + 0.25 * bar.vocal

    /** Da dove contare i gruppi di 8 battute: il cambio di parte più netto. */
    private fun anchor(map: TrackMap): Int = map.parts.drop(1).maxByOrNull { it.change }?.from ?: map.parts.firstOrNull()?.from ?: 0

    /** Quanto è giusto cominciare e finire lì: sul cambio di una parte, e con le frasi dei due brani in fila. */
    private fun edges(out: TrackMap, into: TrackMap, o: Int, i: Int, bars: Int, span: Int, outAnchor: Int, intoAnchor: Int, close: Int): Double {
        var value = 0.0
        out.partStarting(o)?.let { value += 2.0 * it.change }
        value += landing(into, i + span)
        // e chi esce ha finito la sua parte
        out.partStarting(o + bars)?.let { value += (if (it.rise < 0) 1.5 else 1.0) * it.change }
        // l'ultimo drop dura anche 9 o 17 battute: il cambio va dove finisce davvero, non una battuta prima
        val closes = o + bars == close
        // la coda che sfuma si può lasciare sotto al nuovo, ma non è musica da aspettare
        if (o + bars > close) value -= TAIL_BAR * (o + bars - close)
        val cut = out.partAt(o + bars)
        if (!closes && cut != null && cut.to - (o + bars) in 1..SCRAP && out.bars[o + bars].density > 0.6) value -= CUT_SHORT
        // finale del vecchio e break (o drop) del nuovo insieme: è il punto giusto, e le frasi sono già in fila
        val opens = opensBreak(into, i + span)
        if (closes && (opens || (into.partStarting(i + span)?.change ?: 0.0) >= CLEAR_CHANGE)) {
            // il primo drop o il primo break: se un break è già passato sotto all'altro, del nuovo si è persa la parte migliore
            val first = if (opens) into.parts.none { it.kind == PartKind.BREAK && it.from > i && it.from < i + span } else firstFull(into, i + span)
            return value + if (first) TOGETHER else 0.0
        }
        val slip = (o - outAnchor) - (i - intoAnchor)
        if (slip.mod(8) != 0) value -= OFF_PHRASE else if (slip.mod(16) != 0) value -= 0.4
        if ((o - outAnchor).mod(8) != 0) value -= 1.0
        return value
    }

    /** La battuta in cui chi esce ha finito davvero: dove comincia il finale, se è corto, o l'ultima se finisce netto. */
    private fun closing(out: TrackMap, outEnd: Int): Int {
        val heard = out.parts.filter { it.from < outEnd }
        val last = heard.takeLastWhile { it.kind == PartKind.OUTRO }.firstOrNull() ?: return outEnd
        return if (last.from > 0 && outEnd - last.from <= LONGEST_TAIL) last.from else outEnd
    }

    /**
     * A che punto è chi entra quando resta solo, alla battuta [at]. Bene se lì comincia una parte: il drop, o il break
     * dopo che il suo ritmo ha accompagnato fuori l'altro. Male a metà del drop, peggio se il break è già cominciato.
     */
    private fun landing(into: TrackMap, at: Int): Double {
        val here = into.partAt(at) ?: return 0.0
        if (opensBreak(into, at)) return BREAK_VALUE * here.change.coerceAtLeast(0.6)
        val fresh = if (here.from == at) here.change else 0.0
        val value = (if (here.rise > 0) 2.5 else 1.0) * fresh
        val middle = when (here.kind) {
            PartKind.INTRO, PartKind.OUTRO -> 0.0
            PartKind.DROP, PartKind.GROOVE -> MID_PART
            PartKind.BREAK, PartKind.BUILD -> if (into.bars[at].hasKick) MID_PART else MID_BREAK
        }
        return value - middle * (1 - fresh / CLEAR_CHANGE).coerceAtLeast(0.0)
    }

    /** Alla battuta [at] comincia il break, dopo un pezzo con la cassa. */
    private fun opensBreak(map: TrackMap, at: Int): Boolean {
        val part = map.partStarting(at) ?: return false
        return (part.kind == PartKind.BREAK || part.kind == PartKind.BUILD) && part.rise < 0 && at >= 4 && map.bars.subList(at - 4, at - 1).all { it.hasKick }
    }

    /** I bassi passano bene dove chi entra si riempie o chi esce si svuota, e solo se chi entra ce li ha. */
    private fun swapValue(out: TrackMap, into: TrackMap, o: Int, i: Int, swap: Int, pace: Double): Double {
        val at = i + (swap * pace).roundToInt()
        var value = 0.0
        into.partStarting(at)?.let { value += (if (it.rise > 0) 2.5 else -1.0) * it.change }
        out.partStarting(o + swap)?.let { value += (if (it.rise < 0) 2.0 else -0.5) * it.change }
        if (swap.mod(8) != 0) value -= 0.7
        return value
    }

    /** Alla battuta [at] chi entra si riempie per la prima volta: prima c'era solo l'intro. */
    private fun firstFull(into: TrackMap, at: Int): Boolean =
        into.parts.none { it.from < at && (it.kind == PartKind.DROP || it.kind == PartKind.GROOVE) }

    /** Alla battuta [at] chi entra esplode: prima meno, dopo pieno con la cassa. */
    private fun lands(into: TrackMap, at: Int): Boolean {
        val part = into.partStarting(at) ?: return false
        return part.rise > 0.5 && (part.kind == PartKind.DROP || part.kind == PartKind.GROOVE) && part.to - part.from >= 4 &&
            (at until minOf(at + 4, into.bars.size)).all { into.bars[it].density > 0.75 }
    }

    /** I difetti di quello che si sentirebbe, da qualche battuta prima a qualche battuta dopo. Più è alto, peggio è. */
    private fun heard(out: TrackMap, into: TrackMap, o: Int, i: Int, bars: Int, swap: Int, drop: Boolean, limits: Limits): Double {
        val pace = limits.pace
        val tunes = if (limits.songs) 2.0 else 0.8
        val shape = if (drop) MixShape.TAKEOVER else MixShape.BASS_SWAP
        // il cambio sul drop dura una battuta in più, in cui chi esce sfuma
        val length = if (drop) bars + 1 else bars
        val pivot = (if (drop) bars else swap).toFloat() / length
        val before = o - AROUND
        val loud = DoubleArray(bars + 2 * AROUND)
        val kick = DoubleArray(loud.size)
        var cost = 0.0
        for (k in loud.indices) {
            val bar = k - AROUND
            val a = out.bars.getOrNull(o + bar)
            val b = into.bars.getOrNull(i + ((bar + 0.5) * pace).toInt()).takeIf { bar >= 0 }
            val (gainA, gainB) = when {
                bar < 0 -> 1f to 0f
                bar >= bars -> 0f to 1f
                else -> MixCurve.gains((bar + 0.5f) / length, shape, pivot)
            }
            val lowA = if (bar < swap) gainA.toDouble() else 0.0
            val lowB = if (bar >= swap) gainB.toDouble() else 0.0
            kick[k] = maxOf((a?.kick ?: 0.0) * lowA, (b?.kick ?: 0.0) * lowB)
            val low = maxOf((a?.low ?: 0.0) * lowA, (b?.low ?: 0.0) * lowB)
            val midA = (a?.mid ?: 0.0) * gainA
            val midB = (b?.mid ?: 0.0) * gainB
            val highA = (a?.high ?: 0.0) * gainA
            val highB = (b?.high ?: 0.0) * gainB
            loud[k] = 0.45 * low + 0.35 * sqrt(midA * midA + midB * midB).coerceAtMost(1.1) + 0.2 * sqrt(highA * highA + highB * highB).coerceAtMost(1.1)
            if (bar in 0 until bars) {
                // due melodie piene si pestano, due voci ancora di più
                cost += tunes * ((minOf(midA, midB) - 0.4) / 0.6).coerceIn(0.0, 1.0)
                if (gainA > 0.35 && gainB > 0.35) cost += 3.0 * minOf(a?.vocal ?: 0.0, b?.vocal ?: 0.0)
                // una voce nuova coperta, o quella vecchia abbassata a metà frase
                if (gainB < 0.5) cost += 0.6 * (b?.vocal ?: 0.0)
                if (gainA in 0.05f..0.7f) cost += 0.6 * (a?.vocal ?: 0.0)
                // chi esce ha ancora la sua parte migliore e la si sta togliendo
                cost += 0.4 * ((((a?.density ?: 0.0) - 0.6) / 0.4).coerceIn(0.0, 1.0)) * (1 - gainA)
            }
        }
        val floor = minOf(loud.take(AROUND).average(), loud.takeLast(AROUND).average())
        val beatAround = minOf(kick.take(AROUND).average(), kick.takeLast(AROUND).average())
        for (k in AROUND until AROUND + bars) {
            // buchi di livello: un paio di dB non si notano
            val dip = 20 * log10((floor + 0.02) / (loud[k] + 0.02))
            if (dip > 1.5) cost += 0.25 * (dip - 1.5).coerceAtMost(8.0)
            if (beatAround > TrackMap.KICK_ON && kick[k] < 0.4) cost += 0.7
        }
        // chi resta deve poi reggere da solo
        val opens = opensBreak(into, i + (bars * pace).roundToInt())
        if (!opens && before >= 0 && beatAround <= TrackMap.KICK_ON && loud.takeLast(AROUND).average() < 0.35) cost += 2.0
        return cost
    }

    /** Le parti in parole: da dove si esce, dove si entra, dove passano i bassi. */
    fun explain(out: TrackMap, into: TrackMap, spot: Spot, pace: Double): String {
        fun at(map: TrackMap, bar: Int, start: Boolean): String {
            val part = map.partAt(bar) ?: return ""
            val before = map.partAt(part.from - 1)
            val exact = abs(part.from - bar) <= 1
            if (start && exact && before != null && !map.bars[before.from].hasKick && map.bars[part.from].hasKick) return "quando entra la cassa"
            if (start && exact && before != null && map.bars[before.from].hasKick && !map.bars[part.from].hasKick) return "quando se ne va la cassa"
            val name = when (part.kind) {
                PartKind.INTRO -> "l'intro"
                PartKind.GROOVE -> "il groove"
                PartKind.BUILD -> "la salita"
                PartKind.DROP -> "il drop"
                PartKind.BREAK -> "il break"
                PartKind.OUTRO -> "il finale"
            }
            return if (start && exact && before?.kind != part.kind) "dove comincia $name" else "durante $name"
        }
        if (spot.bars == 0) return "si esce ${at(out, spot.out, true)}, si entra ${at(into, spot.into, true)}"
        val swap = at(into, spot.into + (spot.swap * pace).roundToInt(), true)
        return "${spot.bars} battute: si esce ${at(out, spot.out, true)}, si entra ${at(into, spot.into, true)}" + if (spot.drop) "" else ", bassi $swap"
    }

    private const val AROUND = 4
    internal const val SHORT = 8
    private const val OFF_PHRASE = 3.0
    /** Ogni raddoppio della durata: due brani che stanno bene insieme si lasciano insieme. */
    private const val LENGTH_VALUE = 1.5
    /** 12 e 20 battute solo se servono a far combaciare le parti. */
    private const val ODD_LENGTH = 0.7
    private const val DROP_VALUE = 3.0
    private const val BREAK_VALUE = 5.0
    /** Restare soli a metà di una parte piena, o a break già cominciato. */
    private const val MID_PART = 2.0
    private const val MID_BREAK = 3.5
    private const val CLEAR_CHANGE = 0.4
    /** Lasciare indietro solo le ultime battute di una parte piena. */
    private const val SCRAP = 3
    private const val CUT_SHORT = 2.0
    private const val TAIL_BAR = 0.5
    private const val TOGETHER = 2.5
    /** Con un'intro più corta non c'è il tempo di far entrare il nuovo: meglio arrivare fino al suo break. */
    private const val SHORTEST_DROP = 7
    /** Una coda più lunga è un finale su cui si può mixare. */
    internal const val LONGEST_TAIL = 12
    private const val LN2 = 0.6931471805599453
}

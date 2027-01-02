// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.TrackMap
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixPart
import kotlin.math.ceil

/** Le mappe dei due brani di un passaggio: la fine di chi esce e l'inizio di chi entra. */
internal class Maps(val out: TrackMap, val into: TrackMap) {
    /** I confini della ricerca, in battute. [outEnd] e [inStart] sono i millisecondi in cui c'è ancora o già suono. */
    fun limits(input: PlanInput, outEnd: Long, inStart: Long, pace: Double, longest: Int = 64): MixScout.Limits {
        // senza sapere dove cantano, oltre 32 battute solo se entrambi sono dichiarati «Extended»
        val extended = listOf(input.outgoing, input.incoming).all { it.title.contains("extended", ignoreCase = true) }
        val dj = input.settings.djMode
        // l'ultima battuta vale se si sente almeno per metà e sta dentro il file
        val last = minOf((outEnd - out.startMs) / out.barMs + 0.45, (input.outgoingDurationMs - out.startMs) / out.barMs + 0.02)
            .toInt().coerceIn(0, out.bars.size)
        val half = ceil((input.outgoingDurationMs * 0.5 - out.startMs) / out.barMs).toInt().coerceAtLeast(0)
        // arrivati a passaggio già cominciato: solo quello che c'è ancora da sentire
        val ahead = ceil((input.fromMs - out.startMs) / out.barMs - 0.02).toInt().coerceIn(0, out.bars.size)
        return MixScout.Limits(
            longest = minOf(longest, if (out.vocalsKnown && into.vocalsKnown || extended) 64 else 32),
            outEnd = last,
            // ascolto normale: dei brani si toglie poco, qualunque cosa dicano le parti
            outFrom = maxOf(ahead, if (dj) half else maxOf(half, last - longest - PLAIN_CUT_BARS)),
            intoFrom = ceil((inStart - into.startMs) / into.barMs - 0.25).toInt().coerceIn(0, into.bars.lastIndex),
            mostSkip = if (dj) DJ_SKIP_BARS else PLAIN_SKIP_BARS,
            pace = pace,
            songs = dj && !TransitionPlanner.isDance(input),
            allowDrop = input.settings.djMode,
            droppedBefore = input.lastMove == MixMove.DROP,
        )
    }

    companion object {
        /** In Modalità DJ un'intro vuota si può saltare; nell'ascolto normale al massimo qualche battuta. */
        private const val DJ_SKIP_BARS = 32
        private const val PLAIN_SKIP_BARS = 4
        private const val PLAIN_CUT_BARS = 8

        fun out(input: PlanInput): TrackMap? = input.outgoingSignature?.let { TrackMap.of(it.outro, it.intro, it.vocals, atStart = false) }
        fun into(input: PlanInput): TrackMap? = input.incomingSignature?.let { TrackMap.of(it.intro, it.outro, it.vocals, atStart = true) }
        /** Le parti da mostrare, unendo quelle vicine con lo stesso nome. */
        fun parts(map: TrackMap?): List<MixPart> {
            val out = ArrayList<MixPart>()
            for (part in map?.parts.orEmpty()) {
                val end = map!!.msAt(part.to).toLong()
                val last = out.lastOrNull()
                if (last?.kind == part.kind) out[out.lastIndex] = last.copy(endMs = end) else out += MixPart(map.msAt(part.from).toLong(), end, part.kind)
            }
            return out
        }

        fun of(input: PlanInput): Maps? {
            val out = out(input) ?: return null
            return into(input)?.let { Maps(out, it) }
        }
    }
}

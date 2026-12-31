// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.TrackMap
import com.marco.mlplayer.automix.api.MixMove
import com.marco.mlplayer.automix.api.MixPart
import kotlin.math.ceil

/** Le mappe dei due brani di un passaggio: la fine di chi esce e l'inizio di chi entra. */
internal class Maps(val out: TrackMap, val into: TrackMap) {
    /** I confini della ricerca, in battute. [outEnd] e [inStart] sono i millisecondi in cui c'è ancora o già suono. */
    fun limits(input: PlanInput, outEnd: Long, inStart: Long, pace: Double): MixScout.Limits {
        // senza sapere dove cantano, oltre 32 battute solo se entrambi sono dichiarati «Extended»
        val extended = listOf(input.outgoing, input.incoming).all { it.title.contains("extended", ignoreCase = true) }
        return MixScout.Limits(
            longest = if (out.vocalsKnown && into.vocalsKnown || extended) 64 else 32,
            // l'ultima battuta vale se si sente almeno per metà e sta dentro il file
            outEnd = minOf((outEnd - out.startMs) / out.barMs + 0.45, (input.outgoingDurationMs - out.startMs) / out.barMs + 0.02)
                .toInt().coerceIn(0, out.bars.size),
            outFrom = ceil((input.outgoingDurationMs * 0.5 - out.startMs) / out.barMs).toInt().coerceAtLeast(0),
            intoFrom = ceil((inStart - into.startMs) / into.barMs - 0.25).toInt().coerceIn(0, into.bars.lastIndex),
            pace = pace,
            allowDrop = input.effects,
            droppedBefore = input.lastMove == MixMove.DROP,
        )
    }

    companion object {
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

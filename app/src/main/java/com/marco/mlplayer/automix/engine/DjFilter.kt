// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.BAND_COLUMN_MS
import com.marco.mlplayer.automix.analysis.WindowAnalysis

/** Il filtro «da console» di un deck: dove arriva il taglio quando è tutto chiuso. */
data class DjFilter(val highPass: Boolean, val targetHz: Double, val q: Double, val strong: Boolean) {
    val label: String get() = (if (highPass) "via i bassi" else "via gli alti") + if (strong) ", deciso" else ", leggero"

    companion object {
        /** Livello medio (0..255, circa 16 dB sotto il picco) oltre il quale una banda è «piena». */
        private const val FULL = 170

        /**
         * Brano in uscita: se dominano i bassi e nessuno canta si tolgono i bassi,
         * altrimenti si ovatta. Deciso solo se chi entra riempie la stessa zona.
         */
        fun outgoing(out: AcousticSignature?, inc: AcousticSignature?, plan: MixPlan): DjFilter? {
            val a = levels(out?.outro, plan.cueOutMs, plan.endOutMs) ?: return null
            val b = levels(inc?.intro, plan.cueInMs, plan.incomingTimeFor(plan.endOutMs))
            val sings = out?.hasVocalsBetween(plan.cueOutMs, plan.endOutMs) == true
            val highPass = !sings && a.first >= a.second
            val strong = b != null && (if (highPass) b.first else b.second) >= FULL
            return when {
                highPass -> DjFilter(true, if (strong) 1_800.0 else 500.0, if (strong) 1.3 else 0.8, strong)
                else -> DjFilter(false, if (strong) 700.0 else 2_500.0, if (strong) 1.3 else 0.8, strong)
            }
        }

        /** Il brano che entra parte filtrato solo se i medi dei due brani si accavallano. */
        fun incoming(out: AcousticSignature?, inc: AcousticSignature?, plan: MixPlan): DjFilter? {
            val a = levels(out?.outro, plan.cueOutMs, plan.endOutMs) ?: return null
            val b = levels(inc?.intro, plan.cueInMs, plan.incomingTimeFor(plan.endOutMs)) ?: return null
            if (a.second < FULL || b.second < FULL) return null
            val sings = inc?.hasVocalsBetween(plan.cueInMs, plan.incomingTimeFor(plan.endOutMs)) == true
            return DjFilter(false, if (sings) 1_000.0 else 2_000.0, if (sings) 1.1 else 0.8, sings)
        }

        /** Medie di bassi e medi tra [fromMs] e [toMs]. */
        private fun levels(window: WindowAnalysis?, fromMs: Long, toMs: Long): Pair<Int, Int>? {
            window ?: return null
            val from = ((fromMs - window.startMs) / BAND_COLUMN_MS).toInt().coerceAtLeast(0)
            val to = ((toMs - window.startMs) / BAND_COLUMN_MS).toInt().coerceAtMost(window.bands.size)
            if (to <= from) return null
            val part = window.bands.subList(from, to)
            return part.sumOf { it shr 16 and 255 } / part.size to part.sumOf { it shr 8 and 255 } / part.size
        }
    }
}

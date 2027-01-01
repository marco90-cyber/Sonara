// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.analysis.AcousticSignature
import com.marco.mlplayer.automix.analysis.BAND_COLUMN_MS
import com.marco.mlplayer.automix.analysis.WindowAnalysis

/**
 * La manopola «filtro» di un deck, come sulle console: al centro è spenta,
 * verso un lato è un passa-basso che ovatta, verso l'altro un passa-alto che
 * assottiglia. [highPass] è il lato, [targetHz] dove arriva a fine corsa.
 * Il motore la porta piano dal centro al fine corsa (o al contrario).
 */
data class DjFilter(val highPass: Boolean, val targetHz: Double, val q: Double) {
    val label: String
        get() = (if (highPass) "via i bassi" else "via gli alti") + " fino a ${targetHz.toInt()} Hz"

    companion object {
        /** La salita prima di uno stacco: via i bassi piano piano fino al colpo, ma senza che il volume crolli. */
        val RISER = DjFilter(highPass = true, targetHz = 400.0, q = 1.3)
        /** Prima del drop: la cassa si assottiglia ma si sente ancora, se no resta un buco. */
        val LIFT = DjFilter(highPass = true, targetHz = 85.0, q = 1.0)
        /** Con tonalità lontane: restano solo piatti e aria, niente note. */
        val THIN = DjFilter(highPass = true, targetHz = 2_600.0, q = 1.2)

        /** Bassi, medi e alti medi (0..1) tra [fromMs] e [toMs]; a metà se manca l'analisi. */
        private class Spectrum(val low: Double, val mid: Double, val high: Double)

        private val UNKNOWN = Spectrum(0.5, 0.5, 0.5)

        /**
         * Brano in uscita. Lato: se dominano i bassi e nessuno canta si tolgono i bassi,
         * altrimenti si ovatta. Arrivo: più il brano è pieno in quella zona, più il filtro
         * va lontano (altrimenti non si sente); più il passaggio è corto, più è deciso.
         */
        fun outgoing(out: AcousticSignature?, inc: AcousticSignature?, plan: MixPlan): DjFilter {
            val a = spectrum(out?.outro, plan.cueOutMs, plan.endOutMs)
            val b = spectrum(inc?.intro, plan.cueInMs, plan.incomingTimeFor(plan.endOutMs))
            val sings = out?.hasVocalsBetween(plan.cueOutMs, plan.endOutMs) == true
            val highPass = !sings && a.low >= a.mid
            val own = if (highPass) a.low else a.high
            val clash = if (highPass) b.low else b.mid
            return build(highPass, own, clash, plan.overlapMs)
        }

        /**
         * Brano in entrata: parte dal lato opposto a quello di chi esce (uno tiene i
         * bassi, l'altro gli alti) e si apre fino al centro.
         */
        fun incoming(out: DjFilter, inc: AcousticSignature?, plan: MixPlan): DjFilter {
            val b = spectrum(inc?.intro, plan.cueInMs, plan.incomingTimeFor(plan.endOutMs))
            val highPass = !out.highPass
            return build(highPass, if (highPass) b.low else b.high, 0.5, plan.overlapMs)
        }

        private fun build(highPass: Boolean, own: Double, clash: Double, overlapMs: Long): DjFilter {
            val depth = (0.55 * own + 0.45 * clash).coerceIn(0.0, 1.0)
            val short = overlapMs < SHORT_MS
            // risonanza alta: è quella che fa il tipico «fischio» del filtro da console
            val q = if (short) 3.2 else 2.4
            // passa-alto: da 600 a 3000 Hz; passa-basso: da 2500 a 300 Hz
            val hz = if (highPass) 600.0 + 2_400.0 * depth else 2_500.0 - 2_200.0 * depth
            return DjFilter(highPass, if (short) if (highPass) hz * 1.2 else hz * 0.8 else hz, q)
        }

        private fun spectrum(window: WindowAnalysis?, fromMs: Long, toMs: Long): Spectrum {
            window ?: return UNKNOWN
            val from = ((fromMs - window.startMs) / BAND_COLUMN_MS).toInt().coerceAtLeast(0)
            val to = ((toMs - window.startMs) / BAND_COLUMN_MS).toInt().coerceAtMost(window.bands.size)
            if (to <= from) return UNKNOWN
            val part = window.bands.subList(from, to)
            fun mean(shift: Int) = part.sumOf { it shr shift and 255 } / part.size / 255.0
            return Spectrum(mean(16), mean(8), mean(0))
        }

        private const val SHORT_MS = 8_000L
    }
}

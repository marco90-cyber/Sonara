// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Tiene il brano in entrata a tempo con quello in uscita. Qui stanno solo le decisioni (salto, velocità, quando
 * farlo sentire), senza lettori, così si provano con una simulazione.
 *
 * Il brano in entrata resta muto finché non è a tempo: i salti che servono ad agganciarlo non si sentono. Da
 * quando si sente niente più salti, solo piccoli ritocchi di velocità verso il battito più vicino.
 */
class BeatSync(
    /** Durata di un battito del brano in entrata, nel suo tempo. */
    private val beatMs: Double,
    private val ratio: Double,
    private val overlapMs: Double,
    /** Quanto ci mette un salto a farsi sentire: si impara e vale anche per i passaggi dopo. */
    private var seekLatencyMs: Double = DEFAULT_SEEK_LATENCY_MS,
) {
    /** [seekByMs]: di quanto spostare il brano in entrata (null = nessun salto). [speed]: la velocità da usare. */
    class Step(val seekByMs: Double?, val speed: Double)

    var seeks = 0; private set
    var errorMs = 0.0; private set
    val learnedLatencyMs: Double get() = seekLatencyMs
    var open = false; private set

    private var samples = 0
    private var beatShift = 0.0
    private var seekAt = 0L
    private var awaiting = false
    private var measuring = false
    private var openedAt = 0L

    /** Pausa, buffer: le misure ricominciano. */
    fun reset() { samples = 0 }

    /**
     * Un giro. [rawErrorMs] = posizione del brano in entrata meno quella giusta (positivo = avanti);
     * [playing] = entrambi i brani stanno davvero suonando.
     */
    fun step(nowMs: Long, rawErrorMs: Double, playing: Boolean, progress: Float): Step {
        val steady = Step(null, ratio)
        if (!open && progress * overlapMs > muteLimitMs) openNow(nowMs)
        if (!playing) { samples = 0; return steady }
        if (awaiting) {
            if (nowMs - seekAt < SETTLE_MS) { samples = 0; return steady }
            awaiting = false
            samples = 0
        }
        // da quando si sente conta il battito più vicino: recuperare battiti interi si noterebbe di più
        if (open && abs(rawErrorMs - beatShift) > beatMs * 0.55) {
            beatShift = ((rawErrorMs / beatMs).roundToInt()) * beatMs
            samples = 0
        }
        val error = rawErrorMs - beatShift
        errorMs = if (samples == 0) error else errorMs * 0.7 + error * 0.3
        if (++samples < MIN_SAMPLES) return steady
        if (measuring) {
            // l'altro brano è andato avanti mentre questo si riempiva: il ritardo rimasto è l'errore della stima
            measuring = false
            seekLatencyMs = (seekLatencyMs - errorMs / ratio).coerceIn(0.0, MAX_SEEK_LATENCY_MS)
        }
        if (!open) {
            if (abs(errorMs) <= LOCKED_MS || seeks >= MAX_SEEKS) openNow(nowMs)
            else {
                seeks++
                samples = 0
                measuring = true
                awaiting = true
                seekAt = nowMs
                return Step(-errorMs + seekLatencyMs * ratio, ratio)
            }
        }
        val nudge = if (abs(errorMs) < DEADBAND_MS) 0.0 else (-errorMs / HORIZON_MS).coerceIn(-MAX_NUDGE, MAX_NUDGE)
        return Step(null, ratio * (1.0 + nudge))
    }

    /** Volume del brano in entrata per il sync: 0 finché non è a tempo, poi sale in [OPEN_MS]. */
    fun audible(nowMs: Long): Float = if (!open) 0f else ((nowMs - openedAt) / OPEN_MS).toFloat().coerceIn(0f, 1f)

    /** Quanto può restare muto al massimo: 6 secondi, meno nei passaggi corti. */
    private val muteLimitMs = minOf(6_000.0, overlapMs * 0.25)

    private fun openNow(nowMs: Long) {
        open = true
        openedAt = nowMs
        measuring = false
    }

    companion object {
        const val DEFAULT_SEEK_LATENCY_MS = 300.0
        private const val MAX_SEEK_LATENCY_MS = 1_500.0
        private const val SETTLE_MS = 900L
        private const val MIN_SAMPLES = 8
        private const val LOCKED_MS = 20.0
        private const val MAX_SEEKS = 6
        private const val DEADBAND_MS = 2.5
        private const val HORIZON_MS = 900.0
        private const val MAX_NUDGE = 0.03
        private const val OPEN_MS = 500.0

        /**
         * Correzione dalle casse sentite dal vivo, che toglie i pochi millesimi tra analisi e riproduzione. Se le
         * casse risultano lontane dalla griglia sono note di basso o colpi sincopati: null, si segue la griglia.
         */
        fun kickCorrection(inOffset: Double?, outOffset: Double?, inBeatMs: Double, outBeatMs: Double, ratio: Double): Double? {
            if (inOffset == null || outOffset == null) return null
            if (abs(inOffset) > inBeatMs / 8 || abs(outOffset) > outBeatMs / 8) return null
            return inOffset - outOffset * ratio
        }
    }
}

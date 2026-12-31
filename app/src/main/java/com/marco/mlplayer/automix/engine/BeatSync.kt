// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Tiene il brano in entrata a tempo con quello in uscita. Qui stanno solo le decisioni (salto, velocità, quando
 * farlo sentire), senza lettori, così si provano con una simulazione.
 *
 * Il brano in entrata resta muto finché non è a tempo. Da muto si può correre: la velocità cambia fino al 15% e si
 * salta solo se è molto lontano (un salto riapre l'uscita audio, dura mezzo secondo e non è mai preciso). Da quando
 * si sente, solo ritocchi piccoli e lenti verso il battito più vicino.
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
    /** Da quando suona senza interruzioni, e da quando è a tempo. */
    private var playingSince = 0L
    private var lockedSince = 0L

    /** Pausa, buffer: le misure ricominciano. */
    fun reset() { samples = 0; lockedSince = 0L }

    /**
     * Un giro. [rawErrorMs] = posizione del brano in entrata meno quella giusta (positivo = avanti); [playing] = entrambi
     * stanno davvero suonando; [kicksKnown] = nell'errore ci sono già le casse sentite dal vivo.
     */
    fun step(nowMs: Long, rawErrorMs: Double, playing: Boolean, progress: Float, kicksKnown: Boolean): Step {
        if (!open && progress * overlapMs > muteLimitMs) openNow(nowMs)
        if (!playing) { reset(); playingSince = 0L; return Step(null, ratio) }
        if (awaiting) {
            if (nowMs - seekAt < SETTLE_MS) { reset(); playingSince = 0L; return Step(null, ratio) }
            awaiting = false
        }
        if (playingSince == 0L) playingSince = nowMs
        // da quando si sente conta il battito più vicino: recuperare battiti interi si noterebbe di più
        if (open && abs(rawErrorMs - beatShift) > beatMs * 0.55) {
            beatShift = ((rawErrorMs / beatMs).roundToInt()) * beatMs
            samples = 0
        }
        val error = rawErrorMs - beatShift
        // un cambio netto (le casse appena misurate) vale subito; il resto è rumore dell'orologio dell'uscita audio
        if (samples > 0 && abs(error - errorMs) > STEP_CHANGE_MS) samples = 0
        val weight = maxOf(if (open) OPEN_WEIGHT else MUTE_WEIGHT, 1.0 / (samples + 1))
        errorMs += (error - errorMs) * weight
        if (++samples < MIN_SAMPLES) return Step(null, ratio)
        if (measuring) {
            // l'altro brano è andato avanti mentre questo si riempiva: il ritardo rimasto è l'errore della stima
            measuring = false
            seekLatencyMs = (seekLatencyMs - errorMs / ratio).coerceIn(0.0, MAX_SEEK_LATENCY_MS)
        }
        return if (open) follow() else catchUp(nowMs, kicksKnown)
    }

    private fun catchUp(nowMs: Long, kicksKnown: Boolean): Step {
        if (abs(errorMs) > SEEK_MS && seeks < MAX_SEEKS) {
            seeks++
            reset()
            measuring = true
            awaiting = true
            seekAt = nowMs
            return Step(-errorMs + seekLatencyMs * ratio, ratio)
        }
        if (abs(errorMs) <= LOCKED_MS) {
            if (lockedSince == 0L) lockedSince = nowMs
            if (nowMs - lockedSince >= LOCKED_FOR_MS && (kicksKnown || nowMs - playingSince >= KICK_WAIT_MS)) openNow(nowMs)
        } else lockedSince = 0L
        val rush = if (abs(errorMs) < MUTE_DEADBAND_MS) 0.0 else (-errorMs / MUTE_HORIZON_MS).coerceIn(-MAX_RUSH, MAX_RUSH)
        return Step(null, ratio * (1.0 + rush))
    }

    private fun follow(): Step {
        val off = abs(errorMs)
        if (off < DEADBAND_MS) return Step(null, ratio)
        val most = if (off > FAR_MS) MAX_NUDGE_FAR else MAX_NUDGE
        return Step(null, ratio * (1.0 + (-errorMs / HORIZON_MS).coerceIn(-most, most)))
    }

    /** Volume del brano in entrata per il sync: 0 finché non è a tempo, poi sale in [OPEN_MS]. */
    fun audible(nowMs: Long): Float = if (!open) 0f else ((nowMs - openedAt) / OPEN_MS).toFloat().coerceIn(0f, 1f)

    /** Quanto può restare muto al massimo: 10 secondi, meno nei passaggi corti. */
    private val muteLimitMs = minOf(10_000.0, overlapMs * 0.25)

    private fun openNow(nowMs: Long) {
        open = true
        openedAt = nowMs
        measuring = false
    }

    companion object {
        const val DEFAULT_SEEK_LATENCY_MS = 490.0
        private const val MAX_SEEK_LATENCY_MS = 1_500.0
        private const val SETTLE_MS = 900L
        private const val MIN_SAMPLES = 8
        private const val SEEK_MS = 300.0
        private const val MAX_SEEKS = 4
        private const val LOCKED_MS = 10.0
        private const val LOCKED_FOR_MS = 300L
        private const val KICK_WAIT_MS = 5_000L
        private const val STEP_CHANGE_MS = 40.0
        private const val MUTE_WEIGHT = 0.1
        private const val MUTE_DEADBAND_MS = 3.0
        private const val MUTE_HORIZON_MS = 700.0
        private const val MAX_RUSH = 0.15
        /** Da quando si sente: media di circa un secondo, così la velocità non trema dietro al rumore. */
        private const val OPEN_WEIGHT = 0.02
        private const val DEADBAND_MS = 5.0
        private const val HORIZON_MS = 2_500.0
        private const val MAX_NUDGE = 0.01
        private const val FAR_MS = 30.0
        private const val MAX_NUDGE_FAR = 0.03
        private const val OPEN_MS = 500.0

        /** Oltre questa parte di battito non si capisce più se una cassa è in anticipo o in ritardo. */
        private const val MAX_KICK_BEATS = 0.35

        /**
         * Quanto sono lontane tra loro le casse dei due brani quando le griglie coincidono. È quello che si sente
         * davvero: tra analisi e riproduzione ogni formato sposta l'audio in modo diverso, anche di 70 ms. Vicino a
         * mezzo battito invece sono quasi sempre note di basso in levare: null, si segue la griglia.
         */
        fun kickCorrection(inOffset: Double?, outOffset: Double?, inBeatMs: Double, ratio: Double): Double? {
            if (inOffset == null || outOffset == null) return null
            val apart = KickTiming.wrap(inOffset - outOffset * ratio, inBeatMs)
            return apart.takeIf { abs(it) <= inBeatMs * MAX_KICK_BEATS }
        }
    }
}

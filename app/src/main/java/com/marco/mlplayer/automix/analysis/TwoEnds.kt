// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.analysis

import com.marco.mlplayer.automix.analysis.TrackAnalyzer.Reading
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Mette d'accordo inizio e fine dello stesso brano. Di solito hanno lo stesso tempo, e nella musica fatta al computer
 * la griglia è una sola dall'inizio alla fine: contando i battiti in mezzo si scopre se uno dei due capi è mezzo
 * battito fuori o parte dal battito sbagliato della battuta, senza leggere il resto del brano.
 */
internal object TwoEnds {
    class Result(val intro: Reading?, val outro: Reading?, val note: String?)

    fun reconcile(intro: Reading?, outro: Reading?): Result {
        if (intro == null || outro == null) return Result(intro, outro, null)
        val notes = ArrayList<String>()
        var a = sameTempo(intro, outro, "inizio", notes)
        var b = sameTempo(outro, a, "fine", notes)
        val beats = beatsBetween(a.grid, b.grid)
        if (beats != null) {
            val quarters = (beats * 4).roundToLong()
            val off = quarters.mod(4)
            if (off != 0 && abs(beats - quarters / 4.0) <= NEAR) {
                // almeno uno dei due è su un piatto invece che sulla cassa: lo spostamento che convince di più entrambi
                val move = (0 until 4).maxBy { a.sides[it] * a.weight() + b.sides[(it - off).mod(4)] * b.weight() }
                a = a.shifted(move)
                b = b.shifted(move - off)
                notes += "battito: ${if (move == 0) "come all'inizio" else if (move == off) "come alla fine" else "spostato a entrambi"}"
            }
            val whole = beatsBetween(a.grid, b.grid)
            val apart = whole?.let { it - it.roundToLong() }
            if (whole != null && apart != null && abs(apart) <= NEAR) {
                val off = whole.roundToLong().mod(BAR)
                if (off != 0 && !(a.barSure() && b.barSure())) {
                    // il primo battito di [b] è [off] battiti dopo una battuta di [a]: si sommano gli indizi dei due capi
                    val best = (0 until BAR).maxBy { slot -> a.bars[slot] * a.weight() + b.bars[(slot - off).mod(BAR)] * b.weight() }
                    a = a.turned(best)
                    b = b.turned(best - off)
                    notes += "battuta: ${if (best == 0) "come all'inizio" else if (best == off) "come alla fine" else "spostata a entrambi"}"
                }
            }
        }
        return Result(a, b, notes.joinToString(", ").ifEmpty { null })
    }

    /** Se l'altro capo è molto più sicuro e dice un altro tempo (105 invece di 131), si rilegge col suo. */
    private fun sameTempo(mine: Reading, other: Reading, name: String, notes: MutableList<String>): Reading {
        val sure = other.grid?.takeIf { it.confidence >= 0.85f } ?: return mine
        val own = mine.grid
        val confidence = own?.confidence ?: 0f
        if (confidence >= sure.confidence) return mine
        if (own != null && confidence >= 0.6f && abs(own.bpm / sure.bpm - 1f) < 0.03f) return mine
        val again = mine.at(sure.bpm.toDouble())
        val now = again.grid?.confidence ?: 0f
        if (now < 0.6f || now < confidence - 0.1f) return mine
        notes += "$name: ${own?.bpm ?: 0f} BPM corretti in ${again.grid?.bpm}"
        return again
    }

    /** Quanti battiti ci sono tra le due griglie, o null se il tempo non è costante o il conto non è affidabile. */
    private fun beatsBetween(a: BeatGrid?, b: BeatGrid?): Double? {
        if (a == null || b == null || a.confidence < 0.6f || b.confidence < 0.6f) return null
        if (abs(a.bpm / b.bpm - 1f) > 0.0005f) return null
        val bpm = (a.bpm.toDouble() + b.bpm) / 2
        // quasi tutta la musica fatta al computer ha un tempo tondo: usarlo evita di sbagliare il conto su un brano lungo
        val round = Math.round(bpm * 2) / 2.0
        val beat = 60_000.0 / if (abs(bpm / round - 1) < 0.00025) round else bpm
        return ((b.downbeatMs - a.downbeatMs) / beat).takeIf { abs(it) <= MOST_BEATS }
    }

    private fun Reading.weight(): Double = (grid?.confidence ?: 0f).toDouble()
    private fun Reading.barSure(): Boolean = (grid?.barConfidence ?: 0f) >= 0.5f

    private const val BAR = 4
    private const val NEAR = 0.11
    /** Oltre, l'errore sul tempo (circa 0,01%) può valere un quarto di battito. */
    private const val MOST_BEATS = 1_500.0
}

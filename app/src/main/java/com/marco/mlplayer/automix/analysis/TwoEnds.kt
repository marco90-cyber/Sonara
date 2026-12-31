// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.analysis

import com.marco.mlplayer.automix.analysis.TrackAnalyzer.Reading
import kotlin.math.abs
import kotlin.math.floor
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
            val part = beats - floor(beats)
            if (abs(part - 0.5) <= NEAR) {
                // uno dei due è sul levare: resta quello più sicuro
                val moveIntro = a.side * a.weight() < b.side * b.weight()
                if (moveIntro) a = a.otherSide() else b = b.otherSide()
                notes += "${if (moveIntro) "inizio" else "fine"}: spostato di mezzo battito"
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
        val beat = 2.0 / (1.0 / a.beatMs + 1.0 / b.beatMs)
        return ((b.downbeatMs - a.downbeatMs) / beat).takeIf { abs(it) <= MOST_BEATS }
    }

    private fun Reading.weight(): Double = (grid?.confidence ?: 0f).toDouble()
    private fun Reading.barSure(): Boolean = (grid?.barConfidence ?: 0f) >= 0.5f

    private const val BAR = 4
    private const val NEAR = 0.15
    /** Oltre, l'errore sul tempo (circa 0,01%) può valere un quarto di battito. */
    private const val MOST_BEATS = 1_500.0
}

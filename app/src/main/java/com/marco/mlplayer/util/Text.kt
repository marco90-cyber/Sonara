package com.marco.mlplayer.util

import java.text.Normalizer

private val MARKS = Regex("\\p{M}+")

/** Minuscolo e senza accenti, per confrontare titoli, artisti e paesi («Måneskin» = «maneskin»). */
fun String.foldAccents(): String {
    val low = lowercase()
    // quasi tutti i testi sono già ASCII: niente normalizzazione Unicode quando non serve
    if (low.all { it.code < 128 }) return low
    return Normalizer.normalize(low, Normalizer.Form.NFD).replace(MARKS, "")
}

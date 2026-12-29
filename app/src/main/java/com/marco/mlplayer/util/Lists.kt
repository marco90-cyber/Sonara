package com.marco.mlplayer.util

/** Un elemento per volta da ogni elenco, a turno. */
fun <T> interleave(lists: List<List<T>>): List<T> {
    val out = ArrayList<T>(lists.sumOf { it.size })
    for (i in 0 until (lists.maxOfOrNull { it.size } ?: 0)) {
        for (l in lists) if (i < l.size) out.add(l[i])
    }
    return out
}

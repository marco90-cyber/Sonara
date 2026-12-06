package com.marco.mlplayer.yt

/**
 * Filtro «nascondi i brani lunghi»: i brani oltre la durata scelta nelle impostazioni spariscono da ricerche,
 * Home, radio e elenchi. È solo visivo: i dati salvati (preferiti, playlist) non vengono toccati.
 * I brani di cui non si conosce la durata non vengono mai nascosti.
 */
object TrackFilter {
    /** Minuti massimi (0 = nessun limite). Letto al volo dalle impostazioni. */
    @Volatile var minutes: () -> Int = { 0 }

    fun hides(durationSec: Long, limitMin: Int = minutes()): Boolean =
        limitMin > 0 && durationSec > 0 && durationSec > limitMin * 60L

    fun limit(items: List<Yt.Item>, limitMin: Int = minutes()): List<Yt.Item> =
        if (limitMin <= 0) items else items.filterNot { hides(it.durationSec, limitMin) }
}

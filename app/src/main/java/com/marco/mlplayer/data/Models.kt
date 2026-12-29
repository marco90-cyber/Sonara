package com.marco.mlplayer.data

data class Track(
    val id: String,
    val uri: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    /** Estensione del file scaricato (vuota per i brani in streaming). */
    val ext: String = "",
    /** Miniatura online (brani YouTube Music); vuota per i file locali. */
    val coverUrl: String = "",
)

package com.marco.mlplayer.yt

/** Esporta una playlist come elenco .m3u8 (si apre in altri lettori e app). */
object PlaylistExport {
    /** Nome del file: solo caratteri sicuri, con l'estensione .m3u8. */
    fun fileName(playlist: String): String = YtDownloads.safeName(playlist).ifBlank { "playlist" } + ".m3u8"

    /** Testo .m3u8: una riga con durata e titolo, poi il link del brano su YouTube Music. */
    fun m3u8(playlist: String, items: List<Yt.Item>): String = buildString {
        append("#EXTM3U\n")
        append("#PLAYLIST:").append(playlist.replace('\n', ' ')).append('\n')
        for (i in items) {
            val label = if (i.artist.isBlank()) i.title else "${i.artist} - ${i.title}"
            append("#EXTINF:").append(i.durationSec.coerceAtLeast(0)).append(',').append(label.replace('\n', ' ')).append('\n')
            append("https://music.youtube.com/watch?v=").append(i.videoId).append('\n')
        }
    }
}

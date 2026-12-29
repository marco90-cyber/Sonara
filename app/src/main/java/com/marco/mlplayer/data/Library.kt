package com.marco.mlplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.marco.mlplayer.util.shrinkToJpeg
import java.io.File

/** Copertine salvate per i singoli brani. */
class Library(context: Context) {

    /** Cambia a ogni copertina salvata. */
    var revision by mutableIntStateOf(0)
        private set

    private val coversDir = File(context.filesDir, "covers")

    /** Copertina propria del brano, se c'è. */
    fun trackCoverFile(t: Track): File? {
        // brano a cui è stata tolta la copertina in una versione precedente
        if (File(coversDir, "t_${t.id}.none").exists()) return null
        return File(coversDir, "t_${t.id}.jpg").takeIf { it.exists() }
    }

    /** Copertina di un solo brano (scelta dalla pagina Copertina del brano). */
    fun setTrackCover(t: Track, bytes: ByteArray) {
        File(coversDir, "t_${t.id}.none").delete()
        saveCover("t_${t.id}", bytes)
        revision++
    }

    private fun saveCover(key: String, bytes: ByteArray) {
        val jpeg = shrinkToJpeg(bytes, MAX_COVER, 88) ?: return
        coversDir.mkdirs()
        val tmp = File(coversDir, "$key.tmp")
        tmp.writeBytes(jpeg)
        tmp.renameTo(File(coversDir, "$key.jpg"))
    }

    private companion object {
        const val MAX_COVER = 640
    }
}

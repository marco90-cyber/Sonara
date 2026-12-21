package com.marco.mlplayer.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.ByteArrayOutputStream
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
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_COVER && bounds.outHeight / (sample * 2) >= MAX_COVER) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return
        val scaled = if (bmp.width > MAX_COVER || bmp.height > MAX_COVER) {
            val ratio = MAX_COVER.toFloat() / maxOf(bmp.width, bmp.height)
            Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
        } else bmp
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
        coversDir.mkdirs()
        val tmp = File(coversDir, "$key.tmp")
        tmp.writeBytes(out.toByteArray())
        tmp.renameTo(File(coversDir, "$key.jpg"))
    }

    private companion object {
        const val MAX_COVER = 640
    }
}

package com.marco.mlplayer.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.marco.mlplayer.util.decodeSampled
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Caricamento copertine dalla cache su disco, con cache in memoria. */
object Covers {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    // la data di modifica nella chiave: una copertina cambiata non resta vecchia in memoria
    private fun keyOf(file: File, maxPx: Int) = "${file.path}@${file.lastModified()}@$maxPx"

    fun cached(file: File, maxPx: Int): Bitmap? = cache.get(keyOf(file, maxPx))

    fun load(file: File, maxPx: Int): Bitmap? {
        val key = keyOf(file, maxPx)
        cache.get(key)?.let { return it }
        return try {
            decodeSampled(maxPx) { BitmapFactory.decodeFile(file.path, it) }?.also { cache.put(key, it) }
        } catch (_: Throwable) {
            null
        }
    }
}

/** Restituisce la copertina (o null se non presente) senza bloccare la UI. */
@Composable
fun rememberCover(file: File?, maxPx: Int): ImageBitmap? {
    val initial = if (file != null) Covers.cached(file, maxPx)?.asImageBitmap() else null
    val state = produceState<ImageBitmap?>(initialValue = initial, file?.path, file?.lastModified(), maxPx) {
        value = if (file == null) {
            null
        } else {
            withContext(Dispatchers.IO) { Covers.load(file, maxPx)?.asImageBitmap() }
        }
    }
    return state.value
}

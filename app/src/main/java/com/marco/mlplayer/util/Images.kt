package com.marco.mlplayer.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/** Decodifica un'immagine già ridotta (a potenze di 2) verso [maxPx]; null se non è leggibile. [decode] riceve le opzioni da usare. */
fun decodeSampled(maxPx: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxPx && bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
    return decode(BitmapFactory.Options().apply { inSampleSize = sample })
}

/** L'immagine come JPEG con il lato lungo al massimo di [maxPx]; null se non è valida. */
fun shrinkToJpeg(bytes: ByteArray, maxPx: Int, quality: Int): ByteArray? {
    val bmp = decodeSampled(maxPx) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) } ?: return null
    val ratio = maxPx.toFloat() / maxOf(bmp.width, bmp.height)
    val scaled = if (ratio >= 1f) bmp else Bitmap.createScaledBitmap(
        bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true,
    )
    return ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
}

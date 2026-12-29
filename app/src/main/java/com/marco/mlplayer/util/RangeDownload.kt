package com.marco.mlplayer.util

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import okhttp3.OkHttpClient
import okhttp3.Request

/** Scarica un flusso audio a blocchi (YouTube rallenta le richieste intere), riprendendo dal punto giusto se la rete cade. */
object RangeDownload {
    private const val BLOCK = 4L * 1024 * 1024
    private const val MAX_TRIES = 4

    private class HttpError(val code: Int) : IOException("HTTP $code") {
        /** Errore che non passa riprovando (indirizzo scaduto o vietato). */
        val permanent get() = code in 400..499 && code != 429
    }

    /**
     * Scrive in [out] il contenuto di [url] e restituisce quanti byte erano.
     * [check] viene chiamato di continuo: per fermare il download lancia un'eccezione che non sia un [IOException].
     * [onPercent] riceve 0..99, solo quando il valore cambia.
     */
    fun run(client: OkHttpClient, url: String, out: OutputStream, check: () -> Unit, onPercent: (Int) -> Unit): Long {
        var pos = 0L
        var total = -1L
        var percent = -1
        var tries = 0
        val buf = ByteArray(64 * 1024)
        while (total < 0 || pos < total) {
            check()
            val blockStart = pos
            try {
                val req = Request.Builder().url(url)
                    .header("Range", "bytes=$pos-${pos + BLOCK - 1}")
                    .header("User-Agent", Net.BROWSER_UA)
                    .build()
                client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw HttpError(r.code)
                    val body = r.body ?: throw IOException("Risposta vuota")
                    if (total < 0) {
                        total = r.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                            ?: body.contentLength().takeIf { it > 0 }
                            ?: throw IOException("Dimensione sconosciuta")
                    }
                    pos = copy(body.byteStream(), out, buf, pos, check) { p ->
                        pos = p
                        val now = (p * 100 / total).toInt().coerceIn(0, 99)
                        if (now != percent) { percent = now; onPercent(now) }
                    }
                }
                if (pos == blockStart) throw IOException("Flusso interrotto")
                tries = 0
            } catch (e: IOException) {
                if ((e as? HttpError)?.permanent == true || ++tries >= MAX_TRIES) throw e
                AppLog.w("Rete", "Blocco audio interrotto, riprovo ($tries)", e)
                Thread.sleep(1_500L * tries)
            }
        }
        return pos
    }

    private fun copy(input: InputStream, out: OutputStream, buf: ByteArray, from: Long, check: () -> Unit, onPos: (Long) -> Unit): Long {
        var pos = from
        while (true) {
            check()
            val n = input.read(buf)
            if (n < 0) return pos
            // memoria piena o file sparito: non è un problema di rete, riprovare rovinerebbe il file
            try { out.write(buf, 0, n) } catch (e: IOException) { throw IllegalStateException("Scrittura del file non riuscita", e) }
            pos += n
            onPos(pos)
        }
    }
}

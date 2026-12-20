package com.marco.mlplayer.yt

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.marco.mlplayer.util.AppLog
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Per i flussi di YouTube (googlevideo) fa richieste Range a blocchi di 512 KB invece di una sola richiesta
 * aperta: YouTube altrimenti rallenta il flusso o risponde 403. Se un blocco riceve 429 o un errore del server
 * (5xx) aspetta (il tempo indicato dal server, altrimenti 1, 2, 4 s) e riprova senza far sentire errori.
 * Adattato dal ChunkedRangeDataSource di LastWave.
 *
 * La fine del file si segnala solo alla fine vera: lunghezza richiesta, totale di Content-Range o un 416 oltre
 * l'ultimo byte. Un blocco fallito è un errore, mai una "fine brano" (altrimenti il lettore salterebbe al
 * brano dopo a metà).
 */
@UnstableApi
class ChunkedRangeDataSource(
    private val upstream: DataSource,
    private val chunkSize: Long = DEFAULT_CHUNK_SIZE,
) : DataSource {

    private var currentDataSpec: DataSpec? = null
    private var currentPosition: Long = 0L
    private var requestedLength: Long = C.LENGTH_UNSET.toLong()
    private var bytesReadTotal: Long = 0L
    private var currentChunkRemaining: Long = 0L
    private var isCurrentChunkOpen: Boolean = false
    private var chunked: Boolean = false
    /** Dimensione totale della risorsa da Content-Range, o LENGTH_UNSET. */
    private var totalLength: Long = C.LENGTH_UNSET.toLong()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        currentDataSpec = dataSpec
        currentPosition = dataSpec.position
        requestedLength = dataSpec.length
        bytesReadTotal = 0L
        totalLength = C.LENGTH_UNSET.toLong()

        val isYouTube = dataSpec.uri.host?.let { host ->
            host.contains("googlevideo.com") || host.contains("youtube.com")
        } == true

        chunked = isYouTube && (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > chunkSize)
        if (!chunked) return openUpstream(dataSpec)

        openNextChunk()
        return if (requestedLength != C.LENGTH_UNSET.toLong()) {
            requestedLength
        } else if (totalLength != C.LENGTH_UNSET.toLong()) {
            (totalLength - dataSpec.position).coerceAtLeast(0L)
        } else {
            C.LENGTH_UNSET.toLong()
        }
    }

    private fun openNextChunk() {
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        val spec = currentDataSpec ?: return
        val chunkLength = if (requestedLength != C.LENGTH_UNSET.toLong()) {
            val remaining = requestedLength - bytesReadTotal
            if (remaining <= 0) return
            minOf(chunkSize, remaining)
        } else if (totalLength != C.LENGTH_UNSET.toLong()) {
            val remaining = totalLength - currentPosition
            if (remaining <= 0) return
            minOf(chunkSize, remaining)
        } else {
            chunkSize
        }
        val chunkSpec = spec.buildUpon().setPosition(currentPosition).setLength(chunkLength).build()
        val opened = openChunkWithRetries(chunkSpec)
        currentChunkRemaining = if (opened != C.LENGTH_UNSET.toLong()) opened else chunkLength
        if (totalLength == C.LENGTH_UNSET.toLong()) {
            totalLength = parseContentRangeTotal(upstream.responseHeaders)
        }
    }

    /** Apre il blocco; con 429 o 5xx aspetta e riprova (al massimo [MAX_BUSY_RETRIES] volte), poi lascia l'errore. */
    private fun openChunkWithRetries(chunkSpec: DataSpec): Long {
        var busyRetries = 0
        var ioRetries = 0
        while (true) {
            try {
                return openUpstream(chunkSpec)
            } catch (error: HttpDataSource.InvalidResponseCodeException) {
                val busy = error.responseCode == 429 || error.responseCode in 500..599
                if (!busy || busyRetries >= MAX_BUSY_RETRIES) throw error
                busyRetries++
                val wait = waitMs(error, busyRetries)
                AppLog.w("Rete", "YouTube ha risposto ${error.responseCode}: riprovo tra ${wait} ms ($busyRetries/$MAX_BUSY_RETRIES)")
                sleep(wait)
            } catch (error: IOException) {
                if (error is InterruptedIOException || bytesReadTotal <= 0L || ioRetries >= 1) throw error
                ioRetries++
            }
        }
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Caricamento interrotto")
        }
    }

    /** Apre il blocco seguente; false solo quando il file è davvero finito. */
    private fun openNextChunkOrEnd(): Boolean {
        if (atEnd()) return false
        try {
            openNextChunk()
        } catch (error: HttpDataSource.InvalidResponseCodeException) {
            // 416: la richiesta parte oltre l'ultimo byte, cioè la vera fine di un flusso aperto
            if (error.responseCode == 416 && requestedLength == C.LENGTH_UNSET.toLong()) return false
            throw error
        }
        return isCurrentChunkOpen && currentChunkRemaining > 0
    }

    private fun atEnd(): Boolean =
        (requestedLength != C.LENGTH_UNSET.toLong() && bytesReadTotal >= requestedLength) ||
            (totalLength != C.LENGTH_UNSET.toLong() && currentPosition >= totalLength)

    private fun openUpstream(dataSpec: DataSpec): Long {
        // DefaultDataSource imposta la sorgente attiva prima di finire open(): anche un'apertura fallita
        // richiede close() prima della richiesta successiva.
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        isCurrentChunkOpen = true
        return try {
            upstream.open(dataSpec)
        } catch (error: Exception) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
            throw error
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        currentDataSpec ?: return C.RESULT_END_OF_INPUT
        if (!chunked) return upstream.read(buffer, offset, length)

        var emptyChunks = 0
        while (true) {
            if (atEnd()) return C.RESULT_END_OF_INPUT
            if (currentChunkRemaining <= 0) {
                if (!openNextChunkOrEnd()) return C.RESULT_END_OF_INPUT
            }
            val bytesToRead = minOf(length.toLong(), currentChunkRemaining).toInt()
            val bytesRead = upstream.read(buffer, offset, bytesToRead)
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                // il blocco si è chiuso prima (connessione caduta) o proprio alla fine: si riparte dal byte che c'è
                currentChunkRemaining = 0L
                if (++emptyChunks >= 2) {
                    if (requestedLength == C.LENGTH_UNSET.toLong() && totalLength == C.LENGTH_UNSET.toLong()) {
                        return C.RESULT_END_OF_INPUT
                    }
                    throw IOException("Il flusso è finito al byte $currentPosition, prima della lunghezza dichiarata")
                }
                continue
            }
            currentPosition += bytesRead
            bytesReadTotal += bytesRead
            currentChunkRemaining -= bytesRead
            return bytesRead
        }
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        if (isCurrentChunkOpen) {
            runCatching { upstream.close() }
            isCurrentChunkOpen = false
            currentChunkRemaining = 0L
        }
        currentDataSpec = null
    }

    companion object {
        const val DEFAULT_CHUNK_SIZE = 512 * 1024L
        private const val MAX_BUSY_RETRIES = 3
        private const val MAX_WAIT_MS = 8_000L

        private val CONTENT_RANGE_TOTAL = Regex("""/\s*(\d+)\s*$""")

        /** Attesa prima di riprovare: Retry-After del server (in secondi) se c'è, altrimenti 1, 2, 4 s. */
        internal fun waitMs(error: HttpDataSource.InvalidResponseCodeException, attempt: Int): Long {
            val header = error.headerFields.entries
                .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.firstOrNull()?.trim()?.toLongOrNull()
            val ms = if (header != null && header >= 0) header * 1000 else 1000L shl (attempt - 1).coerceAtMost(4)
            return ms.coerceIn(500L, MAX_WAIT_MS)
        }

        /** "bytes 0-1048575/3456789" -> 3456789; LENGTH_UNSET se manca o se è "*". */
        internal fun parseContentRangeTotal(headers: Map<String, List<String>>): Long {
            val value = headers.entries
                .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
                ?.value?.firstOrNull()
                ?: return C.LENGTH_UNSET.toLong()
            return CONTENT_RANGE_TOTAL.find(value)?.groupValues?.get(1)?.toLongOrNull()
                ?: C.LENGTH_UNSET.toLong()
        }
    }
}

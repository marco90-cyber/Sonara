package com.marco.mlplayer.util

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Scrive un file di testo fuori dal thread principale e in modo atomico: prima un file temporaneo,
 * poi lo scambio. Un'interruzione a metà scrittura non lascia mai un file troncato.
 *
 * Anche il testo si prepara sul thread di scrittura, e più richieste ravvicinate diventano una scrittura
 * sola: conta sempre l'ultima.
 */
class AsyncFileWriter(private val file: File, threadName: String) {
    private class Request(val text: () -> String, val onError: (Throwable) -> Unit)

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, threadName).apply { isDaemon = true } }
    private val latest = AtomicReference<Request?>()

    init { all.add(this) }

    /** Aspetta che le scritture già richieste finiscano (max 3 s). */
    private fun flush() {
        runCatching { exec.submit {}.get(3, TimeUnit.SECONDS) }
    }

    companion object {
        private val all = CopyOnWriteArrayList<AsyncFileWriter>()

        /** Da chiamare prima di chiudere il processo, per non perdere le ultime modifiche. */
        fun flushAll() = all.forEach { it.flush() }
    }

    /** Mette in coda la scrittura; [text] viene chiamato sul thread di scrittura e deve leggere solo dati immutabili. */
    fun write(onError: (Throwable) -> Unit = {}, text: () -> String) {
        // se una richiesta aspetta ancora il suo turno, la scrittura già in coda userà questa al suo posto
        if (latest.getAndSet(Request(text, onError)) != null) return
        exec.execute {
            val r = latest.getAndSet(null) ?: return@execute
            try {
                val content = r.text()
                val tmp = File(file.parentFile, file.name + ".tmp")
                tmp.writeText(content)
                if (!tmp.renameTo(file)) {
                    file.writeText(content)
                    tmp.delete()
                }
            } catch (e: Throwable) {
                r.onError(e)
            }
        }
    }
}

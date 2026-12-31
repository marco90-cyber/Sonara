// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Andamento del volume di un pezzo di brano, un valore in dB ogni [BLOCK_MS]; il blocco n copre da n*10 a n*10+10 ms. */
class Envelope(val firstBlock: Long, val db: FloatArray) {
    /** Compatto, per salvarlo con l'analisi (circa 1 KB ogni 8 secondi). */
    fun encode(): String = Base64.getEncoder().encodeToString(ByteArray(db.size) { i -> ((db[i] - FLOOR_DB) / -FLOOR_DB * 255f).roundToInt().coerceIn(0, 255).toByte() })

    companion object {
        const val BLOCK_MS = 10
        const val FLOOR_DB = -90f

        fun decode(firstBlock: Long, text: String): Envelope? {
            if (text.isEmpty()) return null
            val b = runCatching { Base64.getDecoder().decode(text) }.getOrNull() ?: return null
            return Envelope(firstBlock, FloatArray(b.size) { (b[it].toInt() and 0xFF) / 255f * -FLOOR_DB + FLOOR_DB })
        }

        /** Da audio mono che comincia a [startMs]. */
        fun of(pcm: FloatArray, sampleRate: Int, startMs: Double): Envelope {
            val first = Math.floorDiv(startMs.toLong(), BLOCK_MS.toLong())
            val blocks = ((startMs + pcm.size * 1000.0 / sampleRate) / BLOCK_MS - first).toInt().coerceAtLeast(0)
            val energy = DoubleArray(blocks)
            val count = IntArray(blocks)
            for (i in pcm.indices) {
                val b = ((startMs + i * 1000.0 / sampleRate) / BLOCK_MS - first).toInt()
                if (b !in 0 until blocks) continue
                energy[b] += pcm[i].toDouble() * pcm[i]
                count[b]++
            }
            return Envelope(first, FloatArray(blocks) { db(energy[it] / count[it].coerceAtLeast(1)) })
        }

        internal fun db(energy: Double): Float = (10.0 * log10(energy + 1e-9)).toFloat().coerceIn(FLOOR_DB, 0f)
    }
}

/**
 * Lo stesso andamento, preso dal suono che un lettore sta riproducendo, nel suo tempo. Scrive il thread audio,
 * legge quello principale. Spento finché non serve.
 */
class EnvelopeTap {
    @Volatile var enabled = false
        set(value) {
            if (value && !field) reset()
            field = value
        }

    private val ring = FloatArray(CAPACITY)
    /** Blocchi validi di fila: da [start] (compreso) a [end] (escluso). */
    @Volatile private var start = 0L
    @Volatile private var end = 0L
    private var clockUs = -1.0
    private var block = -1L
    private var energy = 0.0
    private var count = 0

    fun reset() {
        clockUs = -1.0
        block = -1L
        start = 0L
        end = 0L
    }

    fun process(output: ByteBuffer, channelCount: Int, sampleRate: Int, mediaUs: Long) {
        if (!enabled || channelCount !in 1..2 || sampleRate <= 0 || mediaUs < 0) return
        // un salto nel tempo: si ricomincia; pochi millesimi di scarto sono solo arrotondamenti
        if (clockUs >= 0 && kotlin.math.abs(mediaUs - clockUs) > MAX_JUMP_US) reset()
        val samples = output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val frames = samples.remaining() / channelCount
        val base = samples.position()
        val step = 1_000_000.0 / sampleRate
        for (frame in 0 until frames) {
            val b = ((mediaUs + frame * step) / (Envelope.BLOCK_MS * 1000)).toLong()
            if (b != block) {
                close(b)
                block = b
                energy = 0.0
                count = 0
            }
            var mono = 0.0
            for (c in 0 until channelCount) mono += samples.get(base + frame * channelCount + c)
            mono /= channelCount
            energy += mono * mono
            count++
        }
        clockUs = mediaUs + frames * step
    }

    private fun close(next: Long) {
        // il primo blocco è quasi sempre a metà: non si usa
        if (block < 0) { start = next; end = next; return }
        if (block < end) return
        if (block > end) start = block
        ring[(block % CAPACITY).toInt()] = Envelope.db(energy / count.coerceAtLeast(1))
        end = block + 1
        if (end - start > CAPACITY) start = end - CAPACITY
    }

    /** Gli ultimi secondi riprodotti, o null se sono ancora pochi. */
    fun latest(): Envelope? {
        val e = end
        val from = maxOf(start, e - WINDOW)
        if (e - from < TimeShift.MIN_BLOCKS) return null
        return Envelope(from, FloatArray((e - from).toInt()) { ring[((from + it) % CAPACITY).toInt()] })
    }

    private companion object {
        const val CAPACITY = 1024
        const val WINDOW = 800L
        const val MAX_JUMP_US = 20_000
    }
}

/**
 * Di quanto il suono riprodotto è spostato rispetto a quello analizzato, a parità di posizione dichiarata.
 *
 * Alcuni decodificatori dopo un salto dichiarano una posizione diversa da quella che suona: su un telefono provato
 * l'Opus è avanti di 72 ms dopo ogni salto e giusto senza. Confrontare i due andamenti lo misura per qualsiasi
 * musica, anche senza cassa e senza confonderla con le note di basso.
 */
object TimeShift {
    /** 3 secondi. */
    const val MIN_BLOCKS = 300L
    private const val MAX_LAG = 20
    private const val SMOOTH = 15
    private const val RANGE_DB = 45f
    private const val MIN_MATCH = 0.6
    /** Quanto deve essere peggiore ogni altro spostamento: un giro sempre uguale potrebbe combaciare in più punti. */
    private const val MIN_LEAD = 0.05

    /** In ms: positivo = si sente dopo la posizione dichiarata, negativo = prima. Null se i due pezzi non combaciano. */
    fun measure(analysed: Envelope?, played: Envelope?): Double? {
        if (analysed == null || played == null) return null
        // dell'analisi (oltre due minuti) serve solo il tratto riprodotto, con un po' di margine
        val margin = MAX_LAG + SMOOTH
        val from = (played.firstBlock - margin - analysed.firstBlock).coerceIn(0L, analysed.db.size.toLong()).toInt()
        val to = (played.firstBlock + played.db.size + margin - analysed.firstBlock).coerceIn(from.toLong(), analysed.db.size.toLong()).toInt()
        val a = detail(analysed.db.copyOfRange(from, to))
        val first = analysed.firstBlock + from
        val p = detail(played.db)
        val match = DoubleArray(2 * MAX_LAG + 1)
        for (lag in -MAX_LAG..MAX_LAG) {
            // il blocco j riprodotto è il blocco j - lag analizzato
            val offset = played.firstBlock - lag - first
            var pa = 0.0
            var pp = 0.0
            var aa = 0.0
            var n = 0
            for (j in p.indices) {
                val i = offset + j
                if (i < 0 || i >= a.size) continue
                val x = a[i.toInt()].toDouble()
                val y = p[j].toDouble()
                pa += x * y
                pp += y * y
                aa += x * x
                n++
            }
            match[lag + MAX_LAG] = if (n < MIN_BLOCKS || pp <= 0.0 || aa <= 0.0) 0.0 else pa / sqrt(pp * aa)
        }
        val best = match.indices.maxByOrNull { match[it] }!!
        if (match[best] < MIN_MATCH || best == 0 || best == match.lastIndex) return null
        val rival = match.indices.filter { kotlin.math.abs(it - best) >= 3 }.maxOf { match[it] }
        if (rival > match[best] - MIN_LEAD) return null
        val curve = match[best - 1] - 2 * match[best] + match[best + 1]
        val fine = if (curve < 0) (0.5 * (match[best - 1] - match[best + 1]) / curve).coerceIn(-0.5, 0.5) else 0.0
        return (best - MAX_LAG + fine) * Envelope.BLOCK_MS
    }

    /** Lo spostamento di un lettore durante il passaggio: si rimisura di continuo e si aggiorna solo se è confermato. */
    class Meter(private val analysed: Envelope?) {
        var ms: Double? = null; private set
        private var doubt: Double? = null

        fun clear() { ms = null; doubt = null }

        fun update(played: Envelope?) {
            val m = measure(analysed, played) ?: return
            val known = ms
            val other = doubt
            when {
                known == null -> ms = m
                kotlin.math.abs(m - known) <= 6.0 -> { ms = known + 0.3 * (m - known); doubt = null }
                other != null && kotlin.math.abs(m - other) <= 4.0 -> { ms = m; doubt = null }
                else -> doubt = m
            }
        }
    }

    /** Solo i colpi: si toglie il volume medio attorno a ogni punto, così equalizzatore e volume non contano. */
    private fun detail(db: FloatArray): FloatArray {
        if (db.isEmpty()) return db
        val floor = db.max() - RANGE_DB
        val v = FloatArray(db.size) { maxOf(db[it], floor) }
        val sum = DoubleArray(v.size + 1)
        for (i in v.indices) sum[i + 1] = sum[i] + v[i]
        return FloatArray(v.size) { i ->
            val from = maxOf(0, i - SMOOTH)
            val to = minOf(v.size, i + SMOOTH + 1)
            (v[i] - (sum[to] - sum[from]) / (to - from)).toFloat()
        }
    }
}

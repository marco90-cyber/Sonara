// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow

/**
 * Un effetto da DJ sul brano che esce, a partire da [atMs] (tempo del brano). Finito l'effetto il brano tace.
 * [lengthMs] è quanto dura in tutto.
 */
data class FxPlan(val kind: Kind, val atMs: Double, val beatMs: Double) {
    enum class Kind(val beats: Int) {
        /** L'ultimo battito si ripete e svanisce, sempre più ovattato (l'Echo Out di Djing). */
        ECHO(8),
        /** Come l'eco ma corto: chiude il brano mentre l'altro esplode. */
        TAIL(4),
        /** L'ultimo battito si ripete, poi metà, poi un quarto: la rincorsa prima di uno stacco. */
        ROLL(8),
        /** La stessa rincorsa in una battuta sola: con i brani lenti due durano troppo. */
        SHORT_ROLL(4),
        /** Il disco che rallenta fino a fermarsi. */
        BRAKE(4),
    }

    val lengthMs: Double get() = kind.beats * beatMs
    val isRoll: Boolean get() = kind == Kind.ROLL || kind == Kind.SHORT_ROLL
    val endMs: Double get() = atMs + lengthMs
}

/**
 * Gli effetti a tempo dei passaggi, calcolati sull'audio del deck che esce. Eco presa dall'Echo Out di Djing
 * (src/effects/djingeffects.cpp). Tiene in memoria solo l'ultimo battito. Spento (nessun piano) non tocca l'audio.
 */
class DeckFx {
    private val command = AtomicReference<FxPlan?>(null)
    private var plan: FxPlan? = null
    private var ring = FloatArray(0)
    private var frames = 0
    private var rate = 0
    private var channels = 0
    /** Fotogrammi scritti di seguito nell'anello, e tempo atteso del prossimo. */
    private var written = 0L
    private var expectedUs = Long.MIN_VALUE
    private val low = DoubleArray(2)

    fun schedule(next: FxPlan?) = command.set(next)

    fun clear() = command.set(null)

    /** Audio alternato in virgola mobile, sul posto. [mediaUs] è il tempo del primo fotogramma. */
    fun process(output: ByteBuffer, channelCount: Int, sampleRate: Int, mediaUs: Long) {
        val wanted = command.get()
        if (wanted == null) {
            if (plan != null) {
                plan = null
                ring = FloatArray(0)
            }
            return
        }
        if (channelCount !in 1..2 || sampleRate <= 0 || mediaUs < 0) return
        if (wanted !== plan || sampleRate != rate || channelCount != channels) {
            plan = wanted
            rate = sampleRate
            channels = channelCount
            // il freno rilegge fino a metà della sua durata, gli altri un battito
            val keepMs = if (wanted.kind == FxPlan.Kind.BRAKE) wanted.lengthMs / 2 + 20 else wanted.beatMs
            frames = (keepMs * sampleRate / 1000).toInt().coerceIn(64, sampleRate * 4)
            ring = FloatArray(frames * channelCount)
            written = 0
            expectedUs = Long.MIN_VALUE
        }
        val active = plan ?: return
        val samples = output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val count = samples.remaining() / channelCount
        // un salto nel brano: quello che c'è nell'anello non è più il battito prima
        if (expectedUs != Long.MIN_VALUE && kotlin.math.abs(mediaUs - expectedUs) > JUMP_US) written = 0
        expectedUs = mediaUs + count * 1_000_000L / sampleRate
        val first = ((active.atMs * 1000 - mediaUs) * sampleRate / 1_000_000).toLong()
        if (first >= count) {
            for (i in 0 until count) store(samples, i)
            return
        }
        val total = (active.lengthMs * sampleRate / 1000).toLong()
        val edge = (sampleRate * EDGE_SECONDS).toInt().coerceAtLeast(1)
        for (i in 0 until count) {
            val n = i - first
            when {
                n < 0 -> store(samples, i)
                active.kind == FxPlan.Kind.BRAKE -> brake(samples, i, n, total)
                // si è arrivati qui senza aver sentito il battito prima (salto): il brano sfuma e basta
                written < frames -> fade(samples, i, n, total)
                else -> repeat(active, samples, i, n, total, edge)
            }
        }
    }

    private fun store(samples: java.nio.FloatBuffer, frame: Int) {
        val at = (written % frames).toInt() * channels
        for (c in 0 until channels) ring[at + c] = samples.get(frame * channels + c)
        written++
    }

    private fun fade(samples: java.nio.FloatBuffer, frame: Int, n: Long, total: Long) {
        val gain = if (n >= total) 0f else (1.0 - n.toDouble() / total).pow(2).toFloat()
        for (c in 0 until channels) samples.put(frame * channels + c, samples.get(frame * channels + c) * gain)
    }

    private fun repeat(plan: FxPlan, samples: java.nio.FloatBuffer, frame: Int, n: Long, total: Long, edge: Int) {
        // il battito nell'anello è fermo: si scrive solo prima dell'effetto. Il più vecchio è dove si scriverebbe adesso.
        val start = (written % frames).toInt()
        val beat = (n / frames).toInt()
        val inBeat = (n % frames).toInt()
        // metà della rincorsa a battiti interi, poi un quarto a metà e un quarto a quarti
        val part = when {
            !plan.isRoll || beat < plan.kind.beats / 2 -> 1
            beat < plan.kind.beats * 3 / 4 -> 2
            else -> 4
        }
        val length = frames / part
        val at = (inBeat % length)
        val gain: Double
        if (n >= total) {
            gain = 0.0
        } else if (plan.isRoll) {
            gain = 1.0
        } else {
            val done = beat.toDouble() / plan.kind.beats
            gain = (1.0 - done).pow(1.4) * FIRST_REPEAT
        }
        // attacco e coda di 4 ms: niente schiocchi dove il pezzo ricomincia
        val shape = when {
            at < edge -> at.toDouble() / edge
            at > length - edge -> (length - at).toDouble() / edge
            else -> 1.0
        }
        val dry = if (n < edge) 1.0 - n.toDouble() / edge else 0.0
        val closing = if (plan.isRoll) 1.0 else {
            val cutoff = 18_000.0 * (400.0 / 18_000.0).pow(min(1.0, beat.toDouble() / plan.kind.beats))
            1.0 - exp(-2.0 * PI * cutoff / rate)
        }
        val from = ((start + at) % frames) * channels
        for (c in 0 until channels) {
            val index = frame * channels + c
            low[c] += closing * (ring[from + c] * shape - low[c])
            samples.put(index, (low[c] * gain + samples.get(index) * dry).toFloat())
        }
    }

    /** Il punto letto resta sempre più indietro: a metà rallentamento è un quarto della durata dietro, poi si ferma. */
    private fun brake(samples: java.nio.FloatBuffer, frame: Int, n: Long, total: Long) {
        store(samples, frame)
        if (n >= total) {
            for (c in 0 until channels) samples.put(frame * channels + c, 0f)
            return
        }
        val lag = n.toDouble() * n / (2.0 * total)
        val whole = lag.toLong()
        val part = (lag - whole).toFloat()
        if (whole + 1 >= min(written, frames.toLong())) {
            for (c in 0 until channels) samples.put(frame * channels + c, 0f)
            return
        }
        val gain = min(1.0, (1.0 - n.toDouble() / total) * 6).toFloat()
        val a = (((written - 1 - whole) % frames).toInt()) * channels
        val b = (((written - 2 - whole) % frames).toInt()) * channels
        for (c in 0 until channels) samples.put(frame * channels + c, (ring[a + c] * (1 - part) + ring[b + c] * part) * gain)
    }

    private companion object {
        const val JUMP_US = 20_000L
        const val EDGE_SECONDS = 0.004
        /** La prima ripetizione è già un po' sotto al brano, così si capisce che sta uscendo. */
        const val FIRST_REPEAT = 0.9
    }
}

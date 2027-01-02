// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.min

/**
 * L'effetto sul brano che esce, a partire da [atMs] (tempo del brano). Finito l'effetto il brano tace.
 * [lengthMs] è quanto dura in tutto.
 */
data class FxPlan(val kind: Kind, val atMs: Double, val beatMs: Double) {
    enum class Kind(val beats: Int) {
        /** Il disco che rallenta fino a fermarsi. */
        BRAKE(4),
    }

    val lengthMs: Double get() = kind.beats * beatMs
    val endMs: Double get() = atMs + lengthMs
}

/**
 * Il freno dei passaggi, calcolato sull'audio del deck che esce. Tiene in memoria solo i battiti che servono a
 * rallentare. Spento (nessun piano) non tocca l'audio.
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
            // il freno rilegge fino a metà della sua durata
            frames = ((wanted.lengthMs / 2 + 20) * sampleRate / 1000).toInt().coerceIn(64, sampleRate * 4)
            ring = FloatArray(frames * channelCount)
            written = 0
            expectedUs = Long.MIN_VALUE
        }
        val active = plan ?: return
        val samples = output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val count = samples.remaining() / channelCount
        // un salto nel brano: quello che c'è nell'anello non è più quello che si sentiva prima
        if (expectedUs != Long.MIN_VALUE && abs(mediaUs - expectedUs) > JUMP_US) written = 0
        expectedUs = mediaUs + count * 1_000_000L / sampleRate
        val first = ((active.atMs * 1000 - mediaUs) * sampleRate / 1_000_000).toLong()
        val total = (active.lengthMs * sampleRate / 1000).toLong()
        for (i in 0 until count) {
            val n = i - first
            if (n < 0) store(samples, i) else brake(samples, i, n, total)
        }
    }

    private fun store(samples: java.nio.FloatBuffer, frame: Int) {
        val at = (written % frames).toInt() * channels
        for (c in 0 until channels) ring[at + c] = samples.get(frame * channels + c)
        written++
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
    }
}

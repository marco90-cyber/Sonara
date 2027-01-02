// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.engine

import com.marco.mlplayer.automix.api.MixShape
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp

/** Everything AutoMix hooks into one deck's processed float output. */
class DeckTaps {
    val eq = DeckEqStage()
    val kicks = KickTap()
    val envelope = EnvelopeTap()
    val fx = DeckFx()
    val level = LevelMeter()
    val limiter = DeckLimiter()
}

/**
 * Short-term power (~400 ms) of a deck's output after the AutoMix EQ and
 * before its player volume: what that deck alone would sound like at full
 * level. Audio thread writes, main thread reads. Off unless [enabled].
 */
class LevelMeter {
    @Volatile var enabled = false
        set(value) {
            if (value && !field) power = 0.0
            field = value
        }

    /** Mean square, 0 when unknown. */
    @Volatile var power = 0.0
        private set

    private var rate = 0
    private var decayPerFrame = 0.0
    private var state = 0.0

    fun process(output: ByteBuffer, channelCount: Int, sampleRate: Int) {
        if (!enabled || channelCount !in 1..2 || sampleRate <= 0) return
        if (sampleRate != rate) {
            rate = sampleRate
            decayPerFrame = exp(-1.0 / (sampleRate * TIME_CONSTANT_S))
        }
        val samples = output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val frames = samples.remaining() / channelCount
        val base = samples.position()
        var value = state
        for (frame in 0 until frames) {
            var square = 0.0
            for (channel in 0 until channelCount) {
                val sample = samples.get(base + frame * channelCount + channel).toDouble()
                square += sample * sample
            }
            value = value * decayPerFrame + square / channelCount * (1 - decayPerFrame)
        }
        state = value
        power = value
    }

    private companion object {
        const val TIME_CONSTANT_S = 0.4
    }
}

/** Quanto spazio deve lasciare un deck all'altro, istante per istante del suo brano: dal passaggio [shape] che comincia a [fromUs]. */
class DeckCeiling(private val fromUs: Long, private val lengthUs: Long, private val shape: MixShape, private val pivot: Float, private val volume: Float) {
    /** La correzione di livello del momento (cambia piano: un po' d'anticipo o ritardo non conta). */
    @Volatile var trim = 1f

    /** Picco massimo del deck prima del suo volume perché la somma dei due resti sotto 1. */
    fun at(mediaUs: Long): Float {
        val p = (mediaUs - fromUs).toFloat() / lengthUs.coerceAtLeast(1L)
        // nel freno il vecchio tace prima che parta il nuovo: non si sommano mai
        if (p <= 0f || p >= 1f || shape == MixShape.CUT) return 1f
        val (outgoing, incoming) = MixCurve.gains(p, shape, pivot)
        return (1f / ((outgoing + incoming) * MixCurve.headroom(p, shape) * volume * trim).coerceAtLeast(1f)).coerceIn(0.4f, 1f)
    }
}

/**
 * Limiter di picco di un deck durante il passaggio. I due deck escono da due AudioTrack
 * e il mixer di Android li somma: se la somma supera il fondo scala i picchi vengono
 * tagliati (bassi e batteria distorti). Il tetto segue il tempo del brano, non l'orologio:
 * l'audio passa di qui parecchio prima di sentirsi. Attacco di circa 0,6 ms, rilascio di
 * circa 80 ms. Spento (e identico al segnale) senza [ceiling] e dove il tetto è 1.
 */
class DeckLimiter {
    @Volatile var ceiling: DeckCeiling? = null

    private var rate = 0
    private var attack = 0.0
    private var release = 0.0
    private var gain = 1.0

    fun process(output: ByteBuffer, channelCount: Int, sampleRate: Int, mediaUs: Long) {
        val wantedCeiling = ceiling
        if (wantedCeiling == null || channelCount !in 1..2 || sampleRate <= 0) {
            gain = 1.0
            return
        }
        val samples = output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val frames = samples.remaining() / channelCount
        val from = wantedCeiling.at(mediaUs)
        val to = wantedCeiling.at(mediaUs + frames * 1_000_000L / sampleRate)
        if (from >= 1f && to >= 1f && gain > 0.9999) {
            gain = 1.0
            return
        }
        if (sampleRate != rate) {
            rate = sampleRate
            attack = 1.0 - exp(-1.0 / (sampleRate * 0.0006))
            release = 1.0 - exp(-1.0 / (sampleRate * 0.08))
        }
        val base = samples.position()
        var g = gain
        for (frame in 0 until frames) {
            val ceilingHere = from + (to - from) * frame / frames
            // un filo di margine, che sparisce dove l'altro deck non c'è: lì il brano resta com'è
            val limit = ceilingHere * (1 - 0.03 * ((1 - ceilingHere) * 10).coerceIn(0f, 1f))
            var peak = 0.0
            for (channel in 0 until channelCount) {
                val v = abs(samples.get(base + frame * channelCount + channel).toDouble())
                if (v > peak) peak = v
            }
            val wanted = if (peak > limit) limit / peak else 1.0
            g += (wanted - g) * (if (wanted < g) attack else release)
            // l'attacco morbido lascia passare un po' di picco: tetto duro finale
            if (g < 1.0 || peak > limit) {
                for (channel in 0 until channelCount) {
                    val index = base + frame * channelCount + channel
                    val y = (samples.get(index) * g).toFloat()
                    samples.put(index, y.coerceIn(-limit.toFloat(), limit.toFloat()))
                }
            }
        }
        gain = g
    }
}

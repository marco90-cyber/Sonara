// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.engine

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

/**
 * Limiter di picco di un deck durante il passaggio. I due deck escono da due AudioTrack
 * e il mixer di Android li somma: se la somma supera il fondo scala i picchi vengono
 * tagliati (bassi e batteria distorti). Il tetto [ceiling] lo imposta il passaggio in modo
 * che ceiling x (volume uscente + volume entrante) resti sotto 1. Attacco di circa 0,6 ms,
 * rilascio di circa 80 ms. Spento (e identico al segnale) quando [enabled] è falso.
 */
class DeckLimiter {
    @Volatile var enabled = false
        set(value) {
            if (value && !field) gain = 1.0
            field = value
        }

    /** Picco massimo consentito di questo deck prima del suo volume (0..1). */
    @Volatile var ceiling = 1f

    private var rate = 0
    private var attack = 0.0
    private var release = 0.0
    private var gain = 1.0

    fun process(output: ByteBuffer, channelCount: Int, sampleRate: Int) {
        if (!enabled || channelCount !in 1..2 || sampleRate <= 0) return
        if (sampleRate != rate) {
            rate = sampleRate
            attack = 1.0 - exp(-1.0 / (sampleRate * 0.0006))
            release = 1.0 - exp(-1.0 / (sampleRate * 0.08))
        }
        val limit = (ceiling * 0.97f).toDouble().coerceIn(0.2, 1.0)
        val samples = output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val frames = samples.remaining() / channelCount
        val base = samples.position()
        var g = gain
        for (frame in 0 until frames) {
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

// SPDX-License-Identifier: GPL-3.0-or-later
package com.marco.mlplayer.automix.analysis

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/** Battiti e inizi battuta trovati, in ms dall'inizio dell'audio passato. */
class Beats(val beatsMs: DoubleArray, val downbeatsMs: DoubleArray)

/**
 * Rete neurale «Beat This!» (JKU Linz, ISMIR 2024, MIT), modello piccolo
 * in ONNX (conversione di danigb/beat-this-rs, MIT). Vuole audio mono a 22050 Hz.
 */
class BeatThis(melModel: ByteArray, beatModel: ByteArray) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val mel = session(melModel)
    private val net = session(beatModel)

    private fun session(model: ByteArray): OrtSession =
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(2)
            env.createSession(model, options)
        }

    fun track(pcm: FloatArray): Beats {
        val spectrogram = spectrogram(pcm)
        val frames = spectrogram.size / MELS
        val beat = FloatArray(frames) { -1000f }
        val downbeat = FloatArray(frames) { -1000f }
        // pezzi da 30 s sovrapposti; i bordi di ogni pezzo si scartano
        val starts = ArrayList<Int>()
        var start = -BORDER
        while (start < frames - BORDER) {
            starts += start
            start += CHUNK - 2 * BORDER
        }
        if (frames > CHUNK - 2 * BORDER) starts[starts.lastIndex] = frames - (CHUNK - BORDER)
        // al contrario: nelle sovrapposizioni vince il primo pezzo
        for (from in starts.asReversed()) {
            val length = minOf(CHUNK, frames + BORDER - from)
            val chunk = FloatArray(length * MELS)
            val first = maxOf(from, 0)
            val last = minOf(from + length, frames)
            spectrogram.copyInto(chunk, (first - from) * MELS, first * MELS, last * MELS)
            OnnxTensor.createTensor(env, FloatBuffer.wrap(chunk), longArrayOf(1, length.toLong(), MELS.toLong())).use { input ->
                net.run(mapOf("spectrogram" to input)).use { result ->
                    val beats = (result.get("beat").get() as OnnxTensor).floatBuffer
                    val downs = (result.get("downbeat").get() as OnnxTensor).floatBuffer
                    for (i in BORDER until length - BORDER) {
                        val frame = from + i
                        if (frame in 0 until frames) {
                            beat[frame] = beats.get(i)
                            downbeat[frame] = downs.get(i)
                        }
                    }
                }
            }
        }
        val beats = peaks(beat)
        val downbeats = peaks(downbeat).map { d -> beats.minByOrNull { abs(it - d) } ?: d }.distinct().toDoubleArray()
        return Beats(beats, downbeats)
    }

    private fun spectrogram(pcm: FloatArray): FloatArray =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pcm), longArrayOf(1, pcm.size.toLong())).use { input ->
            mel.run(mapOf("audio_pcm" to input)).use { result ->
                val buffer = (result.get("mel_spectrogram").get() as OnnxTensor).floatBuffer
                FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }

    /** Massimi locali (±70 ms) con probabilità sopra il 50%, in ms. */
    private fun peaks(logits: FloatArray): DoubleArray {
        val out = ArrayList<Double>()
        var lastFrame = -10
        for (i in logits.indices) {
            val v = logits[i]
            if (v <= 0f || (maxOf(0, i - 3)..minOf(logits.lastIndex, i + 3)).any { logits[it] > v }) continue
            if (i - lastFrame > 1) out += i * 1000.0 / FPS
            lastFrame = i
        }
        return out.toDoubleArray()
    }

    override fun close() {
        mel.close()
        net.close()
    }

    companion object {
        const val SAMPLE_RATE = 22_050
        private const val FPS = 50.0
        private const val MELS = 128
        private const val CHUNK = 1500
        private const val BORDER = 6

        /** Interpolazione lineare verso 22050 Hz (i flussi a 48 kHz arrivano a 24000). */
        fun resample(pcm: FloatArray, rate: Int): FloatArray {
            if (rate == SAMPLE_RATE || pcm.isEmpty()) return pcm
            val step = rate.toDouble() / SAMPLE_RATE
            return FloatArray((pcm.size / step).roundToInt()) { i ->
                val position = i * step
                val index = position.toInt().coerceAtMost(pcm.lastIndex)
                val next = minOf(index + 1, pcm.lastIndex)
                pcm[index] + (pcm[next] - pcm[index]) * (position - index).toFloat()
            }
        }
    }
}

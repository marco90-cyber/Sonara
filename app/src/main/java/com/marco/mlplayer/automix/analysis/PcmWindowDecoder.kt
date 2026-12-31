// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.analysis

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Where to read a stream for analysis. The player supplies its own cached,
 * range-chunked data source, so analysis obeys the same googlevideo rules
 * (bounded ranges, minting client's User-Agent) and shares cached bytes.
 */
class AnalysisInput(val factory: DataSource.Factory, val dataSpec: DataSpec)

/** Decodes stretches of a stream to mono float PCM at ~11 kHz with exact media timestamps. */
internal class PcmWindowDecoder(input: AnalysisInput) : Closeable {
    class Window(val pcm: FloatArray, val sampleRate: Int, val startMs: Double)

    private val source = DataSourceMedia(input)
    private val extractor = MediaExtractor()
    private val format: MediaFormat
    val durationMs: Long
    /** L'ultimo errore di rete, che MediaExtractor scambia per la fine del file. */
    val lastError: Throwable? get() = source.lastError

    init {
        try {
            extractor.setDataSource(source)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("No audio track")
            extractor.selectTrack(track)
            format = extractor.getTrackFormat(track)
            durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L
        } catch (error: Throwable) {
            val cause = source.lastError
            close()
            // MediaExtractor nasconde l'errore di rete: lo si riporta
            throw if (cause != null) IOException("${cause.javaClass.simpleName}: ${cause.message}", cause) else error
        }
    }

    suspend fun decode(fromMs: Long, lengthMs: Long): Window? {
        val fromUs = fromMs.coerceAtLeast(0L) * 1000
        val untilUs = fromUs + lengthMs * 1000
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            extractor.seekTo(fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            return drain(codec, fromUs, untilUs)
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private suspend fun drain(codec: MediaCodec, fromUs: Long, untilUs: Long): Window? {
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var decimation = decimationFor(rate)
        var output = FloatArray(((untilUs - fromUs) * rate / 1_000_000 / decimation + 1024).toInt())
        var written = 0
        var startUs = -1L
        var accumulator = 0.0
        var accumulated = 0
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var idleAfterInput = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!inputDone) {
                val index = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (index >= 0) {
                    val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                    if (size < 0 || extractor.sampleTime > untilUs) {
                        codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val index = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val changed = codec.outputFormat
                rate = changed.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                encoding = if (changed.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    changed.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else {
                    AudioFormat.ENCODING_PCM_16BIT
                }
                if (written == 0) decimation = decimationFor(rate)
                continue
            }
            if (index < 0) {
                // Some decoders never flag end-of-stream after the last input.
                if (inputDone && ++idleAfterInput > MAX_IDLE_POLLS) break
                continue
            }
            idleAfterInput = 0
            val buffer = codec.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
            val frameBytes = channels * if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
            val frames = info.size / frameBytes
            var frame = 0
            // Samples decoded from the preceding sync point are dropped to the exact start.
            if (info.presentationTimeUs < fromUs) {
                frame = ((fromUs - info.presentationTimeUs) * rate / 1_000_000).toInt().coerceAtMost(frames)
            }
            if (startUs < 0 && frame < frames) startUs = info.presentationTimeUs + frame * 1_000_000L / rate
            val base = info.offset
            while (frame < frames) {
                var mono = 0.0
                for (channel in 0 until channels) {
                    val position = base + (frame * channels + channel) * (frameBytes / channels)
                    mono += if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                        buffer.getFloat(position).toDouble()
                    } else {
                        buffer.getShort(position) / 32_768.0
                    }
                }
                accumulator += mono / channels
                if (++accumulated == decimation) {
                    if (written == output.size) output = output.copyOf(output.size * 2)
                    output[written++] = (accumulator / decimation).toFloat()
                    accumulator = 0.0
                    accumulated = 0
                }
                frame++
            }
            val endOfStream = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val bufferEndUs = info.presentationTimeUs + frames * 1_000_000L / rate
            codec.releaseOutputBuffer(index, false)
            if (endOfStream || bufferEndUs >= untilUs) break
        }
        if (startUs < 0 || written == 0) return null
        return Window(output.copyOf(written), rate / decimation, startUs / 1000.0)
    }

    /**
     * Per la forma d'onda: tra [fromMs] e [untilMs] decodifica solo i pezzetti che vuole [pick] (ne riceve il tempo in
     * millisecondi) e dà a [onBlock] la somma dei quadrati, quanti campioni e dove cominciano. Un decodificatore solo,
     * senza riaprirlo a ogni pezzo.
     */
    suspend fun energy(fromMs: Long, untilMs: Long, pick: (Long) -> Boolean, onBlock: (Double, Int, Double) -> Unit) {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            extractor.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var float = false
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var idle = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    // la fine la dice sampleTrackIndex: il tempo del primo pezzetto può essere negativo (ritardo del codec)
                    while (extractor.sampleTrackIndex >= 0 && extractor.sampleTime < untilMs * 1000 && !pick(extractor.sampleTime / 1000)) extractor.advance()
                    val index = codec.dequeueInputBuffer(if (idle == 0) 0L else CODEC_TIMEOUT_US)
                    if (index >= 0) {
                        val time = extractor.sampleTime
                        val over = extractor.sampleTrackIndex < 0 || time >= untilMs * 1000
                        val size = if (over) -1 else extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, time.coerceAtLeast(0L), 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, if (inputDone) CODEC_TIMEOUT_US else 0L)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val changed = codec.outputFormat
                    channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    float = changed.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        changed.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    continue
                }
                if (index < 0) {
                    idle++
                    if (inputDone && idle > MAX_IDLE_POLLS / 4) break
                    continue
                }
                idle = 0
                val buffer = codec.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                var sum = 0.0
                var count = 0
                // basta un campione ogni quattro
                if (float) {
                    val samples = buffer.asFloatBuffer()
                    for (i in 0 until samples.remaining() step channels * 4) { val v = samples.get(i).toDouble(); sum += v * v; count++ }
                } else {
                    val samples = buffer.asShortBuffer()
                    for (i in 0 until samples.remaining() step channels * 4) { val v = samples.get(i) / 32_768.0; sum += v * v; count++ }
                }
                if (count > 0) onBlock(sum, count, info.presentationTimeUs / 1000.0)
                val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                codec.releaseOutputBuffer(index, false)
                if (last) break
            }
            // MediaExtractor scambia un errore di rete per la fine del file
            lastError?.let { if (!reachedEnd(untilMs)) throw IOException(it) }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
    }

    private fun reachedEnd(untilMs: Long): Boolean = extractor.sampleTime >= untilMs * 1000

    override fun close() {
        runCatching { extractor.release() }
        runCatching { source.close() }
    }

    private fun decimationFor(rate: Int) = (rate / TARGET_RATE_HZ).roundToInt().coerceAtLeast(1)

    private companion object {
        const val CODEC_TIMEOUT_US = 10_000L
        const val MAX_IDLE_POLLS = 200
        const val TARGET_RATE_HZ = 11_025.0
    }
}

/**
 * MediaExtractor over a Media3 DataSource. Short forward gaps are read
 * through instead of reopening, so header and index reads do not each cost a
 * new HTTP range request.
 */
private class DataSourceMedia(private val input: AnalysisInput) : MediaDataSource() {
    private var source: DataSource? = null
    private var position = 0L
    var lastError: Throwable? = null
        private set
    private var length = C.LENGTH_UNSET.toLong()
    private val skipBuffer = ByteArray(16 * 1024)

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, size: Int): Int =
        try {
            readWhole(offset, buffer, bufferOffset, size)
        } catch (error: IOException) {
            lastError = error
            // un'interruzione a metà (link rifiutato, rete): si riapre da qui invece di rifare tutta l'analisi
            if (error is InterruptedIOException || retries >= MAX_RETRIES) throw error
            retries++
            closeSource()
            try {
                Thread.sleep(300L * retries)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw error
            }
            readWhole(offset, buffer, bufferOffset, size).also { lastError = null }
        }

    private var retries = 0

    /** Come [readFrom], ma una fine prima della lunghezza dichiarata è un errore. */
    private fun readWhole(offset: Long, buffer: ByteArray, bufferOffset: Int, size: Int): Int {
        val read = readFrom(offset, buffer, bufferOffset, size)
        if (read < 0 && length != C.LENGTH_UNSET.toLong() && offset < length) throw IOException("flusso finito a $offset di $length byte")
        return read
    }

    private fun readFrom(offset: Long, buffer: ByteArray, bufferOffset: Int, size: Int): Int {
        if (size == 0) return 0
        if (length != C.LENGTH_UNSET.toLong() && offset >= length) return -1
        val open = source
        if (open == null || offset < position || offset - position > MAX_SKIP_BYTES) {
            reopen(offset)
        } else {
            while (position < offset) {
                val read = open.read(skipBuffer, 0, minOf(skipBuffer.size.toLong(), offset - position).toInt())
                if (read == C.RESULT_END_OF_INPUT) return -1
                position += read
            }
        }
        val read = source!!.read(buffer, bufferOffset, size)
        if (read == C.RESULT_END_OF_INPUT) return -1
        position += read
        return read
    }

    override fun getSize(): Long {
        if (length == C.LENGTH_UNSET.toLong() && source == null) {
            try {
                reopen(0)
            } catch (error: IOException) {
                lastError = error
                throw error
            }
        }
        return if (length == C.LENGTH_UNSET.toLong()) -1 else length
    }

    private fun reopen(offset: Long) {
        closeSource()
        val created = input.factory.createDataSource()
        source = created
        val opened = created.open(input.dataSpec.subrange(offset))
        if (opened != C.LENGTH_UNSET.toLong()) length = offset + opened
        position = offset
    }

    private fun closeSource() {
        runCatching { source?.close() }
        source = null
    }

    override fun close() = closeSource()

    private companion object {
        const val MAX_SKIP_BYTES = 256 * 1024L
        const val MAX_RETRIES = 3
    }
}

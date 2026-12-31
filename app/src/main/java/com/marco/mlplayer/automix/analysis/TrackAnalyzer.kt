// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.analysis

import com.marco.mlplayer.automix.engine.Envelope
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.serialization.Serializable

/** A constant-tempo beat grid fitted to one analysed window. Times are track media ms. */
@Serializable
data class BeatGrid(
    val bpm: Float,
    /** A bar start inside the analysed window; every other bar is a whole number of bars away. */
    val downbeatMs: Double,
    /** 0..1: how many grid beats land on a real onset, halved when the two window halves disagree. */
    val confidence: Float,
    /** 0..1: how clearly one of the four beat phases is the bar start. */
    val barConfidence: Float,
) {
    val beatMs: Double get() = 60_000.0 / bpm
    val barMs: Double get() = beatMs * BEATS_PER_BAR

    fun downbeatAtOrAfter(timeMs: Double): Double =
        downbeatMs + ceil((timeMs - downbeatMs) / barMs - 1e-9) * barMs

    fun downbeatAtOrBefore(timeMs: Double): Double =
        downbeatMs + floor((timeMs - downbeatMs) / barMs + 1e-9) * barMs

    companion object {
        const val BEATS_PER_BAR = 4
    }
}

enum class EndingStyle {
    /** The master fades out: mixing should start where the fade does. */
    FADE_OUT,
    /** Full level until a hard stop: the last hit must stay audible. */
    COLD,
    /** Anything else, e.g. a ringing last chord. */
    NATURAL,
}

enum class IntroStyle { COLD, BUILD }

/** What the planner may rely on about one analysed stretch of a track. */
@Serializable
data class WindowAnalysis(
    val startMs: Long,
    val endMs: Long,
    val grid: BeatGrid?,
    val camelotKey: String?,
    val keyConfidence: Float,
    /** First / last moment above the silence floor, or null when the whole window is silent. */
    val audibleStartMs: Long?,
    val audibleEndMs: Long?,
    val ending: EndingStyle,
    val fadeStartMs: Long?,
    val intro: IntroStyle,
    /** Bar starts where a new section begins (energy shift across 4-bar groups), for cueing on phrases. */
    val phrases: List<PhraseMark> = emptyList(),
    /**
     * Waveform for display: one column per [BAND_COLUMN_MS], each packed as
     * low << 16 | mid << 8 | high, 0..255 relative to the window's loudest band.
     */
    val bands: List<Int> = emptyList(),
    /** Andamento del volume ([Envelope]), per riconoscere questo pezzo mentre suona. */
    val envelopeStart: Long = 0L,
    val envelope: String = "",
) {
    fun envelope(): Envelope? = Envelope.decode(envelopeStart, envelope)

    /** Il brano da [ms] per [spanMs] è pieno (bassi e medi vicini ai momenti più forti del pezzo), non solo più forte di prima. */
    fun isFullAt(ms: Double, spanMs: Double): Boolean {
        val from = ((ms - startMs) / BAND_COLUMN_MS).toInt().coerceIn(0, bands.size)
        val to = ((ms + spanMs - startMs) / BAND_COLUMN_MS).toInt().coerceIn(from, bands.size)
        // senza la forma d'onda non si può dire: ci si fida del cambio di livello
        if (to - from < 5) return true
        fun close(shift: Int, dropDb: Double): Boolean {
            val loud = bands.map { it shr shift and 255 }.sorted()[(bands.size * 0.9).toInt().coerceAtMost(bands.lastIndex)]
            return (from until to).sumOf { bands[it] shr shift and 255 } / (to - from).toDouble() >= loud - dropDb * 255 / 48
        }
        return close(16, 7.0) && close(8, 9.0)
    }
}

@Serializable
/** [shiftDb] > 0: the next 4 bars are louder (a drop or chorus); < 0: a breakdown or outro. */
data class PhraseMark(val ms: Long, val shiftDb: Float)

const val BAND_COLUMN_MS = 100

/**
 * Tempo, beat phase, bar phase, key and level contour from decoded mono PCM.
 * Pure Kotlin on purpose: every number the planner trusts can be checked in a
 * JVM test against synthetic audio with a known answer.
 */
object TrackAnalyzer {
    private const val ONSET_FFT = 512
    private const val HOP = 128
    private const val CHROMA_FFT = 4096
    private const val MIN_BPM = 70.0
    private const val MAX_BPM = 180.0
    // Sonara, modalità DJ: musica da ballo, così non legge 87 al posto di 130
    private const val DJ_MIN_BPM = 100.0
    private const val DJ_MAX_BPM = 175.0
    private const val CHUNK_SECONDS = 30
    private const val LONG_WINDOW_SECONDS = 45
    private const val BASS_CUTOFF_HZ = 150.0
    private const val MIN_ANALYSIS_SECONDS = 6
    private const val SILENCE_FLOOR_DB = -50.0
    private const val SILENCE_BELOW_PEAK_DB = 35.0
    private const val PHRASE_SPAN = 4
    private const val PHRASE_MIN_DB = 2.0
    private const val BAND_RANGE_DB = 48.0
    /** Quanto deve essere più forte la cassa dall'altra parte per spostare la griglia di mezzo battito. */
    private const val KICK_SIDE_RATIO = 1.3
    /** Corpo, attacco in basso, suono intero, durata corta (vedi [kickMargin]). */
    private val KICK_WEIGHTS = doubleArrayOf(1.8, 1.9, 1.5, 2.6)
    /** Mixxx: quanta parte del pezzo deve avere un tempo regolare perché il suo parere conti. */
    private const val MIN_STEADY = 0.6
    private const val SAME_TEMPO = 0.006
    /** Sopra questa sicurezza il pettine non si fa correggere. */
    private const val SURE_ALONE = 0.75
    private const val SECTION_WEIGHT = 1.5
    private const val SNARE_WEIGHT = 1.0

    fun analyze(pcm: FloatArray, sampleRate: Int, startMs: Double, dj: Boolean = false): WindowAnalysis =
        read(pcm, sampleRate, startMs, dj).analysis

    /** Come [analyze], ma si può correggere con quello che si sa dell'altro capo del brano ([TwoEnds]). */
    internal fun read(pcm: FloatArray, sampleRate: Int, startMs: Double, dj: Boolean = false): Reading {
        val sound = Sound(pcm.size, sampleRate, startMs, dj, onsetFrames(pcm, sampleRate))
        if (pcm.size < sampleRate * MIN_ANALYSIS_SECONDS) return Reading(sound, null, describe(pcm, sound, null, null))
        val fit = secondOpinion(sound, fitGrid(sound.onsets, sound.framesPerSecond, dj, null), MixxxBeats.tempo(pcm, sampleRate))
        return Reading(sound, fit, describe(pcm, sound, fit, estimateKey(pcm, sampleRate)))
    }

    /** Un capo del brano letto: l'analisi, più quanto è sicura la scelta del battito e della battuta. */
    internal class Reading(private val sound: Sound, private val fit: GridFit?, val analysis: WindowAnalysis) {
        val grid: BeatGrid? get() = analysis.grid
        /** Quanto il battito scelto somiglia a una cassa più di quello a metà strada (0 = pari). */
        val side: Double get() = fit?.side ?: 0.0
        /** Peso di ognuno dei quattro battiti come inizio della battuta, da quello scelto in poi (somma 1). */
        val bars: DoubleArray get() = fit?.bars ?: DoubleArray(BeatGrid.BEATS_PER_BAR)

        /** Riletto col tempo dell'altro capo. */
        fun at(bpm: Double): Reading = with(fitGrid(sound.onsets, sound.framesPerSecond, sound.dj, bpm))

        /** Stesso tempo, ma il battito è quello a metà strada. */
        fun otherSide(): Reading = fit?.let { with(gridAt(sound.onsets, sound.framesPerSecond, it.period, it.confidence, flip = !it.flipped)?.sure(it.confidence)) } ?: this

        /** L'inizio della battuta è [beats] battiti più avanti. */
        fun turned(beats: Int): Reading {
            val old = fit ?: return this
            val by = beats.mod(BeatGrid.BEATS_PER_BAR)
            if (by == 0) return this
            return with(GridFit(old.bpm, old.period, old.downbeatFrame + by * old.period, old.confidence, old.barConfidence, old.side,
                DoubleArray(BeatGrid.BEATS_PER_BAR) { old.bars[(it + by) % BeatGrid.BEATS_PER_BAR] }, old.flipped))
        }

        private fun with(next: GridFit?): Reading {
            val grid = next?.let { sound.grid(it) }
            return Reading(sound, next, analysis.copy(grid = grid, phrases = sound.phrases(grid)))
        }
    }

    internal class Sound(val samples: Int, val sampleRate: Int, val startMs: Double, val dj: Boolean, val onsets: Onsets) {
        val framesPerSecond = sampleRate.toDouble() / HOP
        val frameMs = HOP * 1000.0 / sampleRate
        fun centerMs(frame: Double) = startMs + (frame * HOP + ONSET_FFT / 2) * 1000.0 / sampleRate

        // Flux jumps when a hit enters the window's tail, not its centre; reading
        // onsets at the centre put every beat ~17 ms early.
        fun grid(fit: GridFit) = BeatGrid(
            bpm = fit.bpm.toFloat(),
            downbeatMs = startMs + (fit.downbeatFrame * HOP + ONSET_FFT * 7 / 8) * 1000.0 / sampleRate,
            confidence = fit.confidence.toFloat(),
            barConfidence = fit.barConfidence.toFloat(),
        )

        fun phrases(grid: BeatGrid?): List<PhraseMark> = grid?.let { phraseMarks(it, onsets, frameMs, centerMs(0.0)) }.orEmpty()
    }

    /**
     * Il pettine e il metodo di Mixxx sbagliano in casi diversi (terzine, bassi in levare, cassa spezzata): se dicono
     * lo stesso tempo è quello giusto anche quando il pettine da solo era incerto; se no vince chi è più sicuro.
     */
    private fun secondOpinion(sound: Sound, own: GridFit?, other: MixxxBeats.Tempo?): GridFit? {
        if (other == null || other.steady < MIN_STEADY) return own
        val same = own != null && listOf(0.5, 1.0, 2.0).any { abs(own.bpm / other.bpm / it - 1.0) < SAME_TEMPO }
        if (same) return own?.sure(0.6 + 0.3 * other.steady)
        if (own != null && own.confidence >= SURE_ALONE) return own
        return fitGrid(sound.onsets, sound.framesPerSecond, sound.dj, other.bpm)?.sure(0.6 + 0.2 * other.steady) ?: own
    }

    private fun describe(pcm: FloatArray, sound: Sound, fit: GridFit?, key: Pair<String, Float>?): WindowAnalysis {
        val sampleRate = sound.sampleRate
        val startMs = sound.startMs
        val onsets = sound.onsets
        val frameMs = sound.frameMs
        val frameCenterMs = sound::centerMs
        val endMs = startMs + pcm.size * 1000.0 / sampleRate
        val level = LevelContour(onsets.rmsDb, frameMs)
        val audibleStart = level.firstAudible()?.let { frameCenterMs(it.toDouble()).toLong() }
        val audibleEnd = level.lastAudible()?.let { frameCenterMs(it.toDouble()).toLong() }
        val grid = fit?.let(sound::grid)
        val fadeStartFrame = level.fadeOutStart()
        val envelope = Envelope.of(pcm, sampleRate, startMs)
        return WindowAnalysis(
            startMs = startMs.toLong(),
            endMs = endMs.toLong(),
            grid = grid,
            camelotKey = key?.first,
            keyConfidence = key?.second ?: 0f,
            audibleStartMs = audibleStart,
            audibleEndMs = audibleEnd,
            ending = when {
                fadeStartFrame != null -> EndingStyle.FADE_OUT
                level.endsCold() -> EndingStyle.COLD
                else -> EndingStyle.NATURAL
            },
            fadeStartMs = fadeStartFrame?.let { frameCenterMs(it.toDouble()).toLong() },
            intro = if (level.startsCold()) IntroStyle.COLD else IntroStyle.BUILD,
            phrases = sound.phrases(grid),
            bands = bandColumns(onsets.bandEnergy, frameMs),
            envelopeStart = envelope.firstBlock,
            envelope = envelope.encode(),
        )
    }

    internal class Onsets(
        val novelty: FloatArray,
        val bassNovelty: FloatArray,
        /** Ampiezza a 20-130 Hz, a 130-400 Hz e in tutto, e attacchi sotto i 130 Hz: insieme distinguono la cassa. */
        val sub: FloatArray,
        val punch: FloatArray,
        val whole: FloatArray,
        val lowFlux: FloatArray,
        val rmsDb: FloatArray,
        /** Per frame: low (< 200 Hz), mid, high (> 2 kHz) linear energy. */
        val bandEnergy: Array<DoubleArray>,
    ) {
        fun part(from: Int, until: Int) = Onsets(
            novelty.copyOfRange(from, until), bassNovelty.copyOfRange(from, until),
            sub.copyOfRange(from, until), punch.copyOfRange(from, until), whole.copyOfRange(from, until), lowFlux.copyOfRange(from, until),
            rmsDb.copyOfRange(from, until), Array(bandEnergy.size) { bandEnergy[it].copyOfRange(from, until) },
        )
    }

    /** Livello efficace di bassi, tutto e acuti in ognuno dei battiti che cominciano ai [frames] dati. */
    private fun beatBands(onsets: Onsets, frames: List<Double>): List<DoubleArray> {
        val size = onsets.rmsDb.size
        return List(frames.size) { i ->
            val from = frames[i].toInt().coerceIn(0, size - 1)
            val step = if (i + 1 < frames.size) frames[i + 1] - frames[i] else frames[i] - frames[i - 1]
            val until = (frames[i] + step).toInt().coerceIn(from + 1, size)
            var low = 0.0
            var all = 0.0
            var high = 0.0
            for (k in from until until) {
                low += onsets.bandEnergy[0][k]
                high += onsets.bandEnergy[2][k]
                all += Math.pow(10.0, onsets.rmsDb[k] / 10.0)
            }
            val n = until - from
            doubleArrayOf(sqrt(low / n), sqrt(all / n), sqrt(high / n))
        }
    }

    /**
     * Inizi delle parti ([TrackParts]) con quanto sale o scende il suono. Se il volume resta uguale ma entra o esce
     * la cassa (la banda bassa), conta quella, con meno peso.
     */
    private fun phraseMarks(grid: BeatGrid, onsets: Onsets, frameMs: Double, firstMs: Double): List<PhraseMark> {
        if (onsets.rmsDb.isEmpty()) return emptyList()
        val lastMs = firstMs + (onsets.rmsDb.size - 1) * frameMs
        val start = grid.downbeatAtOrAfter(firstMs)
        val beats = generateSequence(start) { it + grid.beatMs }.takeWhile { it + grid.beatMs <= lastMs }.toList()
        if (beats.size < 4 * BeatGrid.BEATS_PER_BAR) return emptyList()
        val raw = beatBands(onsets, beats.map { (it - firstMs) / frameMs })
        val span = PHRASE_SPAN * BeatGrid.BEATS_PER_BAR
        fun shift(band: Int, at: Int): Double {
            fun db(from: Int, to: Int): Double = 20.0 * log10((from until to).sumOf { raw[it][band] } / (to - from) + 1e-6)
            return db(at, minOf(raw.size, at + span)) - db(maxOf(0, at - span), at)
        }
        return TrackParts.boundaries(TrackParts.normalize(raw)).mapNotNull { bar ->
            val at = bar * BeatGrid.BEATS_PER_BAR
            val total = shift(1, at)
            val low = (shift(0, at) / 2).coerceIn(-6.0, 6.0)
            val value = if (abs(total) >= PHRASE_MIN_DB) total else low
            if (abs(value) >= PHRASE_MIN_DB) PhraseMark(beats[at].toLong(), value.toFloat()) else null
        }
    }

    private fun bandColumns(bandEnergy: Array<DoubleArray>, frameMs: Double): List<Int> {
        // Columns by time, not by whole frames: 9 frames are 104.5 ms at 11 kHz,
        // which drifted the drawn waveform ~2 s across a window.
        val frames = bandEnergy[0].size
        val columns = (frames * frameMs / BAND_COLUMN_MS).toInt()
        if (columns == 0) return emptyList()
        val sums = Array(3) { DoubleArray(columns) }
        val counts = IntArray(columns)
        for (frame in 0 until frames) {
            val column = (frame * frameMs / BAND_COLUMN_MS).toInt()
            if (column >= columns) break
            counts[column]++
            for (band in 0 until 3) sums[band][column] += bandEnergy[band][frame]
        }
        val db = Array(3) { band ->
            DoubleArray(columns) { column -> 10.0 * log10(sums[band][column] / counts[column].coerceAtLeast(1) + 1e-12) }
        }
        val top = db.maxOf { it.max() }
        return List(columns) { column ->
            var packed = 0
            for (band in 0 until 3) {
                val value = ((db[band][column] - (top - BAND_RANGE_DB)) / BAND_RANGE_DB * 255).roundToInt().coerceIn(0, 255)
                packed = packed or (value shl (16 - band * 8))
            }
            packed
        }
    }

    /** Log-magnitude spectral flux (all bins and the kick band), plus per-frame RMS. */
    private fun onsetFrames(pcm: FloatArray, sampleRate: Int): Onsets {
        val count = if (pcm.size < ONSET_FFT) 0 else (pcm.size - ONSET_FFT) / HOP + 1
        val novelty = FloatArray(count)
        val bass = FloatArray(count)
        val rmsDb = FloatArray(count)
        val bandEnergy = Array(3) { DoubleArray(count) }
        val sub = FloatArray(count)
        val punch = FloatArray(count)
        val whole = FloatArray(count)
        val lowFlux = FloatArray(count)
        val subBin = (130.0 * ONSET_FFT / sampleRate).toInt()
        val punchBin = (400.0 * ONSET_FFT / sampleRate).toInt()
        val lowBin = (200.0 * ONSET_FFT / sampleRate).toInt()
        val highBin = (2_000.0 * ONSET_FFT / sampleRate).toInt()
        val window = hann(ONSET_FFT)
        val re = DoubleArray(ONSET_FFT)
        val im = DoubleArray(ONSET_FFT)
        val previous = DoubleArray(ONSET_FFT / 2)
        var previousBassEnergy = 0.0
        val bassBin = (BASS_CUTOFF_HZ * ONSET_FFT / sampleRate).toInt().coerceAtLeast(1)
        for (frame in 0 until count) {
            val offset = frame * HOP
            var energy = 0.0
            for (i in 0 until ONSET_FFT) {
                val sample = pcm[offset + i].toDouble()
                energy += sample * sample
                re[i] = sample * window[i]
                im[i] = 0.0
            }
            rmsDb[frame] = (10.0 * log10(energy / ONSET_FFT + 1e-12)).toFloat()
            fft(re, im)
            var flux = 0.0
            var bassEnergy = 0.0
            var subEnergy = 0.0
            var punchEnergy = 0.0
            var lowRise = 0.0
            var allEnergy = 0.0
            for (bin in 1 until ONSET_FFT / 2) {
                val linear = hypot(re[bin], im[bin])
                val magnitude = ln(1.0 + 1_000.0 * linear)
                val rise = magnitude - previous[bin]
                if (frame > 0 && rise > 0) {
                    flux += rise
                    if (bin <= subBin) lowRise += rise
                }
                previous[bin] = magnitude
                val power = linear * linear
                allEnergy += power
                if (bin <= bassBin) bassEnergy += power
                if (bin <= subBin) subEnergy += power else if (bin <= punchBin) punchEnergy += power
                bandEnergy[if (bin <= lowBin) 0 else if (bin <= highBin) 1 else 2][frame] += power
            }
            novelty[frame] = flux.toFloat()
            sub[frame] = sqrt(subEnergy).toFloat()
            punch[frame] = sqrt(punchEnergy).toFloat()
            whole[frame] = sqrt(allEnergy).toFloat()
            lowFlux[frame] = lowRise.toFloat()
            // Kick detection wants linear energy: log flux makes a snare's
            // broadband noise rise as much in the bass bins as a kick does.
            bass[frame] = (bassEnergy - previousBassEnergy).coerceAtLeast(0.0).toFloat()
            previousBassEnergy = bassEnergy
        }
        return Onsets(adaptiveThreshold(novelty), adaptiveThreshold(bass), sub, punch, whole, lowFlux, rmsDb, bandEnergy)
    }

    /** Removes the local mean so sustained loud passages do not read as onsets. */
    private fun adaptiveThreshold(signal: FloatArray, radius: Int = 16): FloatArray {
        val out = FloatArray(signal.size)
        var sum = 0.0
        var lo = 0
        var hi = -1
        for (i in signal.indices) {
            while (hi < minOf(signal.lastIndex, i + radius)) sum += signal[++hi]
            while (lo < i - radius) sum -= signal[lo++]
            val mean = sum / (hi - lo + 1)
            out[i] = (signal[i] - mean).coerceAtLeast(0.0).toFloat()
        }
        return out
    }

    internal class GridFit(
        val bpm: Double, val period: Double, val downbeatFrame: Double, val confidence: Double, val barConfidence: Double,
        val side: Double, val bars: DoubleArray, val flipped: Boolean,
    ) {
        fun sure(atLeast: Double) = GridFit(bpm, period, downbeatFrame, maxOf(confidence, atLeast), barConfidence, side, bars, flipped)
    }

    /**
     * Sonara: su finestre lunghe (modalità DJ) il tempo si misura a pezzi di
     * 30 s, dove le pause senza battito pesano poco, poi si affina su tutta la
     * finestra: con un passo dello 0,1% su due minuti i battiti finirebbero fuori.
     */
    private fun fitGrid(onsets: Onsets, framesPerSecond: Double, dj: Boolean, hintBpm: Double?): GridFit? {
        val novelty = onsets.novelty
        val fallback = { fitSection(onsets, 0, novelty.size, framesPerSecond, dj, hintBpm) }
        if (novelty.size <= framesPerSecond * LONG_WINDOW_SECONDS) return fallback()
        val length = (framesPerSecond * CHUNK_SECONDS).toInt()
        val fits = (0..novelty.size - length step length / 2).mapNotNull { from ->
            fitSection(onsets, from, from + length, framesPerSecond, dj, hintBpm)
        }.filter { it.confidence >= 0.6 }.sortedBy { it.bpm }
        val median = fits.getOrNull(fits.size / 2)?.bpm ?: return fallback()
        val agreeing = fits.filter { abs(it.bpm / median - 1.0) <= 0.01 }
        if (agreeing.size < 2) return fallback()
        val coarse = 60.0 * framesPerSecond / agreeing.map { it.bpm }.average()
        var period = coarse
        var bestScore = -1.0
        for (step in -60..60) {
            val candidate = coarse * (1.0 + step / 10_000.0)
            val score = bestPhase(novelty, candidate, 0, novelty.size).second
            if (score > bestScore) {
                bestScore = score
                period = candidate
            }
        }
        return gridAt(onsets, framesPerSecond, period, agreeing.map { it.confidence }.average())
    }

    private fun fitSection(
        all: Onsets, from: Int, until: Int, framesPerSecond: Double, dj: Boolean, hintBpm: Double?,
    ): GridFit? {
        val onsets = if (from == 0 && until == all.novelty.size) all else all.part(from, until)
        val novelty = onsets.novelty
        val bass = onsets.bassNovelty
        if (novelty.size < framesPerSecond * MIN_ANALYSIS_SECONDS || novelty.all { it == 0f }) return null
        // il tempo dell'altro capo del brano, se noto: basta affinarlo
        val coarse = hintBpm?.let { 60.0 * framesPerSecond / it } ?: coarsePeriod(novelty, framesPerSecond, dj) ?: return null
        // Fine tempo: the comb that collects the most onset energy within +-3 %.
        var bestPeriod = coarse
        var bestScore = -1.0
        var step = -30
        while (step <= 30) {
            val period = coarse * (1.0 + step / 1_000.0)
            val score = bestPhase(novelty, period, 0, novelty.size).second
            if (score > bestScore) {
                bestScore = score
                bestPeriod = period
            }
            step++
        }
        // Sonara: passi dello 0,1% lasciano scivolare la griglia di 20 ms in 40 s; con 0,01% resta sulle casse fino in fondo.
        val rough = bestPeriod
        for (fine in -10..10) {
            val period = rough * (1.0 + fine / 10_000.0)
            val score = bestPhase(novelty, period, 0, novelty.size).second
            if (score > bestScore) {
                bestScore = score
                bestPeriod = period
            }
        }
        return gridAt(onsets, framesPerSecond, if (hintBpm != null) bestPeriod else notTwoThirds(bass, bestPeriod, framesPerSecond, dj), null)
    }

    /** Griglia col periodo dato; [measured] è l'affidabilità già misurata sui pezzi, [flip] sceglie l'altro mezzo battito. */
    private fun gridAt(onsets: Onsets, framesPerSecond: Double, period: Double, measured: Double?, flip: Boolean = false): GridFit? {
        val novelty = onsets.novelty
        val bass = onsets.bassNovelty
        val (phase, side) = kickPhase(onsets, period, flip)
        val beats = generateSequence(phase) { it + period }.takeWhile { it < novelty.size - 1 }.toList()
        if (beats.size < 16) return null

        val half = novelty.size / 2
        val (firstHalf, firstScore) = bestPhase(novelty, period, 0, half)
        val (secondHalf, secondScore) = bestPhase(novelty, period, half, novelty.size)
        val drift = abs(wrap(firstHalf - secondHalf, period))
        // Sonara: una metà può agganciare la cassa e l'altra il piatto in levare (mezzo battito esatto): il tempo è
        // comunque lo stesso. E una metà quasi senza colpi (un break) non dice niente.
        val quietHalf = minOf(firstScore, secondScore) < maxOf(firstScore, secondScore) * 0.35
        val stable = quietHalf || minOf(drift, period / 2 - drift) <= period * 0.08
        // Random onsets still put a +-1 frame hit near ~30 % of any grid.
        var confidence = measured ?: run {
            // il tempo è sicuro se torna regolare la cassa, oppure il piatto in levare, anche quando uno copre l'altro
            val offBeats = beats.map { it + period / 2 }.filter { it < novelty.size - 1 }
            val rate = maxOf(beatHitRate(novelty, beats), beatHitRate(novelty, offBeats), beatHitRate(bass, beats))
            ((rate - 0.3) / 0.6).coerceIn(0.0, 1.0)
        }
        if (!stable) confidence *= 0.5

        // Bar phase: the beat slot carrying the most kick energy starts the bar.
        val slotScores = barScores(novelty, bass, beats, onsets)
        val ranked = slotScores.indices.sortedByDescending { slotScores[it] }
        val top = slotScores[ranked[0]]
        val barConfidence = if (top <= 0.0) 0.0 else ((top - slotScores[ranked[1]]) / top).coerceIn(0.0, 1.0)
        val total = slotScores.sum()
        return GridFit(
            bpm = 60.0 * framesPerSecond / period,
            period = period,
            downbeatFrame = beats[ranked[0]],
            confidence = confidence,
            barConfidence = barConfidence,
            side = side,
            bars = DoubleArray(slotScores.size) { if (total <= 0.0) 0.25 else slotScores[(it + ranked[0]) % slotScores.size] / total },
            flipped = flip,
        )
    }

    /**
     * Sonara: nella musica da ballo il piatto in levare fa più «rumore» della cassa e il pettine si aggancia lì,
     * mezzo battito fuori. Tra i due punti decide chi somiglia di più a una cassa ([kickMargin]); poi si affina sul
     * colpo vero. Ridà anche di quanto ha vinto.
     */
    private fun kickPhase(onsets: Onsets, period: Double, flip: Boolean): Pair<Double, Double> {
        val novelty = onsets.novelty
        val phase = bestPhase(novelty, period, 0, novelty.size).first
        val across = (phase + period / 2) % period
        var other = across
        var bestScore = -1.0
        var shift = -period / 8
        while (shift <= period / 8) {
            val candidate = (across + shift + period) % period
            val score = comb(novelty, candidate, period)
            if (score > bestScore) {
                bestScore = score
                other = candidate
            }
            shift += 0.5
        }
        val margin = kickMargin(onsets, phase, other, period)
        val keep = (margin >= 0) != flip
        return if (keep) phase to margin else other to -margin
    }

    /**
     * Di quanto i colpi in [phase] somigliano a una cassa più di quelli in [other] (positivo = sì). La cassa ha corpo
     * (130-400 Hz), attacca in basso e si spegne subito; il basso in levare resta, il piatto è solo in alto. I pesi
     * vengono da musica vera e ritmi costruiti: azzecca il battito nel 93% dei pezzi, la sola banda bassa nel 73%.
     */
    private fun kickMargin(onsets: Onsets, phase: Double, other: Double, period: Double): Double {
        val mine = hits(onsets, phase, period) ?: return 0.0
        val theirs = hits(onsets, other, period) ?: return 0.0
        return KICK_WEIGHTS.indices.sumOf { KICK_WEIGHTS[it] * ln((mine[it] + 1e-6) / (theirs[it] + 1e-6)).coerceIn(-1.0, 1.0) }
    }

    /** Media dei colpi in quel punto del battito: corpo, attacco in basso, suono intero, quanto si spegne in fretta. */
    private fun hits(onsets: Onsets, phase: Double, period: Double): DoubleArray? {
        val sum = DoubleArray(5)
        var count = 0
        var frame = phase
        while (frame < onsets.novelty.size - 30) {
            val at = frame.toInt()
            if (at > 4) {
                sum[0] += rise(onsets.punch, at)
                sum[1] += highest(onsets.lowFlux, at - 1, at + 3)
                sum[2] += rise(onsets.whole, at)
                sum[3] += highest(onsets.sub, at, at + 4)
                for (i in at + 9..at + 13) sum[4] += onsets.sub[i] / 5.0
                count++
            }
            frame += period
        }
        if (count == 0) return null
        return doubleArrayOf(sum[0] / count, sum[1] / count, sum[2] / count, sum[3] / (sum[4] + 1e-9))
    }

    /** Di quanto sale il segnale attorno ad [at]. */
    private fun rise(signal: FloatArray, at: Int): Double =
        (highest(signal, at - 1, at + 4) - (signal[at - 3] + signal[at - 4]) / 2.0).coerceAtLeast(0.0)

    private fun highest(signal: FloatArray, from: Int, to: Int): Double {
        var top = signal[from]
        for (i in from + 1..to) if (signal[i] > top) top = signal[i]
        return top.toDouble()
    }

    /**
     * Cassa e piatto in levare tornano regolari anche ogni battito e mezzo, e il tempo può uscire 2/3 di quello vero.
     * Solo col tempo giusto però ogni battito trova la cassa.
     */
    private fun notTwoThirds(bass: FloatArray, period: Double, framesPerSecond: Double, dj: Boolean): Double {
        val shortest = 60.0 * framesPerSecond / (if (dj) DJ_MAX_BPM else MAX_BPM)
        val longest = 60.0 * framesPerSecond / (if (dj) DJ_MIN_BPM else MIN_BPM)
        val own = kickScore(bass, period)
        val better = listOf(period * 2 / 3, period * 3 / 2).filter { it in shortest..longest }.maxByOrNull { kickScore(bass, it) } ?: return period
        return if (kickScore(bass, better) > own * KICK_SIDE_RATIO) better else period
    }

    private fun kickScore(bass: FloatArray, period: Double): Double {
        var best = 0.0
        var phase = 0.0
        while (phase < period) {
            best = maxOf(best, combPeak(bass, phase, period))
            phase += 1.0
        }
        return best
    }

    private fun comb(signal: FloatArray, phase: Double, period: Double): Double {
        var sum = 0.0
        var count = 0
        var frame = phase
        while (frame < signal.size - 1) {
            sum += interpolate(signal, frame)
            count++
            frame += period
        }
        return if (count == 0) 0.0 else sum / count
    }

    private fun combPeak(signal: FloatArray, phase: Double, period: Double): Double {
        var sum = 0.0
        var count = 0
        var frame = phase
        while (frame < signal.size - 1) {
            // il colpo in banda bassa può arrivare un paio di passi dopo l'attacco
            sum += maxOf(peakNear(signal, frame), peakNear(signal, frame + 2))
            count++
            frame += period
        }
        return if (count == 0) 0.0 else sum / count
    }

    /**
     * Punteggio di ognuno dei quattro battiti come inizio della battuta. Con la cassa su tutti i battiti l'accento
     * non basta: contano anche il rullante (cade su 2 e 4) e i cambi di sezione (cadono sul primo battito).
     */
    private fun barScores(novelty: FloatArray, bass: FloatArray, beats: List<Double>, sections: Onsets): DoubleArray {
        val n = BeatGrid.BEATS_PER_BAR
        val kick = DoubleArray(n)
        val all = DoubleArray(n)
        beats.forEachIndexed { index, frame ->
            kick[index % n] += peakNear(bass, frame)
            all[index % n] += peakNear(novelty, frame)
        }
        if (kick.max() <= 0.0) return kick
        val change = if (beats.size < 4 * n) DoubleArray(n)
            else TrackParts.barStrength(TrackParts.normalize(beatBands(sections, beats)))
        val top = kick.max()
        val loud = all.sum().coerceAtLeast(1e-9)
        val changes = change.sum()
        return DoubleArray(n) { s ->
            val snare = (all[(s + 1) % n] + all[(s + 3) % n] - all[s] - all[(s + 2) % n]) / loud
            (kick[s] / top + SNARE_WEIGHT * snare + (if (changes > 0) SECTION_WEIGHT * change[s] / changes else 0.0)).coerceAtLeast(0.0)
        }
    }

    /** Autocorrelation peak under a log-normal tempo prior centred on 120 BPM (resolves half/double time). */
    private fun coarsePeriod(novelty: FloatArray, framesPerSecond: Double, dj: Boolean): Double? {
        val minLag = floor(60.0 * framesPerSecond / (if (dj) DJ_MAX_BPM else MAX_BPM)).toInt().coerceAtLeast(2)
        val maxLag = ceil(60.0 * framesPerSecond / (if (dj) DJ_MIN_BPM else MIN_BPM)).toInt()
        if (maxLag + 2 >= novelty.size) return null
        val weighted = DoubleArray(maxLag + 2)
        // Sonara: i colpi durano un passo solo; senza allargarli un tempo che cade tra due passi interi perde
        // contro uno sbagliato di 2/3 che ci cade giusto (138 BPM letti come 92).
        val wide = FloatArray(novelty.size) { i ->
            0.25f * novelty[maxOf(0, i - 1)] + 0.5f * novelty[i] + 0.25f * novelty[minOf(novelty.lastIndex, i + 1)]
        }
        for (lag in minLag - 1..maxLag + 1) {
            var sum = 0.0
            for (t in 0 until wide.size - lag) sum += wide[t] * wide[t + lag]
            val bpm = 60.0 * framesPerSecond / lag
            val octaves = log2(bpm / (if (dj) 125.0 else 120.0))
            weighted[lag] = sum / (novelty.size - lag) * exp(-0.5 * octaves * octaves)
        }
        var best = minLag
        for (lag in minLag..maxLag) if (weighted[lag] > weighted[best]) best = lag
        if (weighted[best] <= 0.0) return null
        // Parabolic interpolation between neighbouring lags.
        val left = weighted[best - 1]
        val right = weighted[best + 1]
        val denominator = left - 2 * weighted[best] + right
        val offset = if (denominator == 0.0) 0.0 else (0.5 * (left - right) / denominator).coerceIn(-0.5, 0.5)
        return best + offset
    }

    /** Phase (frames, within one period) whose comb collects the most onset energy, and that mean energy. */
    private fun bestPhase(novelty: FloatArray, period: Double, from: Int, until: Int): Pair<Double, Double> {
        var bestPhase = 0.0
        var bestScore = -1.0
        var phase = 0.0
        while (phase < period) {
            var sum = 0.0
            var count = 0
            var frame = from + phase
            while (frame < until - 1) {
                sum += interpolate(novelty, frame)
                count++
                frame += period
            }
            val score = if (count == 0) 0.0 else sum / count
            if (score > bestScore) {
                bestScore = score
                bestPhase = from + phase
            }
            phase += 0.5
        }
        // Report the phase relative to frame 0 so the halves are comparable.
        return (bestPhase % period) to bestScore
    }

    private fun beatHitRate(novelty: FloatArray, beats: List<Double>): Double {
        val sorted = novelty.sortedArray()
        val threshold = sorted[(sorted.size * 0.9).toInt().coerceAtMost(sorted.lastIndex)]
        if (threshold <= 0f) return 0.0
        return beats.count { peakNear(novelty, it) > threshold }.toDouble() / beats.size
    }

    private fun peakNear(signal: FloatArray, frame: Double): Double {
        val center = frame.roundToInt()
        var peak = 0f
        for (i in center - 1..center + 1) if (i in signal.indices && signal[i] > peak) peak = signal[i]
        return peak.toDouble()
    }

    private fun interpolate(signal: FloatArray, position: Double): Double {
        val index = position.toInt()
        if (index < 0 || index + 1 >= signal.size) return 0.0
        val fraction = position - index
        return signal[index] * (1 - fraction) + signal[index + 1] * fraction
    }

    private fun wrap(value: Double, period: Double): Double {
        var wrapped = value % period
        if (wrapped > period / 2) wrapped -= period
        if (wrapped < -period / 2) wrapped += period
        return wrapped
    }

    // Krumhansl-Kessler key profiles, index = interval above the tonic.
    private val MAJOR = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

    /** Camelot code and 0..1 confidence from a per-frame-normalised chromagram. */
    private fun estimateKey(pcm: FloatArray, sampleRate: Int): Pair<String, Float>? {
        val chroma = DoubleArray(12)
        val window = hann(CHROMA_FFT)
        val re = DoubleArray(CHROMA_FFT)
        val im = DoubleArray(CHROMA_FFT)
        val frameChroma = DoubleArray(12)
        val pitchClassOfBin = IntArray(CHROMA_FFT / 2) { bin ->
            val hz = bin.toDouble() * sampleRate / CHROMA_FFT
            if (hz < 65.0 || hz > 2_100.0) -1 else ((12.0 * log2(hz / 440.0)).roundToInt() + 9).mod(12)
        }
        var offset = 0
        while (offset + CHROMA_FFT <= pcm.size) {
            for (i in 0 until CHROMA_FFT) {
                re[i] = pcm[offset + i] * window[i]
                im[i] = 0.0
            }
            fft(re, im)
            frameChroma.fill(0.0)
            for (bin in 1 until CHROMA_FFT / 2) {
                val pitchClass = pitchClassOfBin[bin]
                if (pitchClass >= 0) frameChroma[pitchClass] += hypot(re[bin], im[bin])
            }
            val total = frameChroma.sum()
            if (total > 1e-3) for (pc in 0 until 12) chroma[pc] += frameChroma[pc] / total
            offset += CHROMA_FFT / 2
        }
        if (chroma.sum() <= 0.0) return null

        data class Candidate(val code: String, val score: Double)
        val candidates = (0 until 12).flatMap { tonic ->
            listOf(false, true).mapNotNull { minor ->
                val profile = if (minor) MINOR else MAJOR
                val rotated = DoubleArray(12) { pc -> profile[(pc - tonic).mod(12)] }
                AutoMixCamelotClassifier.camelotFor(tonic, minor)?.let { Candidate(it, pearson(chroma, rotated)) }
            }
        }.sortedByDescending { it.score }
        val best = candidates.first()
        // Relative major/minor share a Camelot number and mix fine: only a different number competes.
        val number = best.code.dropLast(1)
        val rival = candidates.firstOrNull { it.code.dropLast(1) != number } ?: return null
        val confidence = if (best.score < 0.45) 0.0 else ((best.score - rival.score) / 0.1).coerceIn(0.0, 1.0)
        return best.code to confidence.toFloat()
    }

    private fun pearson(a: DoubleArray, b: DoubleArray): Double {
        val meanA = a.average()
        val meanB = b.average()
        var numerator = 0.0
        var sumA = 0.0
        var sumB = 0.0
        for (i in a.indices) {
            val da = a[i] - meanA
            val db = b[i] - meanB
            numerator += da * db
            sumA += da * da
            sumB += db * db
        }
        val denominator = sqrt(sumA * sumB)
        return if (denominator == 0.0) 0.0 else numerator / denominator
    }

    private fun hann(size: Int) = DoubleArray(size) { 0.5 - 0.5 * cos(2.0 * PI * it / size) }

    /** In-place iterative radix-2 FFT; size must be a power of two. */
    internal fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2.0 * PI / length
            val wRe = cos(angle)
            val wIm = sin(angle)
            var start = 0
            while (start < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until length / 2) {
                    val a = start + k
                    val b = a + length / 2
                    val tRe = re[b] * curRe - im[b] * curIm
                    val tIm = re[b] * curIm + im[b] * curRe
                    re[b] = re[a] - tRe
                    im[b] = im[a] - tIm
                    re[a] += tRe
                    im[a] += tIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                start += length
            }
            length = length shl 1
        }
    }

    /** Smoothed level per onset frame, for silence trimming and ending shape. */
    private class LevelContour(private val raw: FloatArray, frameMs: Double) {
        private val framesPerSecond = 1000.0 / frameMs
        private val smoothed: DoubleArray
        private val reference: Double
        private val floor: Double

        init {
            val radius = (framesPerSecond * 0.5).toInt()
            val power = DoubleArray(raw.size) { Math.pow(10.0, raw[it] / 10.0) }
            smoothed = DoubleArray(raw.size)
            var sum = 0.0
            var lo = 0
            var hi = -1
            for (i in raw.indices) {
                while (hi < minOf(raw.lastIndex, i + radius)) sum += power[++hi]
                while (lo < i - radius) sum -= power[lo++]
                smoothed[i] = 10.0 * log10(sum / (hi - lo + 1) + 1e-12)
            }
            floor = maxOf(SILENCE_FLOOR_DB, percentile(raw.map(Float::toDouble), 0.95) - SILENCE_BELOW_PEAK_DB)
            reference = percentile(smoothed.toList(), 0.9)
        }

        private fun percentile(values: List<Double>, fraction: Double): Double {
            if (values.isEmpty()) return -120.0
            val sorted = values.sorted()
            return sorted[(sorted.size * fraction).toInt().coerceAtMost(sorted.lastIndex)]
        }

        fun firstAudible(): Int? = raw.indices.firstOrNull { raw[it] >= floor }
        fun lastAudible(): Int? = raw.indices.lastOrNull { raw[it] >= floor }

        fun startsCold(): Boolean {
            val start = firstAudible() ?: return false
            val until = minOf(smoothed.size, start + (framesPerSecond * 1.5).toInt())
            return (start until until).any { smoothed[it] >= reference - 6.0 }
        }

        fun endsCold(): Boolean {
            val end = lastAudible() ?: return false
            val from = maxOf(0, end - framesPerSecond.toInt())
            return (from..end).any { smoothed[it] >= reference - 6.0 }
        }

        /** Where a steady fade-out begins, or null if the ending is not one. */
        fun fadeOutStart(): Int? {
            val end = lastAudible() ?: return null
            val start = (end downTo 0).firstOrNull { smoothed[it] >= reference - 3.0 } ?: return null
            if ((end - start) < framesPerSecond * 4) return null
            val nearEnd = maxOf(start, end - framesPerSecond.toInt())
            if (smoothed[nearEnd] > reference - 15.0) return null
            // A fade only goes down: a passage that climbs back 3 dB is a breakdown.
            var lowest = smoothed[start]
            for (i in start..end) {
                if (smoothed[i] > lowest + 3.0) return null
                if (smoothed[i] < lowest) lowest = smoothed[i]
            }
            return start
        }
    }
}

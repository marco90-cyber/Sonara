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
    /**
     * Una voce per battuta dal primo inizio di battuta: cassa, bassi, medi e acuti in mezzi dB, impacchettati in un
     * Int. Sono livelli assoluti: [TrackMap] li confronta con i momenti pieni di tutto il brano.
     */
    val barLevels: List<Int> = emptyList(),
    /**
     * Ogni quattro battute, di quanti millisecondi i colpi veri sono dopo (+) o prima (-) della griglia. Quasi sempre
     * zero; non lo è nelle intro montate a mano e nei brani suonati dal vivo.
     */
    val barShifts: List<Int> = emptyList(),
    /** In quante battute con la cassa i colpi cadono su tutti e quattro i battiti (0..1): vicino a 1 è musica da ballo. */
    val fourFloor: Float = 0f,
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
/** Da 0 a 255 nelle colonne ci sono questi dB. */
const val BAND_RANGE_DB = 48.0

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
    /** Quanto deve essere più forte la cassa dall'altra parte per spostare la griglia di mezzo battito. */
    private const val KICK_SIDE_RATIO = 1.3
    /** Fondo alto, corpo, acuti, energia dei bassi (vedi [kickMargin]). */
    private val KICK_WEIGHTS = doubleArrayOf(1.5, 1.1, 0.65, 2.05)
    /** Mixxx: quanta parte del pezzo deve avere un tempo regolare perché il suo parere conti. */
    private const val MIN_STEADY = 0.6
    private const val SAME_TEMPO = 0.006
    private const val DOUBLE_BPM = 165f
    private const val MULTIPLE_MIN_BPM = 80.0
    private const val MULTIPLE_MAX_BPM = 180.0
    private const val MULTIPLE_WINS = 1.12
    private const val SHIFT_BEATS = 16
    private const val SHIFT_MIN_MS = 14.0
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
        /** Quanto i quattro sedicesimi, da quello scelto in poi, somigliano a una cassa rispetto allo scelto (che vale 0). */
        val sides: DoubleArray get() = fit?.sides ?: DoubleArray(4)
        /** Peso di ognuno dei quattro battiti come inizio della battuta, da quello scelto in poi (somma 1). */
        val bars: DoubleArray get() = fit?.bars ?: DoubleArray(BeatGrid.BEATS_PER_BAR)

        /** 180 BPM con la cassa un battito sì e uno no sono 90: reggaeton e hip hop si contano così. */
        val countedDouble: Boolean get() = (grid?.bpm ?: 0f) > DOUBLE_BPM && sound.beats(grid).alternate < 0.45f

        /** Riletto col tempo dell'altro capo. */
        fun at(bpm: Double): Reading = with(fitGrid(sound.onsets, sound.framesPerSecond, sound.dj, bpm))

        /** Stesso tempo, ma il battito è [quarters] sedicesimi più avanti. */
        fun shifted(quarters: Int): Reading {
            val old = fit ?: return this
            if (quarters.mod(4) == 0) return this
            return with(gridAt(sound.onsets, sound.framesPerSecond, old.period, old.confidence, (old.turn + quarters).mod(4))?.sure(old.confidence))
        }

        /** Di quanto i colpi convincono di più se la griglia si sposta di [ms] (negativo = meno). */
        fun gain(ms: Double): Double {
            val old = fit ?: return 0.0
            val here = old.downbeatFrame.mod(old.period)
            val there = (old.downbeatFrame + ms / sound.frameMs).mod(old.period)
            val mine = hits(sound.onsets, there, old.period)
            val now = hits(sound.onsets, here, old.period)
            val loud = (mine + now).maxOfOrNull { it[KICK_WEIGHTS.size] } ?: return 0.0
            return kickMargin(mine, now, loud)
        }

        /** La stessa griglia spostata di pochi millisecondi. */
        fun nudged(ms: Double): Reading {
            val old = fit ?: return this
            return with(GridFit(old.bpm, old.period, old.downbeatFrame + ms / sound.frameMs, old.confidence, old.barConfidence, old.sides, old.bars, old.turn))
        }

        /** La stessa griglia, confermata da qualcos'altro: ci si può contare almeno per [atLeast]. */
        fun sure(atLeast: Double): Reading = fit?.let { with(it.sure(atLeast)) } ?: this

        /** L'inizio della battuta è [beats] battiti più avanti. */
        fun turned(beats: Int): Reading {
            val old = fit ?: return this
            val by = beats.mod(BeatGrid.BEATS_PER_BAR)
            if (by == 0) return this
            return with(GridFit(old.bpm, old.period, old.downbeatFrame + by * old.period, old.confidence, old.barConfidence, old.sides,
                DoubleArray(BeatGrid.BEATS_PER_BAR) { old.bars[(it + by) % BeatGrid.BEATS_PER_BAR] }, old.turn))
        }

        private fun with(next: GridFit?): Reading {
            val grid = next?.let { sound.grid(it) }
            return Reading(sound, next, analysis.copy(grid = grid, phrases = sound.phrases(grid), barLevels = sound.barLevels(grid), barShifts = sound.barShifts(grid), fourFloor = sound.beats(grid).fourFloor))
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

        fun barShifts(grid: BeatGrid?): List<Int> = grid?.let { barShifts(it, onsets, sampleRate, startMs) }.orEmpty()

        fun barLevels(grid: BeatGrid?): List<Int> = grid?.let { barLevels(it, onsets, sampleRate, startMs) }.orEmpty()

        /** Come si distribuiscono i colpi di cassa nella battuta. */
        fun beats(grid: BeatGrid?): Beats = grid?.let { beats(it, onsets, sampleRate, startMs) } ?: Beats(0f, 1f)

        fun phrases(grid: BeatGrid?): List<PhraseMark> = grid?.let { phraseMarks(it, onsets, frameMs, centerMs(0.0)) }.orEmpty()
    }

    /**
     * Il pettine e il metodo di Mixxx sbagliano in casi diversi, e quasi sempre di 3/2 o 4/3 (100 invece di 150, 93
     * invece di 140). A decidere è [binary]: col tempo giusto i colpi cadono sui sedicesimi, con quello sbagliato sui
     * terzi. Su 30 brani di prova, letti a pezzi, ha sempre indicato il tempo giusto.
     */
    private fun secondOpinion(sound: Sound, own: GridFit?, other: MixxxBeats.Tempo?): GridFit? {
        val steady = other?.takeIf { it.steady >= MIN_STEADY }
        if (own == null && steady == null) return null
        val same = own != null && steady != null && listOf(0.5, 1.0, 2.0).any { abs(own.bpm / steady.bpm / it - 1.0) < SAME_TEMPO }
        val seconds = sound.framesPerSecond * 60
        val known = listOfNotNull(own?.bpm, steady?.bpm?.takeIf { !same })
        val scores = HashMap<Double, Double>()
        for (bpm in known) scores[bpm] = binary(sound.onsets.novelty, seconds / bpm)
        val trusted = known.maxBy { scores.getValue(it) }
        // un multiplo che nessuno dei due ha detto deve essere molto più convincente
        val multiple = known.flatMap { bpm -> listOf(2.0 / 3, 3.0 / 4, 4.0 / 3, 3.0 / 2).map { bpm * it } }
            .filter { it in MULTIPLE_MIN_BPM..MULTIPLE_MAX_BPM }
            .maxByOrNull { bpm -> binary(sound.onsets.novelty, seconds / bpm).also { scores[bpm] = it } }
        val best = if (multiple != null && scores.getValue(multiple) > scores.getValue(trusted) * MULTIPLE_WINS) multiple else trusted
        if (own != null && best == own.bpm) return if (same) own.sure(0.6 + 0.3 * steady!!.steady) else own
        // scelto dal confronto: ci si può contare se qualcuno l'aveva detto e i battiti sono regolari
        val sure = if (best == trusted) 0.6 + 0.25 * (steady?.steady ?: 0.0) else 0.7
        return fitGrid(sound.onsets, sound.framesPerSecond, sound.dj, best)?.sure(sure) ?: own
    }

    /** Quanto più del solito suonano i sedicesimi di un battito lungo [period], nella posizione migliore (1 = niente). */
    private fun binary(novelty: FloatArray, period: Double): Double {
        val bins = 96
        val sum = DoubleArray(bins)
        val count = IntArray(bins)
        for (i in novelty.indices) {
            val at = i / period
            val bin = ((at - kotlin.math.floor(at)) * bins).toInt().coerceAtMost(bins - 1)
            sum[bin] += novelty[i].toDouble()
            count[bin]++
        }
        val profile = DoubleArray(bins) { sum[it] / count[it].coerceAtLeast(1) }
        val mean = profile.average()
        if (mean <= 0.0) return 0.0
        // il battito conta più del levare e il levare più dei sedicesimi: una cassa da sola sta bene anche su un tempo
        // di 3/4, ma lì cade ogni volta in un punto diverso
        val weights = doubleArrayOf(1.0, 0.3, 0.6, 0.3)
        return (0 until bins).maxOf { shift ->
            (0 until 4).sumOf { q -> weights[q] * (-1..1).sumOf { profile[(shift + q * bins / 4 + it).mod(bins)] } }
        } / 3 / mean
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
            barLevels = sound.barLevels(grid),
            barShifts = sound.barShifts(grid),
            fourFloor = sound.beats(grid).fourFloor,
            envelopeStart = envelope.firstBlock,
            envelope = envelope.encode(),
        )
    }

    internal class Onsets(
        val novelty: FloatArray,
        val bassNovelty: FloatArray,
        /** Ampiezza a 20-130 Hz, a 75-130 Hz, a 130-400 Hz e sopra i 2 kHz: insieme distinguono la cassa. */
        val sub: FloatArray,
        val thump: FloatArray,
        val punch: FloatArray,
        val high: FloatArray,
        val rmsDb: FloatArray,
        /** Per frame: low (< 200 Hz), mid, high (> 2 kHz) linear energy. */
        val bandEnergy: Array<DoubleArray>,
    ) {
        fun part(from: Int, until: Int) = Onsets(
            novelty.copyOfRange(from, until), bassNovelty.copyOfRange(from, until),
            sub.copyOfRange(from, until), thump.copyOfRange(from, until), punch.copyOfRange(from, until), high.copyOfRange(from, until),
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

    /** Vedi [WindowAnalysis.barShifts]. Uno scarto vale se è netto e si ripete nel gruppo accanto: un suono solo non basta. */
    private fun barShifts(grid: BeatGrid, onsets: Onsets, sampleRate: Int, startMs: Double): List<Int> {
        val novelty = onsets.novelty
        fun frame(ms: Double) = ((ms - startMs) * sampleRate / 1000 - ONSET_FFT * 7 / 8) / HOP
        val beat = grid.beatMs * sampleRate / 1000 / HOP
        val frameMs = HOP * 1000.0 / sampleRate
        val first = frame(TrackMap.firstBar(grid, startMs))
        val groups = ((novelty.size - first) / (beat * SHIFT_BEATS)).toInt()
        if (groups < 2) return emptyList()
        val reach = (beat * 0.16 * 2).toInt()
        val found = DoubleArray(groups) { g ->
            // quanto suonano battiti e mezzi battiti spostati di mezzo frame alla volta
            fun strength(shift: Double): Double {
                var sum = 0.0
                for (k in 0 until SHIFT_BEATS * 2) {
                    val at = first + (g * SHIFT_BEATS + k / 2.0) * beat + shift
                    if (at >= 0 && at < novelty.size - 1) sum += interpolate(novelty, at)
                }
                return sum / (SHIFT_BEATS * 2)
            }
            var best = 0.0
            var top = 0.0
            for (i in -reach..reach) {
                val value = strength(i / 2.0)
                if (value > top) {
                    top = value
                    best = i / 2.0
                }
            }
            val here = maxOf(strength(-0.5), strength(0.0), strength(0.5))
            val from = (first + g * SHIFT_BEATS * beat).toInt().coerceIn(0, novelty.size - 1)
            val to = (first + (g + 1) * SHIFT_BEATS * beat).toInt().coerceIn(from + 1, novelty.size)
            var mean = 0.0
            for (i in from until to) mean += novelty[i]
            mean /= to - from
            when {
                // pochi colpi: non si può dire
                top <= mean * 2 -> Double.NaN
                top > here * 1.3 && abs(best * frameMs) >= SHIFT_MIN_MS -> best * frameMs
                else -> 0.0
            }
        }
        val sure = DoubleArray(groups) { g ->
            val near = listOfNotNull(found.getOrNull(g - 1), found.getOrNull(g + 1))
            if (found[g].isNaN() || found[g] == 0.0 || near.any { abs(it - found[g]) < SHIFT_MIN_MS }) found[g] else 0.0
        }
        // dove non si può dire vale lo scarto del gruppo sicuro più vicino, entro otto battute
        return List(groups) { g ->
            val value = if (sure[g].isNaN()) listOf(g - 1, g + 1, g - 2, g + 2).firstNotNullOfOrNull { k -> sure.getOrNull(k)?.takeIf { !it.isNaN() } } ?: 0.0 else sure[g]
            value.roundToInt()
        }
    }

    /** Vedi [WindowAnalysis.barLevels]. La cassa è quanto sale il fondo sui quattro battiti, non quanto basso c'è. */
    private fun barLevels(grid: BeatGrid, onsets: Onsets, sampleRate: Int, startMs: Double): List<Int> {
        val size = onsets.rmsDb.size
        // gli attacchi si leggono a 7/8 della finestra, come per la griglia
        fun frame(ms: Double) = ((ms - startMs) * sampleRate / 1000 - ONSET_FFT * 7 / 8) / HOP
        val beatFrames = grid.beatMs * sampleRate / 1000 / HOP
        val first = TrackMap.firstBar(grid, startMs)
        val out = ArrayList<Int>()
        var at = frame(first)
        val shifts = barShifts(grid, onsets, sampleRate, startMs)
        fun pack(value: Double): Int = ((10 * log10(value + 1e-9) + 90) * 2).roundToInt().coerceIn(0, 255)
        while (at + 4 * beatFrames <= size - 1) {
            var kick = 0.0
            var heard = 0
            for (beat in 0 until 4) {
                val k = (at + beat * beatFrames + (shifts.getOrNull(out.size / 4) ?: 0) * sampleRate / 1000.0 / HOP).roundToInt()
                // il primo battito di un brano che parte a tempo zero non ha un «prima» da confrontare
                if (k !in 4..size - 6) continue
                kick += rise(onsets.sub, k) + rise(onsets.punch, k) / 2
                heard++
            }
            val from = at.toInt().coerceIn(0, size - 1)
            val until = (at + 4 * beatFrames).toInt().coerceIn(from + 1, size)
            fun band(b: Int): Double {
                var sum = 0.0
                for (i in from until until) sum += onsets.bandEnergy[b][i]
                return sum / (until - from)
            }
            kick /= heard.coerceAtLeast(1)
            out += (pack(kick * kick) shl 24) or (pack(band(0)) shl 16) or (pack(band(1)) shl 8) or pack(band(2))
            at += 4 * beatFrames
        }
        return out
    }

    /** [alternate]: la cassa dei battiti deboli (2 e 4, o 1 e 3) rispetto agli altri: vicino a 0 si salta un battito sì e uno no. */
    internal class Beats(val fourFloor: Float, val alternate: Float)

    private fun beats(grid: BeatGrid, onsets: Onsets, sampleRate: Int, startMs: Double): Beats {
        fun frame(ms: Double) = ((ms - startMs) * sampleRate / 1000 - ONSET_FFT * 7 / 8) / HOP
        val beatFrames = grid.beatMs * sampleRate / 1000 / HOP
        val hits = ArrayList<DoubleArray>()
        var at = frame(TrackMap.firstBar(grid, startMs))
        while (at + 4 * beatFrames <= onsets.rmsDb.size - 7) {
            if (at >= 4) hits += DoubleArray(4) { b -> (at + b * beatFrames).roundToInt().let { k -> rise(onsets.sub, k) + rise(onsets.punch, k) / 2 } }
            at += 4 * beatFrames
        }
        if (hits.size < 4) return Beats(0f, 1f)
        val strong = hits.flatMap { it.toList() }.sorted().let { it[(it.size * 0.85).toInt()] }
        val played = hits.filter { bar -> bar.any { it > strong * 0.6 } }
        if (played.size < 4 || strong <= 0.0) return Beats(0f, 1f)
        val odd = played.sumOf { it[0] + it[2] }
        val even = played.sumOf { it[1] + it[3] }
        return Beats(played.count { bar -> bar.all { it > strong * 0.3 } } / played.size.toFloat(), (minOf(odd, even) / maxOf(odd, even, 1e-9)).toFloat())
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
        val thump = FloatArray(count)
        val high = FloatArray(count)
        val thumpBin = kotlin.math.ceil(75.0 * ONSET_FFT / sampleRate).toInt()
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
            var thumpEnergy = 0.0
            for (bin in 1 until ONSET_FFT / 2) {
                val linear = hypot(re[bin], im[bin])
                val magnitude = ln(1.0 + 1_000.0 * linear)
                val rise = magnitude - previous[bin]
                if (frame > 0 && rise > 0) flux += rise
                previous[bin] = magnitude
                val power = linear * linear
                if (bin <= bassBin) bassEnergy += power
                if (bin in thumpBin..subBin) thumpEnergy += power
                if (bin <= subBin) subEnergy += power else if (bin <= punchBin) punchEnergy += power
                bandEnergy[if (bin <= lowBin) 0 else if (bin <= highBin) 1 else 2][frame] += power
            }
            novelty[frame] = flux.toFloat()
            sub[frame] = sqrt(subEnergy).toFloat()
            punch[frame] = sqrt(punchEnergy).toFloat()
            thump[frame] = sqrt(thumpEnergy).toFloat()
            high[frame] = sqrt(bandEnergy[2][frame]).toFloat()
            // Kick detection wants linear energy: log flux makes a snare's
            // broadband noise rise as much in the bass bins as a kick does.
            bass[frame] = (bassEnergy - previousBassEnergy).coerceAtLeast(0.0).toFloat()
            previousBassEnergy = bassEnergy
        }
        return Onsets(adaptiveThreshold(novelty), adaptiveThreshold(bass), sub, thump, punch, high, rmsDb, bandEnergy)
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
        val sides: DoubleArray, val bars: DoubleArray, val turn: Int,
    ) {
        fun sure(atLeast: Double) = GridFit(bpm, period, downbeatFrame, maxOf(confidence, atLeast), barConfidence, sides, bars, turn)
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

    /** Griglia col periodo dato; [measured] è l'affidabilità già misurata sui pezzi, [turn] il sedicesimo da usare. */
    private fun gridAt(onsets: Onsets, framesPerSecond: Double, period: Double, measured: Double?, turn: Int = 0): GridFit? {
        val novelty = onsets.novelty
        val bass = onsets.bassNovelty
        val side = kickPhase(onsets, period, turn)
        val phase = side.phase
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
            sides = side.scores,
            bars = DoubleArray(slotScores.size) { if (total <= 0.0) 0.25 else slotScores[(it + ranked[0]) % slotScores.size] / total },
            turn = turn,
        )
    }

    /**
     * Sonara: nella musica da ballo i piatti fanno più «rumore» della cassa e il pettine si aggancia lì, mezzo battito o
     * un sedicesimo fuori. Tra i quattro sedicesimi decide chi somiglia di più a una cassa ([kickMargin]); poi si affina
     * sul colpo vero. [turn] ne sceglie un altro, contando da quello più probabile.
     */
    private fun kickPhase(onsets: Onsets, period: Double, turn: Int): Side {
        val novelty = onsets.novelty
        val phase = bestPhase(novelty, period, 0, novelty.size).first
        val phases = DoubleArray(4) { q -> if (q == 0) phase else refine(novelty, (phase + q * period / 4) % period, period) }
        val hits = Array(4) { hits(onsets, phases[it], period) }
        val loud = hits.maxOf { h -> h.maxOfOrNull { it[KICK_WEIGHTS.size] } ?: 0.0 }
        val best = (0 until 4).maxBy { q -> (0 until 4).filter { it != q }.minOf { kickMargin(hits[q], hits[it], loud) } }
        val chosen = (best + turn) % 4
        return Side(phases[chosen], DoubleArray(4) { q -> if (q == 0) 0.0 else kickMargin(hits[(chosen + q) % 4], hits[chosen], loud) })
    }

    /** [scores]: quanto ognuno dei quattro sedicesimi, da quello scelto in poi, somiglia a una cassa rispetto allo scelto. */
    private class Side(val phase: Double, val scores: DoubleArray)

    private fun refine(novelty: FloatArray, around: Double, period: Double): Double {
        var best = around
        var bestScore = -1.0
        var shift = -period / 12
        while (shift <= period / 12) {
            val candidate = (around + shift + period) % period
            val score = comb(novelty, candidate, period)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
            shift += 0.5
        }
        return best
    }

    /**
     * Di quanto i colpi di [mine] somigliano a una cassa più di quelli di [theirs] (positivo = sì). Si guarda a gruppi di
     * 16 battiti e poi si fa la media: così un pezzo con la cassa da sola, dove non ci sono dubbi, conta quanto uno pieno
     * di bassi in levare. I pesi vengono da musica vera e da brani costruiti di cui si sa la risposta.
     */
    private fun kickMargin(mine: List<DoubleArray>, theirs: List<DoubleArray>, loud: Double): Double {
        var sum = 0.0
        var total = 0.0
        val level = KICK_WEIGHTS.size
        for (i in 0 until minOf(mine.size, theirs.size)) {
            val weight = sqrt(maxOf(mine[i][level], theirs[i][level]) / (loud + 1e-9))
            total += weight
            for (f in KICK_WEIGHTS.indices) sum += weight * KICK_WEIGHTS[f] * ln((mine[i][f] + 1e-6) / (theirs[i][f] + 1e-6)).coerceIn(-1.5, 1.5)
        }
        return if (total <= 0.0) 0.0 else sum / total
    }

    /** Per ogni gruppo di 16 battiti: fondo alto (75-130 Hz), corpo (130-400 Hz), acuti, energia dei bassi, e il livello. */
    private fun hits(onsets: Onsets, phase: Double, period: Double): List<DoubleArray> {
        val out = ArrayList<DoubleArray>()
        var sum = DoubleArray(5)
        var count = 0
        var seen = 0
        var frame = phase
        fun close() {
            if (count >= 4) out += DoubleArray(5) { sum[it] / count }
            sum = DoubleArray(5)
            count = 0
            seen = 0
        }
        while (frame < onsets.novelty.size - 6) {
            val at = frame.roundToInt()
            if (at > 4) {
                sum[0] += rise(onsets.thump, at)
                sum[1] += rise(onsets.punch, at)
                sum[2] += rise(onsets.high, at)
                sum[3] += highest(onsets.bassNovelty, at - 1, at + 3)
                sum[4] += Math.pow(10.0, onsets.rmsDb[at] / 20.0)
                count++
            }
            if (++seen == 16) close()
            frame += period
        }
        close()
        return out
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

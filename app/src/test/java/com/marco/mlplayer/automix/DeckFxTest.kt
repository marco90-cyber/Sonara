package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.engine.DeckFx
import com.marco.mlplayer.automix.engine.FxPlan
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/** Gli effetti dei passaggi, sull'audio del deck che esce. */
class DeckFxTest {
    private val rate = 48_000
    private val beatMs = 500.0
    private val beat = rate / 2

    /** Otto secondi stereo: un colpo diverso (440, 550, 660... Hz) a ogni battito. */
    private val song = FloatArray(rate * 8 * 2) { i ->
        val frame = i / 2
        val t = frame.toDouble() / rate
        val hz = 440.0 + 110.0 * (frame / beat)
        (0.5 * Math.exp(-(frame % beat) / 6_000.0) * sin(2 * PI * hz * t)).toFloat()
    }

    /** Passa il brano a blocchi di dimensioni diverse, come fa il lettore. */
    private fun play(plan: FxPlan?, from: Int = 0, input: FloatArray = song): FloatArray {
        val fx = DeckFx()
        fx.schedule(plan)
        val out = input.copyOf()
        var frame = from
        var size = 960
        while (frame < input.size / 2) {
            val n = minOf(size, input.size / 2 - frame)
            val buffer = ByteBuffer.allocateDirect(n * 8).order(ByteOrder.nativeOrder())
            buffer.asFloatBuffer().put(input, frame * 2, n * 2)
            fx.process(buffer, 2, rate, frame * 1_000_000L / rate)
            buffer.asFloatBuffer().get(out, frame * 2, n * 2)
            frame += n
            size = if (size == 960) 1_024 else 960
        }
        return out
    }

    private fun level(audio: FloatArray, fromBeat: Double, beats: Double): Double {
        val a = (fromBeat * beat).toInt() * 2
        val b = a + (beats * beat).toInt() * 2
        var sum = 0.0
        for (i in a until b) sum += audio[i].toDouble() * audio[i]
        return sqrt(sum / (b - a))
    }

    @Test
    fun withoutAPlan_theSoundIsUntouched() {
        assertArrayEquals(song, play(null), 0f)
        // e prima dell'effetto il brano è identico
        val out = play(FxPlan(FxPlan.Kind.ECHO, 2_000.0, beatMs))
        for (i in 0 until 4 * beat * 2 - 8) assertEquals(song[i], out[i], 0f)
    }

    @Test
    fun echo_repeatsTheLastBeatAndDies() {
        val out = play(FxPlan(FxPlan.Kind.ECHO, 2_000.0, beatMs))
        // la prima ripetizione è il quarto battito, non il quinto
        var same = 0.0
        var other = 0.0
        for (i in 600 until 6_000) {
            same += out[(4 * beat + i) * 2].toDouble() * song[(3 * beat + i) * 2]
            other += abs(out[(4 * beat + i) * 2].toDouble() * song[(4 * beat + i) * 2])
        }
        assertTrue("$same $other", same > 0 && same > other)
        val levels = (0 until 8).map { level(out, 4.0 + it, 1.0) }
        for (k in 1 until 8) assertTrue("$levels", levels[k] < levels[k - 1])
        assertEquals(0.0, level(out, 12.1, 3.0), 1e-4)
    }

    @Test
    fun roll_getsFasterAndStopsOnTheBeat() {
        val out = play(FxPlan(FxPlan.Kind.ROLL, 2_000.0, beatMs))
        fun hits(fromBeat: Int, beats: Int): Int {
            var count = 0
            val block = beat / 16
            var before = 1.0
            for (k in 0 until beats * 16) {
                var peak = 0.0
                for (i in 0 until block) peak = maxOf(peak, abs(out[((fromBeat * beat) + k * block + i) * 2]).toDouble())
                if (peak > before * 1.25 && peak > 0.3) count++
                before = peak
            }
            return count
        }
        assertTrue("lento ${hits(4, 4)}", hits(4, 4) in 3..5)
        assertTrue("veloce ${hits(10, 2)}", hits(10, 2) in 7..9)
        assertEquals(0.0, level(out, 12.05, 3.0), 1e-4)
    }

    /** Con i brani lenti la rincorsa dura una battuta sola e poi tace. */
    @Test
    fun shortRoll_lastsOneBar() {
        val out = play(FxPlan(FxPlan.Kind.SHORT_ROLL, 2_000.0, beatMs))
        assertTrue(level(out, 4.0, 1.0) > 0.01 && level(out, 7.0, 1.0) > 0.01)
        assertEquals(0.0, level(out, 8.05, 3.0), 1e-4)
    }

    @Test
    fun brake_slowsDownAndStops() {
        val tone = FloatArray(rate * 8 * 2) { i -> (0.5 * sin(2 * PI * 1_000 * (i / 2) / rate)).toFloat() }
        val out = play(FxPlan(FxPlan.Kind.BRAKE, 2_000.0, beatMs), input = tone)
        fun crossings(fromBeat: Double): Int {
            val a = (fromBeat * beat).toInt()
            return (a until a + beat / 2).count { out[it * 2] <= 0f && out[(it + 1) * 2] > 0f }
        }
        val pitch = listOf(3.0, 4.0, 5.0, 6.0, 7.0).map(::crossings)
        assertEquals(250.0, pitch[0].toDouble(), 2.0)
        for (k in 1 until pitch.size) assertTrue("$pitch", pitch[k] < pitch[k - 1])
        assertEquals(0.0, level(out, 8.05, 3.0), 1e-6)
    }

    /** Niente schiocchi: il passo tra un campione e l'altro non supera quello del brano. */
    @Test
    fun repeats_doNotClick() {
        val tone = FloatArray(rate * 8 * 2) { i -> (0.5 * sin(2 * PI * 97 * (i / 2) / rate)).toFloat() }
        for (kind in FxPlan.Kind.entries) {
            val out = play(FxPlan(kind, 2_000.0, beatMs), input = tone)
            var worst = 0f
            for (i in 1 until out.size / 2) worst = maxOf(worst, abs(out[i * 2] - out[(i - 1) * 2]))
            assertTrue("$kind $worst", worst < 0.03f)
        }
    }

    /** Un salto poco prima dell'effetto: non c'è un battito intero da ripetere, il brano sfuma lo stesso. */
    @Test
    fun afterASeek_itStillFadesOut() {
        val out = play(FxPlan(FxPlan.Kind.ECHO, 2_000.0, beatMs), from = 4 * beat - 2_000)
        assertTrue(level(out, 5.0, 1.0) > level(out, 9.0, 1.0))
        assertEquals(0.0, level(out, 12.1, 3.0), 1e-6)
    }
}

package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.AutoMixSignals.RATE
import com.marco.mlplayer.automix.engine.Envelope
import com.marco.mlplayer.automix.engine.EnvelopeTap
import com.marco.mlplayer.automix.engine.TimeShift
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeShiftTest {
    /** Fa suonare [pcm] da [fromS] per [seconds]: il lettore dichiara posizioni sbagliate di [shiftMs]. */
    private fun play(pcm: FloatArray, fromS: Double, seconds: Double, shiftMs: Double, bass: Float = 0f): Envelope? {
        val tap = EnvelopeTap().apply { enabled = true }
        val from = (fromS * RATE).toInt()
        val n = (seconds * RATE).toInt()
        // un equalizzatore coi bassi alzati: il suono riprodotto non è identico a quello analizzato
        val out = FloatArray(n)
        var low = 0f
        for (i in 0 until n) {
            val x = pcm[from + i]
            low += 0.08f * (x - low)
            out[i] = (x + low * bass) * 0.4f
        }
        var at = 0
        while (at < n) {
            val size = minOf(221, n - at)
            val b = ByteBuffer.allocate(size * 4).order(ByteOrder.nativeOrder())
            b.asFloatBuffer().put(out, at, size)
            val mediaMs = (from + at) * 1000.0 / RATE + shiftMs
            tap.process(b, 1, RATE, (mediaMs * 1000).toLong())
            at += size
        }
        return tap.latest()
    }

    private fun analysed(pcm: FloatArray): Envelope {
        val e = Envelope.of(pcm, RATE, 0.0)
        return Envelope.decode(e.firstBlock, e.encode())!!
    }

    /** I valori veri del log: Opus dopo un salto, Opus senza salto, AAC. */
    @Test
    fun findsTheShift_onDanceMusic() {
        for (bpm in listOf(122.0, 128.0, 132.0, 140.0)) {
            val pcm = AutoMixSignals.dance(bpm, 40.0, 0.41)
            for (shift in listOf(-73.5, 0.0, 21.0, 101.0)) for (bass in listOf(0f, 3f)) {
                val s = TimeShift.measure(analysed(pcm), play(pcm, 12.3, 4.0, shift, bass))
                assertNotNull("$bpm/$shift/$bass", s)
                assertTrue("$bpm/$shift/$bass: $s", abs(s!! - shift) <= 4.0)
            }
        }
    }

    @Test
    fun worksWithoutKicks() {
        val pcm = AutoMixSignals.dance(128.0, 30.0, 0.41, kicks = false)
        assertEquals(-73.5, TimeShift.measure(analysed(pcm), play(pcm, 5.0, 5.0, -73.5))!!, 4.0)
        val song = AutoMixSignals.song(97.0, 30.0, 0.2)
        assertEquals(-73.5, TimeShift.measure(analysed(song), play(song, 5.0, 5.0, -73.5))!!, 4.0)
    }

    @Test
    fun otherMusic_doesNotMatch() {
        val pcm = AutoMixSignals.dance(128.0, 30.0, 0.41)
        assertNull(TimeShift.measure(analysed(pcm), play(AutoMixSignals.noise(30.0), 5.0, 5.0, 0.0)))
        assertNull(TimeShift.measure(null, play(pcm, 5.0, 5.0, 0.0)))
        // troppo poco ancora
        assertNull(play(pcm, 5.0, 2.0, 0.0))
    }

    /** Dopo un salto i secondi di prima non contano più. */
    @Test
    fun aJump_startsOver() {
        val pcm = AutoMixSignals.dance(128.0, 40.0, 0.41)
        val tap = EnvelopeTap().apply { enabled = true }
        fun feed(fromS: Double, seconds: Double, shiftMs: Double) {
            var at = (fromS * RATE).toInt()
            val end = at + (seconds * RATE).toInt()
            while (at < end) {
                val b = ByteBuffer.allocate(221 * 4).order(ByteOrder.nativeOrder())
                b.asFloatBuffer().put(pcm, at, 221)
                tap.process(b, 1, RATE, ((at * 1000.0 / RATE + shiftMs) * 1000).toLong())
                at += 221
            }
        }
        feed(2.0, 6.0, 0.0)
        assertEquals(0.0, TimeShift.measure(analysed(pcm), tap.latest())!!, 4.0)
        feed(20.0, 2.0, -73.5)
        assertNull(tap.latest())
        feed(22.0, 3.0, -73.5)
        assertEquals(-73.5, TimeShift.measure(analysed(pcm), tap.latest())!!, 4.0)
    }
}

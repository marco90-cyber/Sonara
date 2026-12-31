package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.engine.BeatSync
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Due lettori finti con i difetti visti nel log: i salti ripartono in ritardo, l'orologio dell'uscita audio trema e le
 * casse vere sono spostate rispetto alla griglia ([shiftMs]); si scoprono dopo qualche secondo di ascolto.
 */
class BeatSyncTest {
    private val ratio = 0.9847
    private val beat = 461.5

    private class Result(val worstHeardMs: Double, val seeksHeard: Int, val seeks: Int, val openedAtMs: Long, val fastestHeard: Double)

    private fun run(startErrorMs: Double, overlapMs: Double, latencyMs: Double, seed: Int, shiftMs: Double, kicksAfterMs: Long = 2_500): Result {
        val sync = BeatSync(beat, ratio, overlapMs)
        val random = Random(seed)
        var incoming = 3_000.0 + startErrorMs
        var speed = ratio
        var stalledUntil = 0L
        var playingSince = 0L
        var worst = 0.0
        var heardSeeks = 0
        var opened = -1L
        var fastest = 0.0
        var now = 0L
        while (now < overlapMs) {
            now += 20
            val playing = now > stalledUntil
            if (playing) incoming += 20 * speed else playingSince = now
            // quello che si sente: la distanza tra le casse vere
            val heard = incoming - (3_000.0 + now * ratio) - shiftMs
            val kicks = now - playingSince >= kicksAfterMs
            val clock = 7 * sin(2 * PI * now / 1_900.0) + random.nextDouble(-4.0, 4.0)
            val step = sync.step(now, heard + (if (kicks) 0.0 else shiftMs) + clock, playing, (now / overlapMs).toFloat(), kicks)
            speed = step.speed
            step.seekByMs?.let {
                if (sync.audible(now) > 0f) heardSeeks++
                incoming += it
                stalledUntil = now + (latencyMs + random.nextDouble(-40.0, 40.0)).toLong()
            }
            if (sync.open && opened < 0) opened = now
            if (opened >= 0 && now > opened + 500) {
                val off = ((heard % beat) + beat) % beat
                worst = maxOf(worst, minOf(off, beat - off))
                fastest = maxOf(fastest, abs(speed / ratio - 1))
            }
        }
        return Result(worst, heardSeeks, sync.seeks, opened, fastest)
    }

    /** I casi del log: partenza circa 100 ms in ritardo, casse distanti -5, 129 e -104 ms. */
    @Test
    fun kicksMeet_beforeTheSongIsHeard() {
        for (seed in 1..15) for (shift in listOf(-5.0, 129.0, -104.0)) for (start in listOf(-120.0, -40.0, 60.0)) {
            val r = run(start, 118_000.0, 500.0, seed, shift)
            assertEquals("nessun salto da così vicino", 0, r.seeks)
            assertTrue("$shift/$start: ${r.worstHeardMs}ms", r.worstHeardMs <= 20.0)
            assertTrue("aperto a ${r.openedAtMs}", r.openedAtMs <= 7_000)
            assertTrue("velocità ${r.fastestHeard}", r.fastestHeard <= 0.011)
        }
    }

    @Test
    fun farStarts_jumpOnlyWhileMuted() {
        for (seed in 1..15) for (start in listOf(3_599.0, -924.0, 1_700.0)) for (latency in listOf(80.0, 500.0, 900.0)) {
            val r = run(start, 118_000.0, latency, seed, 60.0)
            assertEquals(0, r.seeksHeard)
            assertTrue("$start/$latency: ${r.worstHeardMs}ms dopo ${r.seeks} salti", r.worstHeardMs <= 20.0)
            assertTrue("aperto a ${r.openedAtMs}", r.openedAtMs <= 10_100)
        }
    }

    /** Casse mai riconosciute (un'intro senza cassa): si sente comunque presto, sulla griglia. */
    @Test
    fun withoutKicks_theGridIsEnough() {
        val r = run(-120.0, 118_000.0, 500.0, 1, 0.0, kicksAfterMs = Long.MAX_VALUE)
        assertTrue("${r.openedAtMs}", r.openedAtMs in 4_900..7_000)
        assertTrue("${r.worstHeardMs}", r.worstHeardMs <= 20.0)
    }

    /** Oltre il limite si sente lo stesso, e si va piano sul battito più vicino senza salti. */
    @Test
    fun lateLock_goesToTheNearestBeat() {
        val sync = BeatSync(beat, ratio, 55_000.0)
        var error = 1_000.0
        var now = 0L
        while (now < 30_000) {
            now += 20
            val s = sync.step(now, error, true, 0.3f, true)
            assertNull(s.seekByMs)
            error += 20 * (s.speed - ratio)
        }
        val off = ((error % beat) + beat) % beat
        assertTrue("$off", minOf(off, beat - off) <= 8.0)
    }

    @Test
    fun kickDistance_isWhatIsHeard() {
        // «Play Hard» -> «Memories»: 70 e -59 ms
        assertEquals(129.0, BeatSync.kickCorrection(70.0, -59.0, 461.5, 1.0)!!, 0.01)
        assertEquals(-4.9, BeatSync.kickCorrection(-63.0, -59.0, 461.5, 0.9847)!!, 0.1)
        // quasi mezzo battito: basso in levare, non casse
        assertNull(BeatSync.kickCorrection(-62.1, 159.9, 441.3, 1.0223))
        assertNull(BeatSync.kickCorrection(null, 5.0, 441.3, 1.0))
    }
}

package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.engine.BeatSync
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Due lettori finti: quello in entrata, dopo un salto, riparte con un ritardo che cambia ogni volta. */
class BeatSyncTest {
    private val ratio = 1.0223
    private val beat = 441.3

    private class Result(val worstHeardMs: Double, val seeksHeard: Int, val seeks: Int, val openedAtMs: Long)

    private fun run(startErrorMs: Double, overlapMs: Double, latencyMs: Double, jitterMs: Double, seed: Int, wobble: (Long) -> Double = { 0.0 }): Result {
        val sync = BeatSync(beat, ratio, overlapMs)
        val random = Random(seed)
        var incoming = 3_000.0 + startErrorMs
        var speed = ratio
        var stalledUntil = 0L
        var worst = 0.0
        var heardSeeks = 0
        var opened = -1L
        var now = 0L
        while (now < overlapMs) {
            now += 20
            if (now > stalledUntil) incoming += 20 * speed
            val error = incoming - (3_000.0 + now * ratio)
            val step = sync.step(now, error + wobble(now) + random.nextDouble(-4.0, 4.0), now > stalledUntil, (now / overlapMs).toFloat())
            speed = step.speed
            step.seekByMs?.let {
                if (sync.audible(now) > 0f) heardSeeks++
                incoming += it
                stalledUntil = now + (latencyMs + random.nextDouble(-jitterMs, jitterMs)).toLong()
            }
            if (sync.open && opened < 0) opened = now
            // 3 secondi dopo che si sente deve essere sul battito
            if (opened >= 0 && now > opened + 3_000) {
                val off = ((error % beat) + beat) % beat
                worst = maxOf(worst, minOf(off, beat - off))
            }
        }
        return Result(worst, heardSeeks, sync.seeks, opened)
    }

    @Test
    fun locksSilently_whateverTheStart() {
        for (seed in 1..20) for (start in listOf(3_599.0, -924.0, 230.0, 40.0, 0.0)) for (latency in listOf(80.0, 540.0, 900.0)) {
            val r = run(start, 55_000.0, latency, 15.0, seed)
            assertEquals("salti udibili", 0, r.seeksHeard)
            assertTrue("$start/$latency: ${r.worstHeardMs}ms dopo ${r.seeks} salti", r.worstHeardMs <= 12.0)
            assertTrue("aperto a ${r.openedAtMs}", r.openedAtMs <= 6_100)
        }
    }

    /** Anche se i salti non riescono mai ad agganciare, quando si sente si va sul battito più vicino. */
    @Test
    fun jitteryDeck_stillEndsOnABeat() {
        for (seed in 1..20) {
            val r = run(1_700.0, 55_000.0, 500.0, 250.0, seed)
            assertEquals(0, r.seeksHeard)
        }
        val slow = BeatSync(beat, ratio, 55_000.0)
        var error = 1_000.0
        var now = 0L
        while (now < 30_000) {
            now += 20
            val s = slow.step(now, error, true, 0.2f)
            assertNull(s.seekByMs)
            error += 20 * (s.speed - ratio)
        }
        val off = ((error % beat) + beat) % beat
        assertTrue("$off", minOf(off, beat - off) <= 5.0)
    }

    /** I valori del log: casse a -62 e +160 ms dalla griglia non sono casse, la correzione non deve partire. */
    @Test
    fun farKicks_areIgnored() {
        assertNull(BeatSync.kickCorrection(-62.1, 159.9, 441.3, 431.7, ratio))
        assertNull(BeatSync.kickCorrection(null, 5.0, 441.3, 431.7, ratio))
        assertEquals(15.0 - 5.0 * ratio, BeatSync.kickCorrection(15.0, 5.0, 441.3, 431.7, ratio)!!, 1e-9)
    }
}

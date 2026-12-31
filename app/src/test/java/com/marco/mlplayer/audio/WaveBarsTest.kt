package com.marco.mlplayer.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveBarsTest {
    @Test
    fun quietAndLoudParts_landOnTheirBars() {
        val rate = 11_025
        val w = WaveBars(120_000)
        // primo minuto piano, secondo forte, letti a pezzi da 20 s
        for (k in 0 until 6) w.add(FloatArray(20 * rate) { if (k < 3) 0.1f else 0.5f }, rate, k * 20_000.0)
        val h = w.heights()
        assertEquals(WaveBars.COUNT, h.size)
        assertEquals(1f, h[90], 0.001f)
        assertTrue("${h[30]}", h[30] in 0.05f..0.2f)
        assertTrue(h.all { it > 0f })
    }

    @Test
    fun unreadParts_stayFlat() {
        val w = WaveBars(100_000)
        w.add(FloatArray(20_000) { 0.3f }, 1_000, 0.0)
        val h = w.heights()
        assertTrue(h[5] > 0f && h[100] == 0f)
    }

    /** Un assaggio ogni tanto dà quasi le stesse barre del brano intero. */
    @Test
    fun samplingAFewPieces_drawsTheSameWave() {
        val rate = 8_000
        val seconds = 300
        // cassa a 125 BPM che entra, si ferma a metà e riparte
        val pcm = FloatArray(seconds * rate) { i ->
            val t = i.toDouble() / rate
            val part = when { t < 60 -> 0.4; t in 140.0..170.0 -> 0.15; else -> 0.9 }
            (part * Math.exp(-(t % 0.48) / 0.1) * Math.sin(2 * Math.PI * 60 * t)).toFloat()
        }
        val whole = WaveBars(seconds * 1000L)
        whole.add(pcm, rate, 0.0)
        val quick = WaveBars(seconds * 1000L)
        val block = rate / 50
        for (b in 0 until pcm.size / block) {
            val ms = b * 20L
            if (ms % quick.everyMs >= WaveBars.KEEP_MS) continue
            var sum = 0.0
            var n = 0
            for (i in b * block until (b + 1) * block step 4) { sum += pcm[i].toDouble() * pcm[i]; n++ }
            quick.addEnergy(sum, n, ms.toDouble())
        }
        val a = whole.heights()
        val b = quick.heights()
        for (i in a.indices) assertEquals("barra $i", a[i], b[i], 0.12f)
    }

    /** Quattro pezzi letti insieme, col primo pezzetto a tempo negativo come fa YouTube: nessuna barra resta vuota. */
    @Test
    fun fourPartsTogether_leaveNoHole() {
        val duration = 177_000L
        val w = WaveBars(duration)
        val every = w.everyMs
        val step = (duration / 4 / every + 1) * every
        for (part in 0 until 4) {
            val from = part * step
            // il lettore riparte da un punto un po' prima
            var ms = if (part == 0) -7L else from - 6_000
            while (ms < minOf(from + step, duration)) {
                if (WaveBars.wants(ms, from, every)) w.addEnergy(10.0, 240, maxOf(ms, 0L).toDouble())
                ms += 20
            }
        }
        val h = w.heights()
        for (i in h.indices) assertTrue("barra $i vuota", h[i] > 0.5f)
        assertTrue(WaveBars.wants(-7L, 0L, every))
    }

    @Test
    fun everyBar_getsAtLeastOnePiece() {
        for (minutes in listOf(1, 3, 6, 19)) {
            val w = WaveBars(minutes * 60_000L)
            assertTrue("$minutes min: ${w.everyMs}", w.everyMs in 1L..2_300L && w.everyMs <= minutes * 60_000L / WaveBars.COUNT + 1)
        }
    }

    @Test
    fun bytes_roundTrip() {
        val h = FloatArray(WaveBars.COUNT) { it / 119f }
        val back = WaveBars.fromBytes(WaveBars.toBytes(h))!!
        for (i in h.indices) assertEquals(h[i], back[i], 0.003f)
        assertNull(WaveBars.fromBytes(ByteArray(3)))
    }
}

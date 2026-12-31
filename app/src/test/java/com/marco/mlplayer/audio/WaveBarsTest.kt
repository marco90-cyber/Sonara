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

    @Test
    fun bytes_roundTrip() {
        val h = FloatArray(WaveBars.COUNT) { it / 119f }
        val back = WaveBars.fromBytes(WaveBars.toBytes(h))!!
        for (i in h.indices) assertEquals(h[i], back[i], 0.003f)
        assertNull(WaveBars.fromBytes(ByteArray(3)))
    }
}

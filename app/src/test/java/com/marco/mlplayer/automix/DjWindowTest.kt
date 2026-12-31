package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.analysis.AcousticSignatureExtractor.Companion.DJ_LONG_WINDOW_MS
import com.marco.mlplayer.automix.analysis.AcousticSignatureExtractor.Companion.DJ_WINDOW_MS
import com.marco.mlplayer.automix.analysis.AcousticSignatureExtractor.Companion.djWindowMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DjWindowTest {
    @Test
    fun extendedMixes_getRoomForSixtyFourBars() {
        assertEquals(DJ_LONG_WINDOW_MS, djWindowMs("Titolo (Extended Mix)", 240_000))
        assertEquals(DJ_LONG_WINDOW_MS, djWindowMs("Titolo", 400_000))
        assertEquals(DJ_WINDOW_MS, djWindowMs("Titolo", 200_000))
        assertEquals(DJ_WINDOW_MS, djWindowMs("Titolo", null))
        // 64 battute in 4/4 a 120 BPM
        assertTrue(DJ_LONG_WINDOW_MS >= 64 * 4 * 60_000L / 120)
    }
}

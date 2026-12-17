package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.engine.DeckEqStage
import com.marco.mlplayer.automix.engine.DjFilter
import com.marco.mlplayer.automix.engine.EqAutomation
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class DjFilterTest {
    private fun level(hz: Double, filter: DjFilter): Float {
        val stage = DeckEqStage().apply { schedule(null, null, EqAutomation(0, 0f, 0f, 1), filter) }
        val buffer = ByteBuffer.allocateDirect(44_100 * 4).order(ByteOrder.nativeOrder())
        val floats = buffer.asFloatBuffer()
        for (i in 0 until 44_100) floats.put(i, (0.5 * sin(2 * PI * hz * i / 44_100)).toFloat())
        stage.process(buffer, 1, 44_100, 0L)
        return (22_050 until 44_100).maxOf { abs(floats.get(it)) }
    }

    @Test fun highPassCutsBassAndLowPassCutsTreble() {
        val high = DjFilter(true, 1_800.0, 1.3, true)
        assertTrue(level(80.0, high) < 0.02f)
        assertTrue(level(8_000.0, high) > 0.4f)
        val low = DjFilter(false, 700.0, 1.3, true)
        assertTrue(level(80.0, low) > 0.4f)
        assertTrue(level(8_000.0, low) < 0.02f)
    }
}

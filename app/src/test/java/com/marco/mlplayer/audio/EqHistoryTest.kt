package com.marco.mlplayer.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqHistoryTest {
    private var time = 0L
    private val h = EqHistory { time }
    private var eq = DspSettings()

    private fun edit(after: Long = 5_000, change: DspSettings.() -> DspSettings) {
        time += after
        val before = eq
        eq = eq.change()
        h.record(before, eq)
    }

    @Test
    fun aDrag_isOneStep() {
        for (i in 1..20) edit(after = 30) { copy(bassDb = i / 4f) }
        edit { copy(trebleDb = 3f) }
        eq = h.undo(eq)!!
        assertEquals(5f, eq.bassDb, 0f)
        assertEquals(0f, eq.trebleDb, 0f)
        eq = h.undo(eq)!!
        assertEquals(0f, eq.bassDb, 0f)
        assertNull(h.undo(eq))
        eq = h.redo(eq)!!
        eq = h.redo(eq)!!
        assertEquals(3f, eq.trebleDb, 0f)
        assertFalse(h.canRedo)
    }

    @Test
    fun aNewEdit_dropsTheRedo() {
        edit { copy(bassDb = 2f) }
        eq = h.undo(eq)!!
        edit(after = 10) { copy(bassDb = 4f) }
        assertFalse(h.canRedo)
        assertEquals(0f, h.undo(eq)!!.bassDb, 0f)
    }

    @Test
    fun digitalVolume_neverJumps() {
        edit { copy(bassDb = 2f) }
        edit { copy(dvcDb = -30f) }
        val back = h.undo(eq)!!
        assertEquals(0f, back.bassDb, 0f)
        assertEquals(-30f, back.dvcDb, 0f)
        assertFalse(h.canUndo)
    }

    @Test
    fun compare_keepsTwoSidesWithTheirOwnHistory() {
        edit { copy(bassDb = 2f) }
        h.startCompare(eq)
        eq = h.flip(eq)!!
        assertEquals(1, h.side)
        assertEquals(2f, eq.bassDb, 0f)
        assertFalse(h.canUndo)
        edit { copy(bassDb = 8f) }
        eq = h.flip(eq)!!
        assertEquals(2f, eq.bassDb, 0f)
        assertEquals(8f, h.other!!.bassDb, 0f)
        eq = h.flip(eq)!!
        h.stopCompare()
        assertFalse(h.comparing)
        assertEquals(0, h.side)
        assertTrue(h.canUndo)
        assertEquals(2f, h.undo(eq)!!.bassDb, 0f)
    }
}

package com.marco.mlplayer.yt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackFilterTest {
    private fun it(id: String, sec: Long) = Yt.Item(id, id, "a", sec, "")

    @Test fun noLimitKeepsEverything() {
        val l = listOf(it("a", 100), it("b", 5000))
        assertEquals(l, TrackFilter.limit(l, 0))
    }

    @Test fun hidesOnlyOverTheLimit() {
        val l = listOf(it("a", 599), it("b", 600), it("c", 601))
        assertEquals(listOf("a", "b"), TrackFilter.limit(l, 10).map { x -> x.videoId })
    }

    @Test fun unknownDurationIsNeverHidden() {
        assertFalse(TrackFilter.hides(0, 5))
        assertTrue(TrackFilter.hides(301, 5))
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix

import com.marco.mlplayer.automix.analysis.AutoMixCamelotClassifier
import com.marco.mlplayer.automix.analysis.HarmonicCompatibilityTier
import com.marco.mlplayer.automix.api.CamelotKey
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoMixCamelotClassifierTest {

    private fun tier(out: String, incoming: String) =
        AutoMixCamelotClassifier.compatibility(CamelotKey(out), CamelotKey(incoming))

    @Test
    fun identicalAndRelativeKeysLock() {
        assertEquals(HarmonicCompatibilityTier.PERFECT_LOCK, tier("8A", "8A"))
        assertEquals(HarmonicCompatibilityTier.PERFECT_LOCK, tier("8A", "8B"))
    }

    @Test
    fun adjacentWheelKeysLock() {
        assertEquals(HarmonicCompatibilityTier.PERFECT_LOCK, tier("8A", "9A"))
        assertEquals(HarmonicCompatibilityTier.PERFECT_LOCK, tier("8A", "7A"))
        // la ruota è circolare: 12 e 1 sono vicini
        assertEquals(HarmonicCompatibilityTier.PERFECT_LOCK, tier("12B", "1B"))
    }

    @Test
    fun energyLiftAndParallelMode() {
        assertEquals(HarmonicCompatibilityTier.ENERGY_OR_MODAL, tier("8A", "10A"))
        assertEquals(HarmonicCompatibilityTier.ENERGY_OR_MODAL, tier("5A", "8B"))
    }

    @Test
    fun farKeysAreDissonant() {
        assertEquals(HarmonicCompatibilityTier.DISSONANT, tier("8A", "2A"))
        assertEquals(HarmonicCompatibilityTier.DISSONANT, tier("8A", "9B"))
    }

    @Test
    fun unknownKeyIsDissonant() {
        assertEquals(HarmonicCompatibilityTier.DISSONANT, AutoMixCamelotClassifier.compatibility(CamelotKey("8A"), CamelotKey.UNKNOWN))
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.analysis

import com.marco.mlplayer.automix.api.CamelotKey
import kotlin.math.abs

enum class HarmonicCompatibilityTier {
    PERFECT_LOCK,      // Tier 1: Identical, +-1 step, or relative Major/Minor. Allows 12s-30s extended blend.
    ENERGY_OR_MODAL,   // Tier 2: +-2 steps or parallel mode. Pitch-shiftable if tempo delta <= 4%.
    DISSONANT,         // Tier 3: >2 steps. Scaled duration + bass cut to avoid clashing.
}

object AutoMixCamelotClassifier {
    // Mapping from (PitchClass: 0..11, isMinor) to Camelot code (1A..12A, 1B..12B)
    // Pitch class: 0=C, 1=C#/Db, 2=D, 3=D#/Eb, 4=E, 5=F, 6=F#/Gb, 7=G, 8=G#/Ab, 9=A, 10=A#/Bb, 11=B
    private val PITCH_CLASS_TO_CAMELOT_MAJOR = mapOf(
        11 to "1B", // B Major
        6 to "2B",  // F# Major
        1 to "3B",  // C# Major
        8 to "4B",  // G# Major
        3 to "5B",  // D# Major
        10 to "6B", // A# Major
        5 to "7B",  // F Major
        0 to "8B",  // C Major
        7 to "9B",  // G Major
        2 to "10B", // D Major
        9 to "11B", // A Major
        4 to "12B", // E Major
    )

    private val PITCH_CLASS_TO_CAMELOT_MINOR = mapOf(
        8 to "1A",  // G# Minor
        3 to "2A",  // D# Minor
        10 to "3A", // A# Minor
        5 to "4A",  // F Minor
        0 to "5A",  // C Minor
        7 to "6A",  // G Minor
        2 to "7A",  // D Minor
        9 to "8A",  // A Minor
        4 to "9A",  // E Minor
        11 to "10A",// B Minor
        6 to "11A", // F# Minor
        1 to "12A", // C# Minor
    )

    /** How well the outgoing key blends into the incoming one; an unknown key counts as dissonant. */
    fun compatibility(keyOut: CamelotKey, keyIn: CamelotKey): HarmonicCompatibilityTier {
        if (!keyOut.isValid || !keyIn.isValid) return HarmonicCompatibilityTier.DISSONANT
        val sameMode = keyOut.letter == keyIn.letter
        // Circular distance on the 12-hour Camelot wheel
        val numDiff = abs(keyOut.number - keyIn.number)
        val distance = minOf(numDiff, 12 - numDiff)
        return when {
            // identical key, or relative major/minor (8A <-> 8B)
            distance == 0 -> HarmonicCompatibilityTier.PERFECT_LOCK
            // adjacent step, same mode (8A -> 9A or 7A)
            distance == 1 && sameMode -> HarmonicCompatibilityTier.PERFECT_LOCK
            // energy lift (8A -> 10A)
            distance == 2 && sameMode -> HarmonicCompatibilityTier.ENERGY_OR_MODAL
            // parallel mode (C minor 5A -> C major 8B)
            distance == 3 && !sameMode -> HarmonicCompatibilityTier.ENERGY_OR_MODAL
            else -> HarmonicCompatibilityTier.DISSONANT
        }
    }

    /** Camelot code for a tonic pitch class (0 = C) and mode, or null for an invalid class. */
    fun camelotFor(pitchClass: Int, minor: Boolean): String? =
        (if (minor) PITCH_CLASS_TO_CAMELOT_MINOR else PITCH_CLASS_TO_CAMELOT_MAJOR)[pitchClass]
}

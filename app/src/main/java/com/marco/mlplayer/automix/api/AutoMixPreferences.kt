// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow


enum class TransitionDurationMode {
    AUTO,
    MANUAL,
}

data class AutoMixSettings(
    val autoMixEnabled: Boolean = false,
    val durationMode: TransitionDurationMode = TransitionDurationMode.AUTO,
    val targetDurationSeconds: Int = 12, // 12s..30s, default 12s
    val spectralFilterSweepsEnabled: Boolean = true,
    /** Solo Sonara: modalità DJ. */
    val djMode: Boolean = false,
    /** Eco, freno e stacco a tempo nei passaggi della modalità DJ. */
    val effects: Boolean = true,
)

/** Stato delle impostazioni visto dal motore: lo aggiorna AudioEngine. */
class AutoMixPreferences {
    private val state = MutableStateFlow(AutoMixSettings())
    val settings: StateFlow<AutoMixSettings> = state

    /** [seconds] sotto 12 vuol dire durata automatica. */
    fun update(enabled: Boolean, seconds: Int, bassSwap: Boolean, djMode: Boolean, effects: Boolean) {
        state.value = state.value.copy(
            autoMixEnabled = enabled,
            durationMode = if (seconds < 12) TransitionDurationMode.AUTO else TransitionDurationMode.MANUAL,
            targetDurationSeconds = seconds.coerceIn(12, 30),
            spectralFilterSweepsEnabled = bassSwap,
            djMode = djMode,
            effects = effects,
        )
    }
}

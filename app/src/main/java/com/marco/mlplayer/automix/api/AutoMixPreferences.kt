// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow


enum class TransitionDurationMode {
    AUTO,
    MANUAL,
}

enum class ThermalProfile {
    ECO,
    BALANCED,
    PERFORMANCE,
}

data class AutoMixSettings(
    val autoMixEnabled: Boolean = false,
    val durationMode: TransitionDurationMode = TransitionDurationMode.AUTO,
    val targetDurationSeconds: Int = 12, // 12s..30s, default 12s
    val spectralFilterSweepsEnabled: Boolean = true,
    val thermalProfile: ThermalProfile = ThermalProfile.BALANCED,
)

/** In Sonara c'è solo l'interruttore: gli altri valori sono quelli predefiniti di LastWave. */
class AutoMixPreferences {
    private val state = MutableStateFlow(AutoMixSettings())
    val settings: StateFlow<AutoMixSettings> = state

    fun setAutoMixEnabled(enabled: Boolean) {
        state.value = state.value.copy(autoMixEnabled = enabled)
    }
}

// SPDX-License-Identifier: GPL-3.0-or-later
// Copiato da LastWave (github.com/Clash-Projects/LastWave-native, commit fcba20c), adattato a Sonara.
package com.marco.mlplayer.automix.api

import androidx.compose.runtime.Immutable

@JvmInline
@Immutable
value class CamelotKey(val code: String) {
    val number: Int
        get() = code.filter { it.isDigit() }.toIntOrNull() ?: 0

    val letter: Char
        get() = code.lastOrNull { it.isLetter() }?.uppercaseChar() ?: '?'

    val isMinor: Boolean get() = letter == 'A'
    val isValid: Boolean get() = number in 1..12 && (letter == 'A' || letter == 'B')

    override fun toString(): String = if (isValid) "${number}$letter" else "UNKNOWN"

    companion object {
        val UNKNOWN = CamelotKey("?")
    }
}

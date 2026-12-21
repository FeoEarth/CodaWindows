// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

// Keep the country code separate: plugins build the international number themselves.
internal fun smsNumberInput(country: String, text: String): Pair<String, String> {
    val digits = text.filter { it in '0'..'9' }
    val plus = text.trimStart().startsWith('+')
    val international = if (plus) digits else digits.removePrefix("00")
    if (plus || international != digits) {
        val prefix = listOf("852", "86", country).firstOrNull { it.isNotEmpty() && international.startsWith(it) }
        if (prefix != null) return prefix to international.drop(prefix.length)
        // Incomplete or unknown prefix. Keep the marker so it cannot be sent as a local number.
        return country to "+$international"
    }
    val length = when (country) { "86" -> 11; "852" -> 8; else -> null }
    return country to if (length != null && digits.length == length + country.length) digits.removePrefix(country) else digits
}

internal fun validSmsNumber(country: String, phone: String): Boolean =
    country.length in 1..4 && country.all { it in '0'..'9' } && phone.all { it in '0'..'9' } &&
        when (country) {
            "86" -> phone.length == 11 && phone.startsWith('1')
            "852" -> phone.length == 8
            else -> phone.length in 4..18
        }

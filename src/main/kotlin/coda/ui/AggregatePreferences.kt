// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda AggregateMode.swift (0.1.7).
package coda.ui

import androidx.compose.runtime.*
import coda.core.Source
import org.json.JSONArray
import java.util.prefs.Preferences

private const val disabledKey = "music.aggregate.disabledProviders"
private const val guestKey = "music.aggregate.guestProviders"
private const val searchKey = "ui.searchHistory"

private fun Preferences.strings(key: String): List<String> = runCatching {
    val list = JSONArray(get(key, "[]"))
    List(list.length()) { list.getString(it) }.filter(String::isNotBlank).distinct()
}.getOrDefault(emptyList())

internal fun storedSearches(prefs: Preferences) = prefs.strings(searchKey).take(12)

internal fun saveSearches(prefs: Preferences, terms: List<String>) {
    val history = terms.filter { it.isNotBlank() && it.length <= 256 }.distinct().take(12).toMutableList()
    while (JSONArray(history).toString().length > Preferences.MAX_VALUE_LENGTH) history.removeLast()
    if (history.isEmpty()) prefs.remove(searchKey) else prefs.put(searchKey, JSONArray(history).toString())
}

/** Guest browsing is opt-in. Excluding an active account never clears its
 * credentials. Matching and explicit platform search are independent of this list. */
internal class AggregatePreferences(private val prefs: Preferences) {
    private var disabled by mutableStateOf(prefs.strings(disabledKey).toSet())
    private var guests by mutableStateOf(prefs.strings(guestKey).toSet())
    fun enabled(source: Source) = !source.matchOnly && source.id !in disabled
    fun includes(source: Source) = enabled(source) &&
        (!source.account.isNullOrBlank() || source.id in guests)

    fun set(id: String, guest: Boolean, enabled: Boolean) {
        val off = when { enabled -> disabled - id; guest -> disabled; else -> disabled + id }
        val opted = when { !guest -> guests; enabled -> guests + id; else -> guests - id }
        val excluded = JSONArray(off.sorted()).toString()
        val participating = JSONArray(opted.sorted()).toString()
        require(maxOf(excluded.length,participating.length) <= Preferences.MAX_VALUE_LENGTH) { "平台列表过长，无法保存" }
        prefs.put(disabledKey, excluded)
        prefs.put(guestKey, participating)
        disabled = off
        guests = opted
    }
}

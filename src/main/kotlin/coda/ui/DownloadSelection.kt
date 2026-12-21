// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import coda.core.Download

// Different download tasks for one song can have different quality and
// storage rights. Never use the recording key or a stale row index here.
internal class DownloadSelection {
    private var selected by mutableStateOf<Map<String, Any>>(emptyMap(), referentialEqualityPolicy())
    private var anchor: String? = null
    val size get() = selected.size
    operator fun contains(id: String) = id in selected

    fun clear() {
        selected = emptyMap()
        anchor = null
    }

    fun all(rows: List<Download>?) {
        if (rows == null) return
        anchor = null
        val token = Any()
        selected = buildMap(rows.size) { for (row in rows) put(row.id, token) }
    }

    fun pick(rows: List<Download>, index: Int, shift: Boolean) {
        val id = rows[index].id
        val from = if (shift && anchor != null) rows.indexOfFirst { it.id == anchor } else -1
        if (from >= 0) {
            val range = minOf(from, index)..maxOf(from, index)
            val token = Any()
            val before = selected
            selected = buildMap(minOf(rows.size, before.size + range.count())) {
                putAll(before)
                for (i in range) put(rows[i].id, token)
            }
        } else {
            selected = selected.toggleSelection(id, Any())
            anchor = id.takeIf { selected.isNotEmpty() }
        }
    }

    fun ordered(rows: List<Download>): List<Download> {
        val choices = selected
        if (choices.isEmpty()) return emptyList()
        return rows.filterTo(ArrayList(minOf(choices.size, rows.size))) { it.id in choices }
    }

    fun retain(visible: List<Download>) {
        val choices = selected
        val keep = buildMap(minOf(choices.size, visible.size)) {
            for (row in visible) choices[row.id]?.let { put(row.id, it) }
        }
        if (keep.size != choices.size) selected = keep
        if (anchor !in keep) anchor = null
    }

    // Re-selecting a task issues a new token. A late completion cannot
    // accidentally deselect it, even if other tasks have already disappeared.
    fun snapshot() = selected
    fun complete(snapshot: Map<String, Any>, processed: Set<String>) {
        val choices = selected
        if (choices.isEmpty() || processed.isEmpty()) return
        if (choices === snapshot && processed.size >= choices.size && processed.containsAll(choices.keys)) return clear()
        val keep = buildMap((choices.size - processed.size).coerceAtLeast(0)) {
            for ((id, token) in choices) {
                if (id !in processed || token !== snapshot[id]) put(id, token)
            }
        }
        if (keep.size != choices.size) selected = keep
        if (anchor !in keep) anchor = null
    }
}

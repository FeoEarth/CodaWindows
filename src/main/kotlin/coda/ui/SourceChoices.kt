// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.core.Source

// Render the complete title with layout ellipsis. A translated or shortened
// title is not a stable identity, and two plugins may use the same one.
internal fun sourceChoiceLabels(sources: List<Source>, all: String?, local: Boolean): List<Pair<String, String>> {
    val builtIn = buildList {
        if (all != null) add("" to all)
        if (local) add("local" to "本地")
    }
    val platforms = sources.map { it.id to reviewLabel(it.name).ifBlank { it.id } }
    val counts = (builtIn + platforms).groupingBy { it.second }.eachCount()
    return builtIn + platforms.map { (id, name) ->
        id to if (counts[name] == 1) name else "$name · $id"
    }
}

@Composable
internal fun Session.SourceChoices(sources: List<Source>, current: String, all: String? = "全部来源",
                                   local: Boolean = false, select: (String) -> Unit) {
    val options = remember(sources, all, local) { sourceChoiceLabels(sources, all, local) }
    val providers = remember(sources) { sources.associateBy { it.id } }
    val index = options.indexOfFirst { it.first == current }
    Choices(options.getOrNull(index)?.second ?: if (all == null) "选择平台" else "来源不可用",
        options.map { (id, title) -> title to { select(id) } },
        selectedIndex = index, maxWidth = if (compactWindow) 150.dp else 238.dp) { i,background ->
        when (val id = options[i].first) {
            "", "local" -> Icon(if (id.isEmpty()) R.Apps else R.MusicNote,null,Modifier.size(16.dp),
                readablePlatformTint(colors.onSurfaceVariant,background))
            else -> providers[id]?.let { ChoiceMark(it,background) }
        }
    }
}

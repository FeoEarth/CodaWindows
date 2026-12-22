// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

@Composable
internal fun Session.PreferenceFeed(
    limit: Dp = LocalPageLayout.current.formWidth, content: LazyListScope.() -> Unit,
) {
    Feed(route.scroll, inset = LocalPageLayout.current.inset, limit = limit, content = content)
}

@Composable
internal fun Disclosure(title: String, expanded: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().action(toggle).padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(if (expanded) R.ExpandMore else R.ChevronRight, if (expanded) "收起" else "展开",
            Modifier.size(16.dp), colors.onSurfaceVariant)
        Line(title)
    }
}

@Composable
internal fun PreferenceHeading(title: String) {
    Title(title, Modifier.padding(top = 4.dp, bottom = 14.dp), 25)
}

@Composable
internal fun PreferenceGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val wide = LocalPageLayout.current.wide
    Title(title, Modifier.padding(start = 6.dp, bottom = if (wide) 10.dp else 7.dp), 15)
    Column(Modifier.fillMaxWidth().clip(panelShape).background(colors.surface)
        .border(1.dp,colors.outlineVariant.copy(.60f),panelShape)
        .padding(horizontal = if (wide) 20.dp else 15.dp, vertical = if (wide) 15.dp else 11.dp),
        Arrangement.spacedBy(if (wide) 10.dp else 7.dp),content = content)
    Spacer(Modifier.height(20.dp))
}

@Composable
internal fun Session.PreferenceLink(page: Page, icon: ImageVector, status: String = "", compact: Boolean = false) {
    val wide = LocalPageLayout.current.wide
    Row(Modifier.fillMaxWidth().clip(small).action { go(page) }
        .heightIn(min = if (wide && !compact) 46.dp else 38.dp).padding(horizontal = if (wide) 13.dp else 9.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(if (wide) 20.dp else 18.dp), tint = colors.primary)
        Line(page.label, Modifier.weight(1f))
        if (status.isNotBlank()) Caption(status)
        Icon(R.ChevronRight, null, Modifier.size(17.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun PreferenceNote(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 18.sp)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PreferenceActions(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically,
        content = content)
}

@Composable
internal fun PreferenceLinks(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(panelShape).background(colors.surface)
        .border(1.dp, colors.outlineVariant.copy(.60f), panelShape)
        .padding(horizontal = 6.dp, vertical = 5.dp),content = content)
    Spacer(Modifier.height(16.dp))
}

@Composable
internal fun Session.SettingsPage(content: LazyListScope.() -> Unit) {
    val page = route.page
    PreferenceFeed {
        item(key = "heading") { PreferenceHeading(page.label) }
        content()
    }
}

internal fun LazyListScope.settingGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    item(key = title) { PreferenceGroup(title, content) }
}

@Composable
internal fun Session.Pref(key: String, title: String, default: Boolean) {
    var enabled by remember(prefs, key, default) { mutableStateOf(prefs.getBoolean(key, default)) }
    Toggle(title, enabled) { prefs.putBoolean(key, it); enabled = it }
}

@Composable
internal fun SettingSlider(label: String, value: Int, range: IntRange, suffix: String, change: (Int) -> Unit) {
    var drag by remember { mutableStateOf<Int?>(null) }
    Column(Modifier.fillMaxWidth()) {
        Bar {
            Line(label, Modifier.weight(1f))
            Caption("${drag ?: value}$suffix")
        }
        // Material's continuous keyboard increment is 1% of the range. It
        // rounds to zero for e.g. font sizes. Avoid thousands of ticks for MiB.
        val span = range.last - range.first
        CodaSlider((drag ?: value).toFloat(), { drag = it.roundToInt() },
            Modifier.fillMaxWidth().height(30.dp).semantics { contentDescription = label },
            valueRange = range.first.toFloat()..range.last.toFloat(),
            steps = if (span in 2..256) span - 1 else 0,
            onValueChangeFinished = {
                val next = drag
                drag = null
                // Two quick edits may return to the last composed value.
                if (next != null && (span in 2..256 || next != value)) change(next)
            })
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coda.core.Offer
import coda.plugins.PluginIndexReview

internal fun List<Offer>.matchingPlatforms(query: String): List<Offer> {
    val term = query.trim()
    if (term.isEmpty()) return this
    return filter { it.id.contains(term, ignoreCase = true) || reviewLabel(it.title).contains(term, ignoreCase = true) }
}

internal fun PluginIndexReview.matchingOffers(query: String) = offers.matchingPlatforms(query)

internal fun hiddenSelections(visible: List<Offer>, selected: Set<String>) =
    if (selected.isEmpty()) 0 else selected.size - visible.count { it.id in selected }

// Keep explicit selections in other searches. Do not switch a plugin's source
// or downgrade an installed version as a side effect of a batch selection.
internal fun PluginIndexReview.addUpdates(visible: List<Offer>, selected: Set<String>): Set<String> =
    selected + visible.asSequence().filter { it.id !in selected && (it.id !in installed || it.id in linked) }
        .filter { it.canBatchInstall(installed) }.map { it.id }.take((limit - selected.size).coerceAtLeast(0))

@Composable
internal fun ReviewIndex(request: PluginIndexReview) {
    var selected by remember(request) { mutableStateOf(emptySet<String>()) }
    var query by remember(request) { mutableStateOf("") }
    val visible = remember(request, query) { request.matchingOffers(query) }
    val batch = remember(request, visible, selected) { request.addUpdates(visible, selected) }
    val scroll = rememberLazyListState()
    CodaSheet(request::dismiss, 580.dp, 620.dp) {
        ReviewHeading("添加插件源", R.Extension, request::dismiss)
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
            Arrangement.spacedBy(4.dp)) {
            Title(reviewLabel(request.title).ifBlank { "插件源" }, size = 16)
            Caption(reviewLabel(request.sourceLabel))
            ReviewText("勾选你要用的平台，点「读取并审核」保存列表并下载所选插件。确认权限后才安装。")
            if (request.offers.size > 1) {
                CodaInput(query, { query = it }, Modifier.fillMaxWidth(), hint = "搜索平台名称或插件 ID", search = true)
            }
            Bar {
                Caption(if (query.isBlank()) "共 ${visible.size} 项" else "找到 ${visible.size} 项", Modifier.weight(1f))
                Pill("选择新插件和更新", enabled = selected != batch) {
                    selected = batch
                }
                Pill("清空", enabled = selected.isNotEmpty()) { selected = emptySet() }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(colors.background)) {
            LazyColumn(Modifier.fillMaxSize(), scroll,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (visible.isEmpty()) item {
                    Caption(if (request.offers.isEmpty()) "此插件源暂无插件" else "没有匹配的插件", Modifier.padding(8.dp))
                }
                items(visible, key = { it.id }) { offer ->
                    val current = request.installed[offer.id]
                    val compatible = offer.note != "宿主版本不兼容"
                    val checked = offer.id in selected
                    val enabled = compatible && (checked || selected.size < request.limit)
                    val changedSource = current != null && offer.id !in request.linked
                    val update = current != null && offer.canBatchInstall(request.installed)
                    val replacing = current != null && current != offer.version && !update
                    val status = when {
                        !compatible -> "宿主版本不兼容"
                        current == null -> "新插件"
                        current == offer.version -> "重新安装"
                        update -> "更新"
                        else -> "更换版本"
                    }
                    Row(Modifier.fillMaxWidth().clip(small)
                        .background(if (checked) colors.primary.copy(.09f) else colors.surface)
                        .then(if (enabled) hand else Modifier)
                        .toggleable(checked, enabled, Role.Checkbox) { check ->
                            if (!check) selected -= offer.id
                            else if (selected.size < request.limit) selected += offer.id
                        }.padding(start = 6.dp, end = 12.dp, top = 9.dp, bottom = 9.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        CodaCheck(checked, null, enabled = enabled)
                        Column(Modifier.weight(1f)) {
                            Line(reviewLabel(offer.title).ifBlank { reviewLabel(offer.id) },
                                weight = FontWeight.Medium,
                                color = if (compatible) colors.onSurface else colors.onSurfaceVariant)
                            val version = reviewLabel(offer.version)
                            Caption(if (current == null) version else "${reviewLabel(current)} → $version")
                            Caption(reviewLabel(offer.id))
                            if (offer.note.isNotBlank()) Caption(reviewLabel(offer.note).take(100))
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Line(status, size = 12,
                                color = if (!compatible || replacing) colors.error else colors.onSurfaceVariant)
                            if (compatible && changedSource) Line("更换来源", size = 12, color = colors.error)
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        HorizontalDivider(color = colors.outlineVariant)
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            Arrangement.spacedBy(8.dp)) {
            val hidden = hiddenSelections(visible, selected)
            if (hidden > 0) ReviewText("已选 ${selected.size} 项，其中 $hidden 项不在当前结果里。清空搜索框可查看全部选择。")
            else Caption("已选 ${selected.size} 项  ·  每次最多 ${request.limit} 项")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                DialogButton("取消", onClick = request::dismiss)
                Spacer(Modifier.weight(1f))
                DialogButton("仅保存插件源") { request.accept(emptyList()) }
                DialogButton("读取并审核", primary = true, enabled = selected.isNotEmpty()) {
                    request.accept(selected.toList())
                }
            }
        }
    }
}

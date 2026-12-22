// SPDX-License-Identifier: AGPL-3.0-or-later
// The batch overview and individual edits follow Coda Android PluginBatchUi.
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.plugins.LxAccessMode
import coda.plugins.LxBatchReview
import coda.plugins.LxChoice

internal fun reviewedScripts(pages: List<LxDraft>, invalid: (Int) -> Unit): Map<Int, LxChoice>? {
    val choices = linkedMapOf<Int, LxChoice>()
    for ((index, page) in pages.withIndex()) {
        if (!page.selected) continue
        val choice = page.read()
        if (choice == null) {
            invalid(index)
            return null
        }
        choices[index] = choice
    }
    return choices.takeIf { it.isNotEmpty() }
}

@Composable
internal fun ReviewLxBatch(request: LxBatchReview, defaults: Set<ImportDefault>) {
    val pages = remember(request) { request.pages.map { LxDraft(it, defaults) } }
    val selected = pages.filter { it.selected }
    val editing = request.pages.first().editing
    var index by remember { mutableIntStateOf(-1) }
    val page = pages.getOrNull(index)
    val back: () -> Unit = { if (page == null) request.dismiss() else index = -1 }
    CodaSheet(back, width = 620.dp, height = 665.dp) {
        ReviewHeading(when {
            page != null -> "调整 LX 音源（${index + 1} / ${pages.size}）"
            editing -> "批量管理 LX 权限"
            else -> "批量导入 LX 音源"
        }, R.GraphicEq, back)
        key(index) {
            ReviewBody(Modifier.weight(1f)) {
                if (page != null) LxEditor(page)
                else {
                    ReviewGroup("本次选择") {
                        BatchRow("LX 音源", pages.size, selected.size) { on -> pages.forEach { it.selected = on } }
                        ReviewText("只授权信任的脚本。下方可逐项调整，确认后才会保存。未选音源保持原状。")
                    }
                    if (selected.isNotEmpty()) LxCommonAccess(selected)
                    ReviewGroup("逐项调整") {
                        pages.forEachIndexed { i, draft ->
                            if (i > 0) HorizontalDivider(color = colors.outlineVariant)
                            Bar {
                                CodaCheck(draft.selected, { draft.selected = it })
                                Column(Modifier.weight(1f)) {
                                    Line(reviewLabel(draft.request.text.substringBefore('\n')))
                                    Caption(draft.summary())
                                }
                                Pill("调整") { index = i }
                            }
                        }
                    }
                }
            }
        }
        if (page != null) {
            ReviewActions("返回批量审核", { if (page.read() != null) index = -1 }, null,
                summary = if (page.selected) "此项已选中" else "此项未选中", error = page.error)
        } else {
            val count = selected.size
            val enabled = selected.count { it.request.enabled && !it.offline }
            ReviewActions(if (editing) "保存 $count 项" else "导入 $count 项", {
                reviewedScripts(pages) { index = it }?.let(request::accept)
            }, request::dismiss, "已选 $count / ${pages.size}   ·   启用 $enabled 项", enabled = count > 0)
        }
    }
}

private fun LxDraft.summary() = buildList {
    if (!request.enabled || offline) add("停用")
    add(when (mode) {
        LxAccessMode.Offline -> "不联网"
        LxAccessMode.Strict -> "按地址授权"
        LxAccessMode.Public -> "公网 HTTPS"
    })
    if (!offline && automatic) add("自动匹配")
    if (!offline && (askHttp || allListed)) add(if (allListed) "所列 HTTP" else "询问 HTTP")
    if (keep) add("保存原址")
}.joinToString(" · ")

@Composable
private fun LxCommonAccess(selected: List<LxDraft>) {
    val online = selected.filterNot { it.offline }
    val listed = online.filter { it.request.httpOrigins.isNotEmpty() }
    ReviewGroup("对已选音源统一设置") {
        ReviewText("允许公网 HTTPS 后，音源可访问任意公网域名。自动匹配会发送公开曲目信息，可能消耗额度。曾拒绝的地址仍会被阻止。")
        val all = selected.all { it.mode == LxAccessMode.Public && it.automatic }
        Pill(if (all) "已允许公网 HTTPS 和自动匹配" else "允许公网 HTTPS 和自动匹配", R.DoneAll, true, enabled = !all) {
            selected.forEach { it.mode = LxAccessMode.Public; it.automatic = true }
        }
        if (listed.isNotEmpty()) {
            HorizontalDivider(color = colors.outlineVariant)
            var open by remember { mutableStateOf(false) }
            ReviewToggle("一键允许各自所列 HTTP 地址（${listed.sumOf { it.request.httpOrigins.size }} 个）",
                listed.all { it.allListed }, "已选 ${listed.count { it.allListed }} / ${listed.size} 个音源。明文 HTTP 可能被窃听或篡改，请只允许可信地址。") { on ->
                listed.forEach { it.listedHttp = on }
            }
            Disclosure("查看每个音源的 HTTP 地址", open) { open = !open }
            if (open) listed.forEach { draft ->
                ReviewText(reviewLabel(draft.request.text.substringBefore('\n')), true)
                ReviewText(draft.request.httpOrigins.sorted().joinToString("\n"))
            }
        }
    }
    ReviewGroup("联网方式与自动匹配") {
        Column(Modifier.selectableGroup()) {
            fun setMode(mode: LxAccessMode) = selected.forEach { it.mode = mode }
            AccessOption("按地址授权", "第一次连接新的 HTTPS 地址时询问。",
                selected.all { it.strict }) { setMode(LxAccessMode.Strict) }
            AccessOption("允许所有公网域名", "可向任意公网域名发送 HTTPS 请求，不再逐个询问。",
                selected.all { it.mode == LxAccessMode.Public }) { setMode(LxAccessMode.Public) }
            AccessOption("暂不授权", "只保存脚本，停止运行。", selected.all { it.offline }) { setMode(LxAccessMode.Offline) }
        }
        if (online.isEmpty()) return@ReviewGroup
        BatchRow("允许自动匹配", online.size, online.count { it.automatic }) { on ->
            online.forEach { it.automatic = on }
        }
        BatchRow("启动时不联网", online.size, online.count { it.offlineStartup }) { on ->
            online.forEach { it.offlineStartup = on }
        }
        if (listed.isEmpty()) {
            ReviewText("明文 HTTP 可能被窃听或篡改。请只允许可信地址。")
        }
        BatchRow("遇到新 HTTP 地址时询问", online.size, online.count { it.askHttp || it.allListed }) { on ->
            online.forEach { it.askHttp = on; if (!on) it.listedHttp = false }
        }
        ReviewText("允许所列地址后，遇到其他 HTTP 地址仍会询问。关闭询问会同时关闭 HTTP 访问。保存更新原址需逐项确认。")
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.plugins.*

@Composable
internal fun ReviewLxAddress(request: LxAddressReview) {
    CodaDialog("允许音源访问这个地址吗？", request::dismiss, "允许", { request.accept(true) },
        cancel = null, secondary = { DialogButton("拒绝") { request.accept(false) } }) {
        ReviewText("音源“${reviewLabel(request.name)}”可能向此地址发送歌曲信息。")
        Surface(Modifier.fillMaxWidth(), shape = small, color = colors.background) {
            Box(Modifier.padding(12.dp)) { ReviewText(request.origin, emphasized = true) }
        }
        if (request.origin.startsWith("http://")) ReviewWarning("明文 HTTP 可能被窃听或篡改。仅允许读取此地址的公开数据和音频。")
        ReviewText("选择仅对该协议、域名和端口生效。可在音源授权设置中清除记录。")
    }
}

internal class LxDraft(val request: LxReview, defaults: Set<ImportDefault> = ImportDefault.standard) {
    private val initial = defaults.takeIf { request.firstImport && !request.editing }.orEmpty()
    var selected by mutableStateOf(true)
    var mode by mutableStateOf(request.mode)
    var value by mutableStateOf((request.hosts - "*").sorted().joinToString("\n"))
    var keep by mutableStateOf(request.keepOrigin)
    var automatic by mutableStateOf(request.automatic || ImportDefault.LxAutomatic in initial)
    var offlineStartup by mutableStateOf(request.offlineStartup || ImportDefault.LxOfflineStartup in initial)
    var askHttp by mutableStateOf(request.askHttp || ImportDefault.LxAskHttp in initial)
    var listedHttp by mutableStateOf<Boolean?>(null)
    val allListed get() = listedHttp ?: (request.httpOrigins.isNotEmpty() && request.approved.containsAll(request.httpOrigins))
    var resetDenied by mutableStateOf(false)
    var resetApproved by mutableStateOf(false)
    var expanded by mutableStateOf(false)
    var error by mutableStateOf("")
    val strict get() = mode == LxAccessMode.Strict
    val offline get() = mode == LxAccessMode.Offline

    fun read(): LxChoice? = try {
        val hosts = if (strict && value.isNotBlank()) request.validate(value) else emptySet()
        require("*" !in hosts) { "如需访问所有公网域名，请选择对应的授权方式。" }
        error = ""
        LxChoice(hosts, keep && request.origin != null, automatic && !offline, mode,
            resetDenied = strict && resetDenied, resetApproved = strict && resetApproved,
            offlineStartup = offlineStartup, askHttp = !offline && (askHttp || allListed),
            allowListedHttp = listedHttp)
    } catch (e: IllegalArgumentException) {
        expanded = true
        error = e.message ?: "请检查高级设置中的域名。"
        null
    }
}

@Composable
internal fun ReviewLx(request: LxReview, defaults: Set<ImportDefault>) {
    val draft = remember(request) { LxDraft(request, defaults) }
    val confirm = when {
        draft.offline -> "仅保存"
        request.editing -> "保存设置"
        else -> "确认导入"
    }
    ReviewDialog(request, if (request.editing) "LX 音源授权" else "导入 LX 音源", R.GraphicEq, confirm, {
        draft.read()?.let(request::accept)
    }, draft.error, height = 660) { LxEditor(draft) }
}

@Composable
internal fun LxEditor(draft: LxDraft) {
    with(draft) {
        val metadata = request.text.substringBefore("\nSHA-256  ")
        ReviewText(metadata, emphasized = true)
        ReviewGroup("网络访问") {
            ReviewToggle("允许自动匹配", automatic && !offline,
                "手动选择或测速会提供歌名、歌手、专辑、时长和平台标识。开启后，播放时也可自动向音源提供这些信息，可能消耗额度。",
                enabled = !offline) {
                automatic = it
            }
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                fun select(choice: LxAccessMode) {
                    mode = choice
                    error = ""
                }
                AccessOption("按地址授权", "遇到未授权的 HTTPS 域名或端口时询问，无需预先填写。", strict) {
                    select(LxAccessMode.Strict)
                }
                AccessOption("允许所有公网域名", "音源可通过 HTTPS 向任意公网域名发送歌曲信息，访问前不再询问。",
                    mode == LxAccessMode.Public) { select(LxAccessMode.Public) }
                AccessOption("暂不授权", "仅保存音源，不运行脚本。", offline) { select(LxAccessMode.Offline) }
            }
            if (!offline) {
                HorizontalDivider(color = colors.outlineVariant)
                if (request.httpOrigins.isNotEmpty()) {
                    var showHttp by remember { mutableStateOf(false) }
                    ReviewToggle("一键允许所列 HTTP 地址（${request.httpOrigins.size} 个）", allListed,
                        "允许此音源使用下列地址。其他地址仍会询问。HTTP 内容可能被窃听或篡改。") {
                        listedHttp = it
                    }
                    Disclosure("查看 HTTP 地址", showHttp) { showHttp = !showHttp }
                    if (showHttp) ReviewText(request.httpOrigins.joinToString("\n"))
                }
                if (!allListed) {
                    val hint = if (request.httpOrigins.isEmpty()) "首次使用时询问。HTTP 内容可能被窃听或篡改。"
                    else "仅在首次使用未授权的地址时询问。"
                    ReviewToggle("逐个询问 HTTP 地址", askHttp, hint) {
                        askHttp = it
                    }
                }
                ReviewToggle("启动时不联网", offlineStartup,
                    "适合启动检查失败的音源。播放时仍按上方设置授权。") {
                    offlineStartup = it
                }
            }
            if (mode == LxAccessMode.Public && request.denied.isNotEmpty()) {
                ReviewText("此前拒绝的 ${request.denied.size} 个地址仍会被阻止。可在「按地址授权」的高级设置中清除记录。")
            }
            if (strict) {
                HorizontalDivider(color = colors.outlineVariant)
                val summary = buildList {
                    if (value.isNotBlank()) add("已填域名")
                    if (request.approved.isNotEmpty() && !resetApproved) add("已允许 ${request.approved.size}")
                    if (request.denied.isNotEmpty() && !resetDenied) add("已拒绝 ${request.denied.size}")
                }
                Disclosure((listOf("高级设置") + summary).joinToString("  ·  "), expanded) { expanded = !expanded }
                if (expanded) {
                    HostEditor(request.suggestions, value) {
                        value = it
                        error = ""
                    }
                    OriginHistory("允许", request.approved, resetApproved) {
                        resetApproved = it
                        listedHttp = if (it) false else null
                    }
                    OriginHistory("拒绝", request.denied, resetDenied) { resetDenied = it }
                }
            }
        }
        val digest = request.text.substringAfter("\nSHA-256  ", "")
        if (request.origin != null || digest.isNotBlank()) ReviewGroup("其他设置") {
            request.origin?.let { origin ->
                ReviewToggle("保存原址以便手动检查更新", keep,
                    "$origin\n将保存完整链接。如含密钥，请勿勾选。") { keep = it }
            }
            if (digest.isNotBlank()) {
                var showDigest by remember { mutableStateOf(false) }
                if (request.origin != null) HorizontalDivider(color = colors.outlineVariant)
                Disclosure("脚本校验值", showDigest) { showDigest = !showDigest }
                if (showDigest) PluginDigest(digest)
            }
        }
    }
}

@Composable
internal fun AccessOption(title: String, detail: String, selected: Boolean, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(small).then(hand)
        .then(if (selected) Modifier.background(colors.primary.copy(.075f)) else Modifier)
        .selectable(selected, role = Role.RadioButton, onClick = select).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, modifier = Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            Line(title, weight = FontWeight.Medium)
            Text(detail, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun HostEditor(suggestions: List<String>, value: String, change: (String) -> Unit) {
    val domains = remember(value) { LxDomainInput(value) }
    ReviewText("预授权适用于该域名的所有 HTTPS 端口。每行填写一个域名，留空即可在访问时逐一确认。")
    ReviewEditor(value, "例如 music.example.org", change = change)
    if (suggestions.isNotEmpty()) {
        ReviewText("脚本中发现的域名可能包含无关链接，请只勾选信任的域名。")
        suggestions.forEach { domain ->
            ReviewToggle(domain, domain in domains) { change(domains.toggle(domain, it)) }
        }
    }
}

@Composable
private fun OriginHistory(decision: String, origins: Set<String>, clear: Boolean, change: (Boolean) -> Unit) {
    if (origins.isEmpty()) return
    HorizontalDivider(color = colors.outlineVariant)
    ReviewToggle("清除已${decision}的地址记录（${origins.size}）", clear, change = change)
    ReviewText(origins.sorted().joinToString("\n"))
}

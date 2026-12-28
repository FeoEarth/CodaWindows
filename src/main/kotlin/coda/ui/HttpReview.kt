// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.plugins.AddressChoice
import coda.plugins.AddressReview
import coda.plugins.AddressUse
import coda.plugins.HttpMode

private const val httpRisk = "HTTP 链接和内容可能被窃听或篡改。请只授权可信来源。"
private const val publicScope = "允许匿名读取任意公网域名的接口和音频，含未声明的地址和重定向。已拒绝的地址仍会被阻止。"

@Composable
internal fun HttpOptions(mode: HttpMode?, batch: Boolean = false, title: Boolean = true, change: (HttpMode) -> Unit) {
    if (title) ReviewText(when {
        mode == null -> "HTTP 访问 · 已选项目设置不同"
        batch -> "HTTP 访问 · 仅应用于已选且允许联网的项目"
        else -> "HTTP 访问"
    }, emphasized = true)
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        AccessOption("禁止 HTTP", "禁止明文访问，保存授权时清除已允许的 HTTP 地址。", mode == HttpMode.Blocked) { change(HttpMode.Blocked) }
        AccessOption("按地址询问", "首次访问新域名或端口时询问，记住选择。", mode == HttpMode.Ask) { change(HttpMode.Ask) }
        AccessOption("允许公网 HTTP", publicScope, mode == HttpMode.Public) { change(HttpMode.Public) }
    }
    if (mode != HttpMode.Blocked) ReviewWarning(httpRisk)
}

@Composable
internal fun ReviewAddress(request: AddressReview) {
    val http = request.origin.startsWith("http://")
    val owner = if (request.use == AddressUse.Lx) "音源" else "插件"
    var trust by remember(request) { mutableStateOf(false) }
    CodaDialog("允许${owner}访问这个地址吗？", request::dismiss,
        if (!trust) "允许此地址" else if (http) "允许公网 HTTP" else "允许公网 HTTPS",
        { request.accept(when {
            !trust -> AddressChoice.Allow
            http -> AddressChoice.PublicHttp
            else -> AddressChoice.PublicHttps
        }) },
        cancel = "仅跳过这次", secondary = { DialogButton("记住拒绝") { request.accept(AddressChoice.Deny) } }) {
        val purpose = when (request.use) {
            AddressUse.Lx -> "可能向此地址发送歌曲信息或读取音频"
            AddressUse.PluginRequest -> "请求读取此地址的公开数据"
            AddressUse.PluginAudio -> "请求从此地址读取音频"
        }
        ReviewText("$owner“${reviewLabel(request.name)}”$purpose。")
        ReviewText(request.origin, emphasized = true)
        if (http) {
            ReviewWarning(httpRisk)
            ReviewToggle("始终允许此${owner}使用公网 HTTP", trust, publicScope) { trust = it }
        } else if (request.use == AddressUse.Lx) {
            ReviewToggle("始终允许此音源使用公网 HTTPS", trust,
                "音源可向任意公网域名发送歌曲信息，不再逐个询问。已拒绝的地址仍会被阻止。HTTP 设置不变。") { trust = it }
        }
        ReviewText("拒绝会记住当前协议、域名和端口，可在权限设置中撤销。跳过不会保存选择。")
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import coda.core.*
import coda.online.permissionLabels

private val modeLabels = linkedMapOf("Enabled" to "启用", "MatchOnly" to "只用于匹配", "Disabled" to "停用")
internal fun Extension.sourceModeLabel(mode: String) =
    if (enabled) modeLabels[mode] ?: "未知状态" else "停用"

private val capabilities = mapOf(
    "search" to "搜索", "songs" to "歌曲资料", "playback.audio" to "播放", "reports" to "播放记录",
    "lyrics" to "歌词", "auth" to "登录", "library" to "资料库", "catalog" to "详情",
    "recommendations" to "推荐", "explore" to "探索", "mutations" to "编辑", "covers" to "封面",
    "coda.home" to "首页", "coda.charts" to "排行榜", "coda.browse" to "浏览", "coda.comments" to "评论",
    "coda.cloud" to "云盘", "coda.stats" to "统计", "coda.settingsSync" to "设置同步",
)

internal fun describeCapabilities(requires: Set<String>) =
    requires.joinToString("、") { capabilities[it.substringBefore('@')] ?: it }

private val highlights = listOf("search","playback.audio","lyrics","auth","library","recommendations","coda.cloud",
    "coda.comments","explore","catalog","songs")

internal fun capabilitySummary(requires: Set<String>): String {
    val declared = requires.mapTo(mutableSetOf()) { it.substringBefore('@') }
    return highlights.filter { it in declared }.take(4).joinToString("、") { capabilities.getValue(it) }
}

@Composable
internal fun Session.PluginDetail(plugin: Extension?) {
    if (plugin == null) {
        Blank(R.Extension, "插件已卸载", "可以返回列表管理其他插件。") {
            Pill("返回插件列表") { if (!back()) go(Page.Plugins) }
        }
        return
    }
    val details = plugin.details
    val approved = details?.approved != false
    val id = plugin.id
    val name = reviewLabel(plugin.name)
    var logs by remember(id, plugin) { mutableStateOf(online.pluginLog(id)) }
    var expanded by remember { mutableStateOf(false) }
    PreferenceFeed {
        item {
            PreferenceHeading("插件详情")
            Panel {
                Bar {
                    PluginIcon(plugin, 46)
                    Column(Modifier.weight(1f)) {
                        Title(name, size = 17)
                        Caption(listOfNotNull(plugin.version, details?.author?.let(::reviewLabel)).joinToString("  ·  "))
                    }
                    PluginStatus(plugin)
                    CodaSwitch(plugin.enabled, { work { online.enable(id, it) } }, enabled = approved)
                }
                details?.description?.let { PreferenceNote(it.take(1200)) }
                plugin.error?.let { Text(it, color = colors.error, fontSize = 13.sp) }
                PreferenceActions {
                    if (!approved) Pill("重新审核权限", R.Security, true) { work { online.permissions(id) } }
                    if (plugin.updateable) Pill("检查更新", R.Update) { work { notify(if (online.update(id)) "更新完成" else "未发现新版本") } }
                    Pill("重新启动", R.Refresh, enabled = plugin.enabled && approved) {
                        work("已重新启动") { online.restart(id); logs = online.pluginLog(id) }
                    }
                    if (plugin.rollback) Pill("回退版本") {
                        ask("回退到上一版本？", "将恢复 $name 的上一个版本并移除服务配置。", "回退") { work { online.rollback(id) } }
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
        }
        if (plugin.services.isNotEmpty()) item {
            PreferenceGroup("签名服务") {
                if (!approved) {
                    PreferenceNote("请先重新审核插件权限，再配置签名服务。")
                    Pill("重新审核权限", R.Security) { work { online.permissions(id) } }
                } else {
                    PreferenceNote("游客和账号需分别授权。登录或切换账号后，请在这里确认当前账号的授权。")
                    plugin.services.forEach { (key, endpoint) ->
                        ServiceConfiguration(id, key, endpoint, details?.serviceRecommendations?.get(key),
                            details?.servicePresets?.get(key), details?.serviceIssues?.get(key))
                        details?.serviceDescriptions?.get(key)?.let { PreferenceNote(it) }
                    }
                }
            }
        }
        item {
            PreferenceGroup("平台与音源") {
                plugin.modes.forEach { (source, mode) ->
                    val info = details?.sources?.get(source)
                    Bar {
                        SourceMark(info, info?.name ?: source, 30)
                        Column(Modifier.weight(1f)) {
                            Line(reviewLabel(info?.name ?: source), size = 14)
                            info?.let { PreferenceNote(describeCapabilities(it.requires)) }
                        }
                        if (approved) Choices(plugin.sourceModeLabel(mode),
                            modeLabels.map { (value, label) ->
                                label to { work { online.mode(id, source, value) } }
                            })
                        else Caption("待授权")
                    }
                    info?.notice?.takeIf(String::isNotBlank)?.let { ReviewWarning(it.take(500)) }
                }
                PreferenceNote("只用于匹配的来源不会作为平台显示，仅为其他平台的歌曲提供音源和歌词。自动跨源匹配需要单独授权。")
            }
        }
        item {
            PreferenceGroup("权限与网络") {
                val granted = plugin.permissions.map { permissionLabels[it] ?: it }
                val denied = details?.declaredPermissions.orEmpty() - plugin.permissions
                PreferenceNote("已授权    " + granted.joinToString("、").ifBlank { "无" })
                if (denied.isNotEmpty()) PreferenceNote("未授权    " + denied.joinToString("、") { permissionLabels[it] ?: it })
                PreferenceNote("允许的域名    " + plugin.hosts.sorted().joinToString().ifBlank { "无" })
                val blocked = details?.declaredHosts.orEmpty() - plugin.hosts
                if (blocked.isNotEmpty()) PreferenceNote("未授权的域名    " + blocked.sorted().joinToString())
                if (details != null && approved) {
                    if (details.addressGrants.isNotEmpty()) PreferenceNote("额外授权地址    " + details.addressGrants.joinToString())
                    val enabled = buildList {
                        if (details.loginPage) add("交互登录网页")
                        if (details.dynamicMedia) add("动态音频地址")
                        if ("automatic" !in details.deniedFeatures) add("自动跨源匹配")
                    }
                    if (enabled.isNotEmpty()) PreferenceNote("额外授权    " + enabled.joinToString("、"))
                }
                PreferenceActions {
                    Pill(if (approved) "管理权限" else "重新审核权限", R.Security) { work { online.permissions(id) } }
                    if (approved) Pill("撤销权限", R.Block) {
                        ask("撤销权限？", "将停用 $name，删除账号、Cookie、插件存储、服务配置与回退版本。", "撤销", destructive = true) {
                            work { online.revoke(id) }
                        }
                    }
                }
            }
        }
        item {
            PreferenceGroup("来源与验证") {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PreferenceNote("标识    $id")
                        if (details != null) {
                            PreferenceNote("来源    ${details.origin}")
                            PreferenceNote("插件包签名公钥    " + (details.signedBy ?: "未签名"))
                            PluginDigest(details.digest)
                        }
                    }
                }
            }
        }
        item {
            PreferenceGroup("运行日志") {
                if (logs.isEmpty()) PreferenceNote("暂无记录")
                else SelectionContainer { PreferenceNote(logs.takeLast(if (expanded) 100 else 4).joinToString("\n")) }
                PreferenceActions {
                    if (logs.size > 4) Pill(if (expanded) "收起" else "全部 · ${logs.size}") { expanded = !expanded }
                    Pill("查看插件诊断", Mirror.Article) { go(Page.Logs, id) }
                    Pill("刷新", R.Refresh) { logs = online.pluginLog(id) }
                    Pill("清空日志", enabled = logs.isNotEmpty()) {
                        ask("清空插件日志？", name, "清空", destructive = true) { online.clearPluginLog(id); logs = emptyList() }
                    }
                }
            }
        }
        item {
            PreferenceGroup("数据管理") {
                PreferenceNote("清除数据会删除账号、Cookie、插件存储和服务配置。卸载还会移除插件文件及回退版本。")
                PreferenceActions {
                    Pill("清除数据") {
                        ask("清除插件数据？", "将永久删除 $name 当前版本和回退版本保存的账号、Cookie、本地存储和服务令牌。", "清除", destructive = true) {
                            work { online.clearData(id); logs = online.pluginLog(id) }
                        }
                    }
                    Pill("卸载插件", R.DeleteOutline) {
                        ask("卸载插件？", "将删除 $name 及其账号和数据。此操作无法撤销。", "卸载", destructive = true) {
                            work { online.uninstall(id); if (route.page == Page.PluginDetail && route.id == id) back() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.ServiceConfiguration(id: String, key: String, endpoint: String, recommended: String?, preset: String?, issue: AccessIssue?) {
    fun review(url: String) {
        fun save() = work("服务配置已更新") { online.service(id, key, url, "") }
        if (endpoint.isNotEmpty() && endpoint != url) {
            ask("切换签名服务？", "保存后将改用 $url，原有令牌和授权不会转移。", "继续审核") { save() }
        } else save()
    }
    Bar {
        Line(key, Modifier.weight(1f))
        Caption(if (endpoint.isEmpty()) "未配置" else issue?.label ?: "当前身份已授权")
        if (recommended != null) Pill("智能优选", R.VerifiedUser, endpoint.isEmpty()) { review(recommended) }
        Pill("配置服务", R.Tune) {
            ask("配置签名服务 · $key", "输入可信服务提供的完整公网 HTTPS 地址，包含签名接口路径。请勿附带令牌或查询参数。",
                "下一步", endpoint.ifEmpty { recommended ?: preset.orEmpty() }, hint = "https://…", https = true) { url ->
                if (coda.plugins.signerEndpoint(url) == null) {
                    notify("签名地址无效。请使用公网 HTTPS 地址，去掉账号、查询参数和片段。")
                    return@ask
                }
                review(url)
            }
        }
        if (endpoint.isNotBlank()) Glyph(R.Clear, "移除配置") {
            ask("移除服务配置？", "将删除 $key 的服务地址和访问令牌。", "移除", destructive = true) { work { online.service(id, key, "", "") } }
        }
    }
    if (preset != null && preset != recommended) {
        Bar {
            Caption(preset, Modifier.weight(1f))
            Pill("插件建议") { review(preset) }
        }
    }
    if (recommended != null) PreferenceNote("智能优选 · $recommended\n仅在本机推荐，确认授权后才会发送请求。")
}

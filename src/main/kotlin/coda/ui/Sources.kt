// SPDX-License-Identifier: AGPL-3.0-or-later
// Installed plugin rows adapted from Coda 0.1.7 PluginRow and PluginStatusDot.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.accessHelp
import coda.online.installationProblem
import coda.online.packageSourceLabel
import coda.plugins.lxHttpsUrl
import coda.plugins.isNewerPluginVersion
import coda.library.publicRecording
import kotlinx.coroutines.*

/** Must match PluginPackages.inspectUrl and preserve opaque local index identities. */
internal fun subscriptionKey(input: String): String =
    if (input.startsWith("local:")) input else lxHttpsUrl(input).toASCIIString()

// A catalog can contain an older version of a plugin installed from another
// subscription. Never include such replacements in a bulk update.
internal fun Offer.canBatchInstall(versions: Map<String, String>): Boolean {
    if (note == "宿主版本不兼容") return false
    val installed = versions[id] ?: return true
    return runCatching { isNewerPluginVersion(version, installed) }.getOrDefault(false)
}

internal fun PlatformState.catalogUpdates(): List<Pair<String, Offer>> {
    val versions = plugins.filterNot { it.lx }.associate { it.id to it.version }
    return subscriptions.flatMap { url ->
        indexes[url]?.offers.orEmpty().filter { it.id in versions && it.canBatchInstall(versions) }
            .map { url to it }
    }.sortedBy { it.second.title }
}

private const val offerLimit = coda.plugins.PLUGIN_BATCH_LIMIT
internal fun firstCompatibleOffers(offers: List<Offer>): List<String> = offers.asSequence()
    .filter { it.note != "宿主版本不兼容" }.map { it.id }.distinct().take(offerLimit).toList()

internal fun updateOfferSelection(chosen: MutableList<String>, id: String, checked: Boolean) {
    if (!checked) chosen.remove(id)
    else if (chosen.size < offerLimit && id !in chosen) chosen.add(id)
}

@Composable
internal fun Session.Sources() {
    val state by online.state.collectAsState()
    key(route) {
        when (route.page) {
            Page.Account -> MusicAccounts(state)
            Page.PluginIndexes -> PluginIndexes(state)
            Page.PluginDetail -> PluginDetail(state.plugins.firstOrNull { it.id == route.id && !it.lx })
            Page.CustomSources -> CustomSources(state.plugins.filter { it.lx })
            else -> InstalledPlugins(state)
        }
    }
}

@Composable
private fun Session.PluginImportButtons(lx: Boolean = false) {
    var links by remember { mutableStateOf(false) }
    if (links) PluginLinks({ links = false }) { urls ->
        links = false
        importPlugins(urls)
    }
    Pill("从文件导入", R.Add, true, busy == 0) {
        choose("选择插件或音源", multi = true, extensions = coda.plugins.pluginFileExtensions) { importPlugins(it) }
    }
    Pill("从链接导入", R.Link, enabled = busy == 0) { links = true }
    if (lx) Pill("从剪贴板导入", R.ContentPaste, enabled = busy == 0) {
        work {
            val data = withContext(Dispatchers.IO) {
                val clipboard = java.awt.Toolkit.getDefaultToolkit().systemClipboard
                val format = java.awt.datatransfer.DataFlavor.stringFlavor
                if (!clipboard.isDataFlavorAvailable(format)) null else clipboard.getData(format) as? String
            }
            check(!data.isNullOrBlank()) { "剪贴板里没有音源。请先复制音源链接或脚本。" }
            // A script can contain examples of cookie headers as code.
            if (!data.trimStart().startsWith('/')) check(!looksLikeLoginData(data)) { LOGIN_PASTE_HINT }
            online.importLxClipboard(data)
            notify("已处理剪贴板内容，请查看音源或插件状态")
        }
    }
}

internal data class PlatformStep(val label: String, val page: Page, val id: String = "")

// No platform, a disabled plugin and a signed-out platform need different actions.
internal fun PlatformState.platformStep(members: Set<String> = emptySet(), provider: String? = null): PlatformStep {
    if (members.isNotEmpty()) {
        val supported = sources.filter { s -> !s.matchOnly && s.members.any { it in members } && s.problem == null }
        supported.firstOrNull { s -> !s.account.isNullOrBlank() || accounts.any { it.sourceId == s.id && !it.expired } }
            ?.let { return PlatformStep("管理账号", Page.Account, it.id) }
        supported.firstOrNull { it.canSignIn() }?.let { return PlatformStep("登录账号", Page.Account, it.id) }
    }
    val installed = plugins.any { !it.lx && when {
        provider != null -> provider in it.sources
        members.isNotEmpty() -> !it.enabled || it.error != null || it.modes.values.any { mode -> mode != "Enabled" }
        else -> it.sources.isNotEmpty() || it.error != null
    } }
    return if (installed) PlatformStep("管理插件", Page.Plugins) else PlatformStep("选择音乐平台", Page.PluginIndexes)
}

internal fun Extension.statusLabel() = when {
    error != null -> "运行异常"
    lx && "net" !in permissions -> "未授权联网"
    details?.approved == false -> "待授权"
    !enabled -> "已停用"
    modes.values.any { it == "MatchOnly" } && "Enabled" !in modes.values -> "只用于匹配"
    else -> "已启用"
}

internal fun Extension.sourceSummary(): String {
    if (details?.approved == false) return "未启用 · 需确认权限"
    error?.let { return "加载失败 · ${reviewLabel(it)}" }
    // Single-source rows already show the package name and its status.
    // Preserve per-platform modes where they differ from the package.
    val single = details?.sources?.values?.singleOrNull()
    if (single != null && (!enabled || modes[single.id] in setOf("Enabled","MatchOnly"))) {
        val label = reviewLabel(single.name).takeUnless { it.isBlank() || it.equals(reviewLabel(name),ignoreCase = true) }
        val features = capabilitySummary(single.requires).ifBlank { null }
        return listOfNotNull(label,features).joinToString(" · ").ifBlank { single.id }
    }
    return modes.entries.joinToString("，") { (id, mode) ->
        val source = details?.sources?.get(id)?.name ?: id
        "${reviewLabel(source)} · ${sourceModeLabel(mode)}"
    }.ifBlank { sources.joinToString("、") { reviewLabel(it) } }
}

@Composable
internal fun PluginStatus(plugin: Extension) {
    val tint = when {
        plugin.error != null -> colors.error
        plugin.details?.approved == false -> Color(0xFFE69928)
        plugin.enabled -> Color(0xFF32AF60)
        else -> colors.onSurfaceVariant.copy(.65f)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).background(tint, CircleShape))
        Caption(plugin.statusLabel())
    }
}

@Composable
private fun Session.InstalledPlugins(state: PlatformState) {
    val plugins = state.plugins.filterNot { it.lx }
    val updates = remember(state) { state.catalogUpdates() }
    PreferenceFeed {
        item {
            PreferenceHeading("插件")
            if (plugins.any { it.error != null || it.details?.approved == false }) {
                PreferenceNote("有插件需要处理，请打开对应插件查看错误或审核权限。", Modifier.padding(bottom = 12.dp))
            }
            PreferenceGroup("已安装 · ${plugins.size}") {
                if (plugins.isEmpty()) {
                    PreferenceNote("先选常用的音乐平台，确认插件权限后安装。也可以把已有的插件包拖到窗口里。")
                    Pill("选择音乐平台", R.RssFeed, true) { go(Page.PluginIndexes) }
                } else {
                    PlatformActions(state,plugins)
                }
                plugins.forEachIndexed { index, plugin ->
                    if (index > 0) HorizontalDivider(color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth().clip(small).action { go(Page.PluginDetail, plugin.id) }.padding(4.dp),
                        Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        PluginIcon(plugin, 36)
                        Column(Modifier.weight(1f)) {
                            Line(reviewLabel(plugin.name), size = 14)
                            Text("${plugin.version}  ·  ${plugin.sourceSummary()}", maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
                            if (plugin.services.isNotEmpty()) {
                                val status = when {
                                    plugin.services.values.any { it.isBlank() } -> "待配置"
                                    plugin.details?.serviceIssues?.values?.any { it != null } == true -> "待授权"
                                    else -> null
                                }
                                Line("签名服务 · " + (status ?: "当前身份已授权"),
                                    size = 12, color = if (status != null) colors.primary else colors.onSurfaceVariant)
                            }
                        }
                        PluginStatus(plugin)
                        Icon(R.ChevronRight, null, Modifier.size(17.dp), colors.onSurfaceVariant)
                    }
                }
            }
            PreferenceGroup("安装与更新") {
                PreferenceActions {
                    PluginImportButtons()
                    Pill("检查全部更新", R.Update, enabled = plugins.any { it.updateable }) {
                        work { if (!online.updateAll()) notify("未发现新版本") }
                    }
                    Glyph(R.Refresh, "刷新插件") { work { online.refresh() } }
                }
                PreferenceLink(Page.PluginIndexes, R.RssFeed, "${state.subscriptions.size} 个订阅")
                PreferenceLink(Page.CustomSources, R.AudioFile, "${state.plugins.count { it.lx }} 个音源")
                ImportDefaults()
            }
            if (updates.isNotEmpty()) PreferenceGroup("订阅中可更新的插件") {
                PreferenceNote("根据已保存的订阅显示。安装前请核对插件来源、版本和权限。")
                updates.forEach { (url, offer) ->
                    Bar {
                        val installed = plugins.first { it.id == offer.id }
                        PluginIcon(installed,30)
                        Column(Modifier.weight(1f)) {
                            Line(reviewLabel(offer.title))
                            PreferenceNote("${installed.version} → ${offer.version} · ${reviewLabel(state.indexes[url]?.name.orEmpty())}")
                            Caption(packageSourceLabel(url))
                        }
                        Pill("更新", R.Update, enabled = busy == 0) {
                            work { online.installOffer(url, offer.id) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.PlatformActions(state: PlatformState, plugins: List<Extension> = emptyList()) {
    val ready = state.sources.filter { !it.matchOnly && it.problem == null }
    val search = ready.any { it.canSearch() && it.signingIssue == null }
    val signer = ready.firstOrNull { it.signingIssue != null }
    val login = ready.firstOrNull { it.canSignIn() && it.account.isNullOrBlank() }
    if (search || login != null || signer != null || plugins.size > 1) {
        PreferenceActions {
            if (search) Pill("去搜歌", R.Search, true) { runCommand(Command.Search) }
            signer?.signingIssue?.let { issue -> Pill("检查签名授权", R.VerifiedUser) { accessGuide = AccessHelp(issue, signer.id) } }
            if (login != null) Pill("登录账号", R.AccountCircle) { go(Page.Account, login.id) }
            BatchAccess(plugins)
        }
        Spacer(Modifier.height(7.dp))
    }
}

private const val exampleIndex = "https://raw.githubusercontent.com/GJY1026/coda-plugins/main/index.json"

internal fun PlatformState.installFeedback(previous: List<Extension>): String {
    val prior = previous.associateBy { it.id }
    val changed = plugins.filter { it != prior[it.id] }
    val added = changed.count { it.id !in prior }
    val result = when {
        added == 0 -> "已更新插件"
        added == changed.size -> "已安装插件"
        else -> "已安装和更新插件"
    }
    val available = sources.filter { source ->
        !source.matchOnly && source.problem == null && changed.any { it.id == source.pluginId }
    }
    if (available.any { it.signingIssue != null }) return "$result。请先检查当前身份的签名授权。"
    val search = available.any { it.canSearch() }
    return if (search) "$result。点「去搜歌」查找喜欢的音乐。"
        else "$result。可在「插件」中查看启用状态和权限。"
}

@Composable
private fun Session.PluginIndexes(state: PlatformState) {
    var active by remember { mutableStateOf<String?>(null) }
    var generation by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    var exampleFailed by remember { mutableStateOf(false) }
    val index = active?.takeIf { it in state.subscriptions } ?: state.subscriptions.firstOrNull()
    val offers = state.indexes[index]?.offers.orEmpty()
    var query by remember(index) { mutableStateOf("") }
    val visible = remember(offers, query) { offers.matchingPlatforms(query) }
    val known = remember(state.plugins) { state.plugins.filterNot { it.lx }.associateBy { it.id } }
    val versions = remember(known) { known.mapValues { it.value.version } }
    val available = remember(visible, versions) { visible.filter { it.canBatchInstall(versions) } }
    // Invalidate checked IDs when the subscription or catalog contents change,
    // including background refreshes that do not pass through inspect().
    val chosen = remember(index, offers, versions) { mutableStateListOf<String>() }
    val selected = chosen.toList()
    fun install(ids: List<String>) {
        if (index == null || ids.isEmpty() || busy != 0) return
        val n = ++generation
        feedback = ""
        work {
            val before = online.state.value.plugins
            try {
                if (ids.size == 1) online.installOffer(index, ids.single()) else online.installOffers(index, ids)
                chosen.removeAll(ids.toSet())
            } finally {
                val current = online.state.value
                if (n == generation && before != current.plugins) feedback = current.installFeedback(before)
            }
        }
    }
    fun inspect(url: String, adding: Boolean = false) {
        val n = ++generation
        work {
            loading = true
            exampleFailed = false
            feedback = "正在读取平台列表…"
            val previous = online.state.value
            try {
                val key = subscriptionKey(url)
                val entries = if (adding) {
                    online.install(url)
                    online.state.value.indexes[key]?.offers
                } else online.offers(key)
                if (generation == n) {
                    if (entries != null) active = key
                    chosen.clear()
                    feedback = when {
                        entries == null -> "已处理链接，请在插件或自定义音源中查看。"
                        entries.isEmpty() -> "插件源中没有可用插件"
                        adding && previous.plugins != online.state.value.plugins -> online.state.value.installFeedback(previous.plugins)
                        else -> "已保存列表，共 ${entries.size} 个插件。可在下方选择安装或更新。"
                    }
                }
            } catch (cancel: CancellationException) {
                // Closing the preview saves nothing. At the package review the
                // index has already been saved, and closing a summary doesn't undo installs.
                if (generation == n) {
                    val current = online.state.value
                    feedback = when {
                        current.plugins != previous.plugins -> current.installFeedback(previous.plugins)
                        current.subscriptions != previous.subscriptions -> "已保存平台列表。可在下方选择安装。"
                        else -> ""
                    }
                }
                throw cancel
            } catch (failure: Exception) {
                if (generation == n) {
                    exampleFailed = url == exampleIndex
                    feedback = "操作未完成 · " + installationProblem(failure)
                }
            } finally {
                loading = false
                if (generation != n) feedback = ""
            }
        }
    }
    fun addSource(example: Boolean) {
        if (example) {
            ask("查看第三方平台列表？", "列表由 GJY1026 在 GitHub 提供。现在只读取列表，不会自动安装插件或登录。\n\n$exampleIndex",
                "查看列表") { inspect(exampleIndex, adding = true) }
            return
        }
        ask("添加插件源", "只粘贴可信的列表地址，切勿粘贴登录数据。", "添加", "",
            https = true, hint = "https://…/index.json") { inspect(it, adding = true) }
    }
    PreferenceFeed {
        item {
            val first = state.subscriptions.isEmpty()
            PreferenceHeading(if (first) "选择音乐平台" else "插件源")
            PlatformActions(state)
            PreferenceGroup(if (first) "在线添加" else "管理订阅") {
                if (first) PreferenceNote("在第三方 GJY1026 的列表里勾选常用平台，再点「读取并审核」。确认权限后才安装。")
                PreferenceActions {
                    Pill(if (first) "查看平台列表" else "示例源 · GJY1026", R.Link, first, !loading) { addSource(true) }
                    Pill(if (first) "使用其他链接" else "添加插件源", R.Add, enabled = !loading) { addSource(false) }
                }
                if (feedback.isNotEmpty()) PreferenceNote(feedback)
            }
            val showHelp = exampleFailed && feedback.isNotEmpty()
            if (first) Title("已有文件", Modifier.padding(start = 6.dp, bottom = 7.dp), 15)
            if (first || showHelp) {
                PreferenceNote(if (showHelp)
                    "可从 GJY1026 仓库下载 ZIP，解压后选择 plugins 文件夹内的 .codaplugin 文件。"
                    else "插件包可以离线安装。订阅文件只包含列表，安装时仍需联网。")
                Spacer(Modifier.height(8.dp))
            }
            PreferenceActions {
                Pill("安装本地插件包", R.FileOpen, enabled = !loading && busy == 0) {
                    choose("选择本地插件包", multi = true, extensions = listOf("codaplugin", "codaplug", "zip")) { files ->
                        feedback = ""
                        importPlugins(files)
                    }
                }
                Pill("导入订阅文件", R.FileOpen, enabled = !loading && busy == 0) {
                    choose("选择插件源文件") { files ->
                        val file = files.firstOrNull() ?: return@choose
                        val n = ++generation
                        feedback = ""
                        val before = online.state.value.indexes
                        work {
                            online.install(file)
                            if (generation == n) {
                                online.state.value.indexes.filter { (url, entry) -> before[url] != entry }
                                    .keys.singleOrNull()?.let { active = it }
                            }
                        }
                    }
                }
                if (showHelp || index == exampleIndex) Pill("打开 GJY1026 仓库", Mirror.OpenInNew) {
                    work { withContext(Dispatchers.IO) {
                        java.awt.Desktop.getDesktop().browse(java.net.URI("https://github.com/GJY1026/coda-plugins"))
                    } }
                }
            }
        }
        items(state.subscriptions) { url ->
            val label = remember(url) { packageSourceLabel(url) }
            Row(Modifier.fillMaxWidth().clip(small).background(if (url == index) colors.primary.copy(.09f) else Color.Transparent)
                .action { generation++; feedback = ""; active = url; chosen.clear() }.padding(10.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Icon(if (url == index) R.CheckCircle else R.RssFeed, null, Modifier.size(18.dp), colors.primary)
                Column(Modifier.weight(1f)) {
                    Line(reviewLabel(state.indexes[url]?.name ?: "插件源"))
                    Caption(label)
                }
                if (!loading && !url.startsWith("local:")) Glyph(R.Refresh, "刷新订阅") { inspect(url) }
                Glyph(R.RemoveCircleOutline, "移除订阅") {
                    ask("移除订阅？", "将移除 $label。已安装的插件会保留。", "移除", destructive = true) {
                        work {
                            online.unsubscribe(url)
                            if (index == url) { generation++; feedback = ""; active = null; chosen.clear() }
                        }
                    }
                }
            }
        }
        if (index != null) item {
            Bar {
                val count = if (query.isBlank()) "${offers.size}" else "${visible.size}/${offers.size}"
                Title("插件 · $count", Modifier.weight(1f).padding(vertical = 14.dp), 16)
                if (offers.size > 1 || query.isNotEmpty())
                    Field(query, "搜索平台名称或插件 ID", Modifier.widthIn(max = 340.dp).fillMaxWidth(.65f),
                        search = true) { query = it.take(128) }
            }
            if (offers.isEmpty()) PreferenceNote("没有可用插件，可尝试刷新订阅。")
            else {
                val hidden = hiddenSelections(visible, selected.toSet())
                if (hidden > 0) PreferenceNote("已选的 $hidden 项不在当前结果里，安装时会一并审核。清空搜索框可查看全部选择。")
                if (visible.isEmpty()) PreferenceNote("没有找到匹配的平台，请换个名称或清空搜索框。")
                PreferenceActions {
                    val targets = firstCompatibleOffers(available.filterNot { it.id in selected }).take(offerLimit - selected.size)
                    Pill(when {
                        query.isNotBlank() -> "选择匹配的新插件和升级"
                        available.size > offerLimit -> "选择前 $offerLimit 项"
                        else -> "全选新插件和升级"
                    }, enabled = targets.isNotEmpty()) { targets.forEach { updateOfferSelection(chosen, it, true) } }
                    Pill("取消选择", enabled = selected.isNotEmpty()) { chosen.clear() }
                    Pill("安装所选 · ${selected.size}", R.Download, true, selected.isNotEmpty() && busy == 0) {
                        install(selected)
                    }
                }
            }
        }
        if (index != null) items(visible, key = { it.id }) { offer ->
            val current = versions[offer.id]
            val compatible = offer.note != "宿主版本不兼容"
            val checked = offer.id in selected
            val installed = current == offer.version
            val eligible = offer.canBatchInstall(versions)
            Bar {
                CodaCheck(checked, { updateOfferSelection(chosen, offer.id, it) },
                    enabled = checked || (eligible && selected.size < offerLimit))
                val plugin = known[offer.id]
                if (plugin != null && installed) PluginIcon(plugin,30) else OfferMark(offer)
                Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                    val version = if (installed || current == null) offer.version else "$current → ${offer.version}"
                    Line(reviewLabel(offer.title))
                    PreferenceNote(if (installed) "$version · 已安装" else version)
                    Caption(reviewLabel(offer.note.ifBlank { offer.id }))
                }
                if (installed) {
                    val source = state.sources.firstOrNull { it.pluginId == offer.id && it.problem == null && !it.matchOnly && it.canSearch() }
                    if (source == null) Pill("已安装 · 管理") { go(Page.PluginDetail, offer.id) }
                    else Pill("去搜歌", R.Search) {
                        runCommand(Command.Search)
                        if (route.page == Page.Search) route.platform = source.id
                    }
                }
                else Pill(when {
                    current == null -> "安装"
                    eligible -> "更新"
                    else -> "更换版本"
                }, R.Download, enabled = compatible && busy == 0) {
                    install(listOf(offer.id))
                }
            }
        }
    }
}

@Composable
private fun Session.CustomSources(plugins: List<Extension>) {
    PreferenceFeed {
        item {
            PreferenceHeading(Page.CustomSources.label)
            PreferenceActions {
                PluginImportButtons(lx = true)
                BatchAccess(plugins)
            }
            PreferenceNote("可粘贴 LX 脚本、公网直链或 Android 导出的音源。HTTP 和 HTTPS 可以分别设置。")
            ImportDefaults(lx = true)
            Spacer(Modifier.height(16.dp))
            if (plugins.isEmpty()) PreferenceNote("暂无 LX 音源。导入可信的脚本并审核网络权限后，可在音源优选中选择。")
        }
        items(plugins.sortedByDescending { it.enabled }, key = { it.id }) { plugin -> LxSource(plugin) }
    }
}

@Composable
internal fun Session.BatchAccess(plugins: List<Extension>, before: () -> Unit = {}) {
    if (plugins.size < 2) return
    Pill("批量授权", R.Security, enabled = busy == 0) {
        val ids = plugins.map { it.id }
        before()
        work {
            val saved = online.permissionsBatch(ids)
            if (saved > 0) notify("已保存 $saved 项权限设置")
        }
    }
}

@Composable
private fun Session.LxSource(plugin: Extension) {
    val id = plugin.id
    Panel {
        Bar {
            PluginIcon(plugin)
            Column(Modifier.weight(1f)) {
                Title(reviewLabel(plugin.name), size = 15)
                Caption(listOfNotNull(plugin.version.takeIf(String::isNotBlank), plugin.statusLabel()).joinToString(" · "))
            }
            CodaSwitch(plugin.enabled, { work { online.enable(id, it) } }, enabled = busy == 0)
        }
        if (plugin.lxNotice.isNotBlank()) Text(plugin.lxNotice, fontSize = 13.sp)
        var checking by remember(id) { mutableStateOf(false) }
        var measured by remember(id,plugin.version,plugin.enabled) { mutableStateOf<Long?>(null) }
        Bar {
            val result = measured
            Caption(when {
                result != null -> "解析与首段音频  $result ms"
                plugin.lxLatencyMs != null -> "最近解析耗时  ${plugin.lxLatencyMs} ms"
                else -> "手动验证音源响应时间"
            }, Modifier.weight(1f))
            Pill(if (checking) "测速中…" else "测速", R.Speed, enabled = plugin.enabled && !checking) {
                val song = player.state.value.song
                if (song == null || !song.publicRecording()) notify("请先播放受支持的公开在线歌曲")
                else ask("使用当前歌曲测速？",
                    "将把《${song.title}》的歌曲信息交给 ${plugin.name}，请求播放地址及首段音频。可能消耗音源额度与流量。","开始测速") {
                    if (!checking) work {
                        check(player.state.value.song?.key == song.key) { "播放歌曲已改变，请重新测速" }
                        checking = true
                        measured = null
                        try {
                            val ms = app.checkLxLatency(song,id)
                            measured = ms
                            notify("${plugin.name} · 解析与首段音频  $ms ms")
                        } catch (error: Exception) {
                            currentCoroutineContext().ensureActive()
                            accessGuide = error.accessHelp(if (error is LxCatalogRequired) song.sourceId else id) ?: throw error
                        } finally { checking = false }
                    }
                }
            }
        }
        plugin.error?.let { Text(it, color = colors.error) }
        PreferenceNote("来源    " + plugin.sources.joinToString("  ·  ").ifEmpty { "无" })
        PreferenceNote(if (plugin.lxAutomatic) "已授权自动匹配 · 启用时可自动请求公开歌曲音频" else "仅手动选择或测速 · 可在权限中授权自动匹配")
        PreferenceNote(when {
            "net" !in plugin.permissions -> "暂未授权联网，启用时可选择授权方式"
            "*" in plugin.hosts -> "允许公网 HTTPS · HTTP 在管理权限中单独设置"
            else -> "按地址授权 HTTPS · HTTP 在管理权限中单独设置"
        })
        PreferenceActions {
            Pill("管理权限", R.Security) { work { online.permissions(id) } }
            Pill("重新加载", R.Refresh, enabled = plugin.enabled) { work { online.restart(id) } }
            if (plugin.updateable) Pill("检查原址", R.Update) { work { notify(if (online.update(id)) "更新完成" else "脚本内容未改变") } }
            Glyph(R.Block, "撤销权限", enabled = "net" in plugin.permissions || plugin.updateable) {
                ask("撤销权限？", "将停用此脚本，撤销自动匹配与域名授权，并删除更新地址。", "撤销", destructive = true) { work { online.revoke(id) } }
            }
            Glyph(R.DeleteOutline, "删除音源") {
                ask("删除音源？", "将删除 ${reviewLabel(plugin.name)}，之后需要重新导入。", "删除", destructive = true) { work { online.uninstall(id) } }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
}

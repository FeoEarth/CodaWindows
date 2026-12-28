// SPDX-License-Identifier: AGPL-3.0-or-later
// Manifest and signature presentation adapted from Coda 0.1.7 PluginApprovalView.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.core.AccessIssue
import coda.online.permissionLabels
import coda.plugins.*

@Composable
internal fun ReviewPackages(request: PackageReview, defaults: Set<ImportDefault>) {
    val pages = remember(request) { request.pages.map { ReviewDraft(it, defaults) } }
    val multiple = pages.size > 1
    var index by remember { mutableStateOf(0) }
    val guide = request.guide?.takeIf { !multiple && !pages.first().info.installing }
    var tab by remember { mutableIntStateOf(when {
        multiple -> 3
        guide != null -> 1
        else -> 0
    }) }
    var error by remember { mutableStateOf("") }
    var validationAttempt by remember { mutableIntStateOf(0) }
    val page = pages[index]
    val selected = pages.filter { it.selected }
    val installing = page.info.installing
    val tabs = listOf("概览","权限","网络") + if (multiple) listOf("批量授权") else emptyList()
    fun focus(i: Int) {
        index = i
        if (tab == 3) tab = 0
        error = ""
    }
    CodaSheet(request::dismiss, width = if (multiple) 840.dp else 612.dp, height = 665.dp) {
        ReviewHeading(when {
            !installing -> if (multiple) "批量管理插件权限" else "插件权限"
            multiple -> "批量审核插件"
            page.info.priorVersion != null -> "更新插件"
            else -> "安装插件"
        }, R.Extension, request::dismiss)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val wide = multiple && maxWidth >= 650.dp
            Row(Modifier.fillMaxSize()) {
                if (wide) {
                    ReviewList(pages, index, ::focus)
                    VerticalDivider(color=colors.outlineVariant)
                }
                Column(Modifier.weight(1f)) {
                    if (multiple && !wide) {
                        Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            CodaCheck(page.selected, { page.selected = it })
                            Line(reviewLabel(page.manifest.name), Modifier.weight(1f))
                            Choices("${index + 1} / ${pages.size}", pages.mapIndexed { i,p ->
                                "${i + 1}   ${reviewLabel(p.manifest.name).take(30)}" to { focus(i) }
                            })
                            Glyph(R.ChevronLeft,"上一个插件",enabled=index > 0) { focus(index - 1) }
                            Glyph(R.ChevronRight,"下一个插件",enabled=index < pages.lastIndex) { focus(index + 1) }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=5.dp),
                        horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        val order = if (multiple) listOf(3,0,1,2) else tabs.indices
                        order.forEach { i ->
                            val name = tabs[i]
                            val active = i == tab
                            val source = remember { MutableInteractionSource() }
                            val hover by source.collectIsHoveredAsState()
                            val focused by source.collectIsFocusedAsState()
                            Box(Modifier.weight(1f).height(32.dp).clip(small)
                                .background(when {
                                    active -> colors.primary.copy(alpha = .095f)
                                    hover -> colors.onSurface.copy(alpha = .055f)
                                    else -> colors.surface
                                })
                                .then(if (focused) Modifier.border(1.dp, colors.primary, small) else Modifier)
                                .then(hand).selectable(active, source, null, role = Role.Tab) {
                                    if (!active) { tab = i; error = "" }
                                }, Alignment.Center) {
                                Line(name,color=if(active) colors.primary else colors.onSurfaceVariant,weight=FontWeight.Medium)
                            }
                        }
                    }
                    HorizontalDivider(color=colors.outlineVariant)
                    key(index,tab,validationAttempt) {
                        ReviewBody(Modifier.weight(1f)) {
                            if (tab < 3) {
                                Column {
                                    if (!multiple || wide) Line(reviewLabel(page.manifest.name), size=17,weight=FontWeight.Medium)
                                    page.manifest.chineseName?.takeIf { it != page.manifest.name }?.let {
                                        Caption("中文名 · ${reviewLabel(it)}")
                                    }
                                    val version = if (installing && page.info.priorVersion != null)
                                        "${page.info.priorVersion} → ${page.manifest.version}" else page.manifest.version
                                    Caption(listOfNotNull(version, page.manifest.author?.let(::reviewLabel)).joinToString("  ·  "))
                                }
                                if (!page.selected) ReviewWarning("此插件未选中，本次会跳过。")
                            }
                            when(tab) {
                                0 -> Overview(page) { error = "" }
                                1 -> Permissions(page, guide) { tab = 2 }
                                2 -> Network(page) { error = "" }
                                3 -> Batch(pages,selected,::focus)
                            }
                        }
                    }
                }
            }
        }
        val action = when {
            !installing && multiple -> "保存 ${selected.size} 项"
            !installing -> "保存权限"
            multiple -> "安装 ${selected.size} 项"
            page.info.priorVersion != null -> "确认更新"
            else -> "确认安装"
        }
        val summary = when {
            !installing && multiple -> "已选 ${selected.size} / ${pages.size}  ·  不改变启用状态"
            multiple -> "已选 ${selected.size} / ${pages.size}   ·   启用 ${selected.count { it.enable }} 项"
            installing && !page.enable -> "安装后保持停用"
            else -> page.manifest.id
        }
        ReviewActions(action,{
            try {
                request.accept(reviewedChoices(pages) { index=it })
            } catch (problem: IllegalArgumentException) {
                validationAttempt++
                error = problem.message ?: "请检查授权设置"
                tab = if ("来源" in error) 0 else 2
            }
        }, request::dismiss,summary,error,selected.isNotEmpty())
    }
}

@Composable
private fun ReviewList(pages: List<ReviewDraft>, index: Int, focus: (Int) -> Unit) {
    val scroll = rememberLazyListState()
    LaunchedEffect(index) {
        if (scroll.layoutInfo.visibleItemsInfo.none { it.index == index }) scroll.scrollToItem(index)
    }
    Column(Modifier.width(198.dp).fillMaxHeight().padding(vertical=5.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal=10.dp),verticalAlignment=Alignment.CenterVertically) {
            Caption("插件  ${pages.size}",Modifier.weight(1f))
            val all = pages.all { it.selected }
            Pill(if(all) "全不选" else "全选") { pages.forEach { it.selected = !all } }
        }
        Box(Modifier.weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(),scroll,contentPadding=PaddingValues(7.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                itemsIndexed(pages) { i,p ->
                    Row(Modifier.fillMaxWidth().clip(small)
                        .background(if(i==index) colors.primary.copy(alpha=.085f) else colors.surface)
                        .action { focus(i) }.padding(horizontal=5.dp,vertical=10.dp),
                        horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically) {
                        CodaCheck(p.selected,{ p.selected=it })
                        Column(Modifier.weight(1f)) {
                            Line(reviewLabel(p.manifest.name), color=if(i==index) colors.primary else colors.onSurface,weight=FontWeight.Medium)
                            Caption(p.manifest.id)
                        }
                        if ((p.info.conflict.isNotEmpty() && p.enable && !p.takeover) || (p.info.changedOrigin && !p.confirmOrigin))
                            Icon(R.WarningAmber,"来源待确认",Modifier.size(16.dp),colors.primary)
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable
private fun Overview(page: ReviewDraft, onEdit: () -> Unit) {
    val manifest = page.manifest
    if (page.info.changedOrigin) {
        ReviewWarning("此插件来自不同的安装来源。更换来源时，原签名服务授权不会转移。")
        ReviewGroup("来源变更") {
            ReviewText("此前   ${page.info.previousOrigin}")
            ReviewText("本次   ${page.info.origin}",true)
            ReviewToggle("确认从新来源更新此插件",page.confirmOrigin) { page.confirmOrigin=it; onEdit() }
        }
    }
    if (page.info.signature == null) ReviewWarning(if (page.info.installing && page.info.priorVersion != null)
        "插件包未签名。请核实作者和来源，更新会清除原登录状态。"
        else "插件包未签名。只安装你信任的插件，可在「权限」中关闭用不到的操作。")
    if (page.info.conflict.isNotEmpty()) {
        ReviewWarning(page.info.conflict)
        ReviewToggle("同意替换现有来源",page.takeover,"其他插件中的同名来源会停用。",page.enable) { page.takeover=it; onEdit() }
    }
    SelectedAccess(listOf(page))
    HttpAccess(page, onEdit, overview = true)
    ReviewGroup("安装信息") {
        ReviewText("${manifest.id}   ·   ${manifest.version}",true)
        ReviewText("作者   ${manifest.author?.let(::reviewLabel) ?: "未知作者"}")
        ReviewText("来自   ${page.info.origin}")
        if (page.info.installing) {
            page.info.priorVersion?.let { ReviewText("版本变更   $it → ${manifest.version}") }
            ReviewToggle("安装后启用",page.enable) { page.enable=it }
        }
        manifest.description?.let { ReviewText(it.take(600)) }
    }
    page.info.syncModes?.let { modes ->
        ReviewGroup("同步目录") {
            ReviewText("请在本机重新审核。启用后将使用下列状态，若全部停用则全部启用。")
            modes.forEach { (source,mode) ->
                ReviewText("$source   ·   " + when(mode) {
                    SourceMode.Enabled -> "启用"
                    SourceMode.Disabled -> "停用"
                    SourceMode.MatchOnly -> "仅用于匹配"
                })
            }
        }
    }
    ReviewGroup("申请的权限") {
        ReviewText(manifest.permissions.joinToString("、") { permissionLabels[it] ?: it }.ifBlank { "无宿主权限" })
        if (manifest.hosts.isNotEmpty()) ReviewText("访问域名   " + manifest.hosts.joinToString())
        if ("*" in manifest.hosts) ReviewWarning("此插件请求访问所有公网域名，请在「网络」中谨慎授权。")
        if (manifest.secrets.isNotEmpty()) ReviewText("凭据槽位   " + manifest.secrets.joinToString())
        manifest.services.forEach { spec ->
            ReviewText("安装后请在「设置 → 插件 → 插件详情 → 签名服务」单独配置请求签名。\n" + spec.description)
            spec.recommendedEndpoint?.let { ReviewText("智能优选 · $it（需另行授权）") }
        }
    }
    ReviewGroup("音乐来源") {
        manifest.sources.forEach {
            ReviewText("${reviewLabel(it.name)}   ·   ${it.id}",true)
            ReviewText(describeCapabilities(it.requires))
            it.enableNotice?.let { notice -> ReviewWarning(notice) }
        }
    }
    ReviewGroup("验证信息") {
        ReviewText(page.info.signature?.let { "签名公钥   $it" } ?: "未签名")
        page.info.digest?.let { SelectionContainer { PluginDigest(it) } }
        PreferenceNote("签名和摘要用于核对插件内容，不能保证插件安全或合法。")
    }
}

@Composable
private fun Permissions(page: ReviewDraft, guide: AccessIssue?, network: () -> Unit) {
    val first = page.guidedFeatures(guide)
    if (guide == null) GrantPresets(listOf(page))
    else ReviewGroup("权限引导") {
        ReviewText(guide.steps(lx = false))
        if ("net" in page.permissions) Pill("查看网络地址", onClick = network)
        first.forEach { key -> FeatureToggle(page,key) }
    }
    ReviewGroup("插件可以使用") {
        if (page.permissions.isEmpty()) ReviewText("没有申请额外权限")
        page.manifest.permissions.forEach { key ->
            ReviewToggle(permissionLabels[key] ?: key, page.permissions[key] == true) { page.setPermission(key,it) }
        }
        if ("ui.web" in page.permissions && page.manifest.sources.any { "auth@1" in it.requires }) {
            ReviewToggle("允许交互登录页面",page.login,"需同时允许访问网络和打开网页",
                page.permissions["net"]==true && page.permissions["ui.web"]==true) { page.login=it }
        }
    }
    if (guide != null) GrantPresets(listOf(page))
    val remaining = featureLabels.keys.filter { it !in first && it in page.features }
    if (remaining.isNotEmpty()) ReviewGroup(if (first.isEmpty()) "允许的操作" else "其他操作") {
        if (page.hasOnlineChanges) ReviewText("只想听歌时，可在上方关闭在线修改、文件上传和播放记录上报。插件仍能访问已授权的网站。")
        remaining.forEach { key -> FeatureToggle(page,key) }
    }
}

@Composable
private fun FeatureToggle(page: ReviewDraft, key: String) {
    ReviewToggle(featureLabels.getValue(key),page.features[key] == true) { page.features[key] = it }
}

@Composable
private fun HttpAccess(page: ReviewDraft, onEdit: () -> Unit, overview: Boolean = false) {
    if (page.permissions["net"] != true) return
    val api = remember(page, page.origins) { page.selectedOrigins(false) }
    val audio = remember(page, page.media) { page.selectedOrigins(true) }
    val targets = page.manifest.extensions.network
    if (overview && page.httpMode == HttpMode.Ask && page.httpTargets.isEmpty() && page.deniedHttp.isEmpty() &&
        api.none { it.startsWith("http://") } && audio.none { it.startsWith("http://") }) {
        var expanded by remember(page) { mutableStateOf(false) }
        Disclosure("HTTP 按地址询问 · 查看风险与选项", expanded) { expanded = !expanded }
        if (!expanded) return
    }
    ReviewGroup("HTTP 访问") {
        HttpOptions(page.httpMode, title = false) { page.httpMode = it; onEdit() }
        if (page.deniedHttp.isNotEmpty()) {
            var showDenied by remember { mutableStateOf(false) }
            Disclosure("已拒绝的 HTTP 地址（${page.deniedHttp.size} 个）", showDenied) { showDenied = !showDenied }
            if (showDenied) {
                OriginHistory("拒绝", page.deniedHttp, page.resetHttpDenials, page.forgetHttp, {
                    page.forgetHttp = it
                    onEdit()
                }) {
                    page.resetHttpDenials = it
                    onEdit()
                }
            }
        }
        if (page.httpMode != HttpMode.Ask) return@ReviewGroup
        val suggested = page.httpSuggestions
        if (suggested.isNotEmpty()) {
            val hint = if (page.features["playback"] == true && suggested.any { it in targets.inferred })
                "按插件申请勾选。仅在脚本中发现的地址将同时允许访问和播放。"
            else "按插件申请勾选，可在下方单独调整。"
            HttpPreview(suggested)
            ReviewToggle("一键允许所列 HTTP 地址（${suggested.size} 个）", page.allHttpSelected(api, audio), hint) {
                page.setAllHttp(it)
                onEdit()
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
        val visible = if (overview) page.httpTargets.take(3) else page.httpTargets
        visible.forEachIndexed { index, origin ->
            if (index > 0) HorizontalDivider(color = colors.outlineVariant)
            ReviewText(origin, true)
            when {
                origin in targets.inferred -> ReviewText("在脚本中找到，可能不会使用。")
                origin in targets.audio && origin !in targets.declared -> ReviewText("插件申请从这里播放音频。")
                origin in targets.declared && origin !in targets.audio -> ReviewText("插件申请访问这个地址。")
            }
            Row(Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) {
                    ReviewToggle("允许访问", origin in api) {
                        page.setHttp(origin, audio = false, enabled = it)
                        onEdit()
                    }
                }
                if ("playback" in page.available) Box(Modifier.weight(1f)) {
                    ReviewToggle("允许播放音频", origin in audio, enabled = page.features["playback"] == true) {
                        page.setHttp(origin, audio = true, enabled = it)
                        onEdit()
                    }
                }
            }
        }
        if (visible.size < page.httpTargets.size) ReviewText("还有 ${page.httpTargets.size - visible.size} 个地址，可在「网络」中查看和修改。")
    }
}

@Composable
private fun Network(page: ReviewDraft, onEdit: () -> Unit) {
    if ("net" !in page.permissions) {
        ReviewText("此插件未申请网络权限。")
        return
    }
    ReviewToggle("访问网络",page.permissions["net"]==true,"关闭后将移除网络地址授权。") { page.setPermission("net",it); onEdit() }
    if (page.permissions["net"]!=true) return
    HttpAccess(page, onEdit)
    val targets = page.manifest.extensions.network
    if (page.hosts.isNotEmpty()) ReviewGroup("允许访问的域名") {
        page.manifest.hosts.forEach { host ->
            ReviewToggle(host,page.hosts[host]==true,if(host=="*") "所有公网域名，请谨慎授权" else "") { page.hosts[host]=it }
        }
    }
    ReviewGroup("额外的网络地址") {
        val extra = targets.declared - page.httpTargets.toSet()
        if (extra.isNotEmpty()) ReviewText("插件请求以下地址，请核实后手动添加\n" + extra.joinToString("\n"))
        ReviewText("每行只填协议、域名和可选端口。禁止 HTTP 时仅保存 HTTPS 地址。")
        ReviewEditor(page.origins,"https://api.example.org") { page.origins=it; onEdit() }
    }
    if ("playback" in page.available) ReviewGroup("音频地址") {
        val extra = targets.audio - page.httpTargets.toSet()
        if (extra.isNotEmpty()) ReviewText("插件声明的音频地址\n" + extra.joinToString("\n"))
        ReviewEditor(page.media,"附加地址，每行一个，例如 https://audio.example.org") { page.media=it; onEdit() }
        ReviewToggle("允许从其他公网 HTTPS 域名读取音频",page.cdn,"需允许获取音频",page.features["playback"]==true) { page.cdn=it }
    } else if (targets.audio.isNotEmpty()) ReviewText("插件声明的音频地址\n" + targets.audio.joinToString("\n"))
}

@Composable
private fun SelectedAccess(pages: List<ReviewDraft>) {
    val fresh = pages.filter { it.firstInstall }
    if (fresh.isEmpty()) return
    val choices = buildList {
        if (fresh.any { p -> p.permissions["net"] == true &&
            (p.hosts.any { it.value && it.key != "*" } || p.origins.contains("https://")) }) add("声明的公网 HTTPS 地址")
        if (fresh.any { it.cdn && it.features["playback"] == true }) add("其他公网 HTTPS 音频域名")
        if (fresh.any { it.login }) add("交互登录页面")
        for (feature in listOf("automatic", "prefetch", "probe")) {
            if (fresh.any { it.features[feature] == true }) add(featureLabels.getValue(feature))
        }
    }
    if (choices.isNotEmpty()) ReviewText("新插件已勾选" + choices.joinToString("、") + "。可在「权限」和「网络」中逐项调整。")
}

@Composable
private fun GrantPresets(selected: List<ReviewDraft>, batch: Boolean = false) {
    val network = selected.filter { "net" in it.permissions }
    val hasHttp = network.any { page -> page.publicNetwork.any { it.startsWith("http://") } }
    ReviewGroup("快速选择") {
        ReviewText("全选会允许所选插件申请的操作及声明的公网地址，包括支持的登录、自动匹配和动态音频。")
        val risks = buildList {
            fun includes(name: String) = selected.any { name in it.available }
            if (includes("mutations")) add("修改在线内容")
            if (includes("reports")) add("上报播放记录")
            if (includes("upload")) add("上传所选文件")
            if (includes("prefetch") || includes("probe")) add("提前解析或查询音质（可能消耗额度）")
        }
        val warning = buildList {
            if (risks.isNotEmpty()) add("全选会允许" + risks.joinToString("、") + "。")
            if (hasHttp) add("声明的公网地址含明文 HTTP，传输可能被窃听或篡改。")
        }
        if (warning.isNotEmpty()) ReviewWarning(warning.joinToString(""))
        PreferenceActions {
            val all = selected.all { it.requestedSelected }
            Pill(if (all) "已全选申请项" else "全选申请项", R.DoneAll, true, enabled = !all) {
                selected.forEach { it.allowRequested() }
            }
            val declaredNetwork = network.filter { it.publicNetwork.isNotEmpty() }
            if (declaredNetwork.isNotEmpty()) {
                val declared = declaredNetwork.all { it.declaredSelected }
                Pill(if (declared) "已授权声明的公网地址" else "授权声明的公网地址", enabled = !declared) {
                    declaredNetwork.forEach { it.allowDeclaredNetwork() }
                }
            }
            if (selected.any { it.hasOnlineChanges }) {
                val active = selected.any { it.allowsOnlineChanges }
                Pill(if (active) "关闭修改、上传和上报" else "已关闭修改、上传和上报",
                    enabled = active) { selected.forEach { it.disableOnlineChanges() } }
            }
        }
        if (batch) BatchHttp(network)
        ReviewText("各插件只获得自己的地址，已拒绝的地址仍会被阻止。访问所有公网域名、脚本中推测出的地址和签名服务需单独确认。")
        if (network.isNotEmpty()) {
            var expanded by remember { mutableStateOf(false) }
            Disclosure("核对声明的公网地址", expanded) { expanded = !expanded }
            if (expanded) network.forEach { page ->
                ReviewText(reviewLabel(page.manifest.name), true)
                ReviewText(page.publicNetwork.sorted().joinToString("、").ifEmpty { "没有可批量授权的公网地址" })
            }
        }
    }
}

@Composable
private fun BatchHttp(selected: List<ReviewDraft>) {
    val online = selected.filter { it.permissions["net"] == true }
    if (online.isEmpty()) return
    HorizontalDivider(color = colors.outlineVariant)
    HttpOptions(online.map { it.httpMode }.distinct().singleOrNull(), batch = true) { mode ->
        online.forEach { it.httpMode = mode }
    }
    val http = online.filter { it.httpMode == HttpMode.Ask && it.httpSuggestions.isNotEmpty() }
    if (http.isNotEmpty()) {
        HorizontalDivider(color = colors.outlineVariant)
        val total = http.sumOf { it.httpSuggestions.size }
        val all = http.all { it.allHttpSelected(it.selectedOrigins(false), it.selectedOrigins(true)) }
        HttpPreview(http.flatMap { p -> p.httpSuggestions.map { reviewLabel(p.manifest.name) + " · " + it } })
        ReviewToggle("一键允许各自所列 HTTP 地址（$total 个）", all,
            "包含脚本中发现的地址，允许播放时也可用于音频。明文 HTTP 可能被窃听或篡改。") { on ->
            http.forEach { it.setAllHttp(on) }
        }
    }
}

@Composable
private fun Batch(pages: List<ReviewDraft>, selected: List<ReviewDraft>, focus: (Int) -> Unit) {
    val installing = pages.first().info.installing
    ReviewGroup("本次选择") {
        BatchRow("插件", pages.size, selected.size) { on -> pages.forEach { it.selected = on } }
        SelectedAccess(selected)
        val unsigned = selected.count { it.info.signature == null }
        if (unsigned > 0) ReviewWarning("已选插件中有 $unsigned 个未签名。请核对名称、版本和来源，只授权信任的插件。")
        val attention = selected.filter { it.info.changedOrigin && !it.confirmOrigin ||
            it.info.conflict.isNotEmpty() && it.enable && !it.takeover }
        if (attention.isNotEmpty()) Pill("核对来源变更或冲突（${attention.size}）", R.Warning) {
            focus(pages.indexOf(attention.first()))
        }
        var expanded by remember { mutableStateOf(false) }
        Disclosure("逐项检查版本和来源", expanded) { expanded = !expanded }
        if (expanded) pages.forEachIndexed { i, page ->
            Bar {
                CodaCheck(page.selected, { page.selected = it })
                Column(Modifier.weight(1f)) {
                    Line(reviewLabel(page.manifest.name) + " · " + page.manifest.version)
                    Caption(page.info.origin)
                }
                Pill("调整") { focus(i) }
            }
        }
    }
    if (selected.isEmpty()) return
    GrantPresets(selected,batch = true)
    ReviewGroup("应用到已选插件") {
        if (installing) BatchRow("安装后启用",selected.size,selected.count { it.enable }) { on -> selected.forEach { it.enable=on } }
        for ((key,label) in permissionLabels) {
            val matches = selected.filter { key in it.permissions }
            if (matches.isNotEmpty()) BatchRow(label,matches.size,matches.count { it.permissions[key]==true }) { on ->
                matches.forEach { it.setPermission(key,on) }
            }
        }
        val login = selected.filter { it.canLogin && it.permissions["net"] == true && it.permissions["ui.web"] == true }
        if (login.isNotEmpty()) BatchRow("交互登录页面", login.size, login.count { it.login }) { on ->
            login.forEach { it.login = on }
        }
        val cdn = selected.filter { it.canUseMedia && it.permissions["net"] == true && it.features["playback"] == true }
        if (cdn.isNotEmpty()) BatchRow("其他公网 HTTPS 音频", cdn.size, cdn.count { it.cdn }) { on ->
            cdn.forEach { it.cdn = on }
        }
    }
    ReviewGroup("允许的操作") {
        for ((key,label) in featureLabels) {
            val matches = selected.filter { key in it.available }
            if (matches.isNotEmpty()) BatchRow(label,matches.size,matches.count { it.features[key] == true }) { on ->
                matches.forEach { it.features[key] = on }
            }
        }
    }
}

@Composable
internal fun BatchRow(name: String, total: Int, count: Int, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=43.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(7.dp)) {
        Line(name,Modifier.weight(1f))
        Caption("$count / $total")
        Pill("全选",enabled=count<total) { change(true) }
        Pill("全不选",enabled=count>0) { change(false) }
    }
}

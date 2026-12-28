// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coda.core.*
import coda.plugins.lxProtocolKey

internal fun PlatformState.accessOwner(id: String): Extension? {
    val source = sources.singleOrNull { it.id == id }
    if (source != null) return plugins.singleOrNull { !it.lx && it.id == source.pluginId }
    return plugins.singleOrNull { it.lx && it.id == id }
        ?: plugins.singleOrNull { !it.lx && id in it.sources }
}

internal fun PlatformState.missingAccess(id: String, action: AccessIssue): AccessHelp? {
    val source = sources.singleOrNull { it.id == id } ?: return null
    val plugin = accessOwner(id) ?: return null
    val details = plugin.details ?: return null
    val requires = details.sources[id]?.requires.orEmpty()
    val missing = details.declaredPermissions - plugin.permissions
    val issue = when {
        action == AccessIssue.Login -> if (source.canSignIn() && ("net" in missing || "secrets" in missing ||
            "webLogin" in source.members && ("ui.web" in missing || !details.loginPage))) AccessIssue.Login else null
        "playback.audio@1" !in requires -> null
        accounts.any { it.sourceId == id && it.id == source.account && it.expired } -> AccessIssue.SignIn
        "playback" in details.deniedFeatures -> AccessIssue.Playback
        action == AccessIssue.Download && "download" in details.deniedFeatures -> AccessIssue.Download
        "net" in missing -> AccessIssue.Plugin
        else -> null
    }
    return issue?.let { AccessHelp(it,id) }
}

// A catalog is needed on the script's target platform, not necessarily on
// the original platform of a QQ/NetEase playlist. Never suggest unrelated plugins.
internal fun PlatformState.matchTargets(original: String): List<Pair<Extension,String>> {
    val platforms = plugins.filter { it.lx && it.enabled && it.error == null }
        .flatMap { it.sources }.mapTo(mutableSetOf(), ::lxProtocolKey)
    return plugins.filterNot { it.lx }.flatMap { plugin ->
        plugin.sources.filter { id ->
            id != original && lxProtocolKey(id) in platforms &&
                plugin.details?.sources?.get(id)?.requires?.contains("search@1") == true
        }.map { plugin to it }
    }
}

private val serviceIssues = setOf(AccessIssue.Signer, AccessIssue.SignerGuest, AccessIssue.SignerAccount, AccessIssue.SignerToken)

internal fun AccessIssue.steps(lx: Boolean) = when (this) {
    AccessIssue.Login -> "打开「权限」，核对访问网络、加密存储和打开网页。需要内嵌验证时再勾选「允许交互登录页面」。保存后返回账号管理重新登录。"
    AccessIssue.Plugin -> if (lx)
        "核对此音源的联网方式。使用动态 HTTP 地址时，可为信任的音源选择「允许公网 HTTP」。曾拒绝的地址仍会被阻止，可在「高级设置」核对并撤销单条记录，无需切换联网方式。"
    else "在「权限」核对相应操作和访问网络，在「网络」核对请求和音频地址。可信插件使用动态 HTTP 地址时，可选「允许公网 HTTP」。"
    AccessIssue.Playback -> "在「权限」打开「获取音频」，在「网络」核对音频域名。保存后重试，或在音源优选中手动选择其他可播放的版本。"
    AccessIssue.Probe -> "在「权限」打开「查询可用音质」，返回音源优选重试。这项操作可能消耗音源额度。"
    AccessIssue.Search -> "在「权限」打开「搜索」。如需跨平台自动匹配，还要核对目标曲库的「自动跨源匹配」。"
    AccessIssue.Automatic -> "在「权限」打开「自动跨源匹配」和「查询可用音质」，或继续手动选源。自动查询可能消耗额度。"
    AccessIssue.Download -> "在「权限」检查「获取音频」和「保存到下载目录」。保存后回到下载任务点重试。平台仍须允许下载，试听和受保护的内容无法导出。"
    AccessIssue.LxAutomatic -> "在音源权限中允许自动匹配，确认后重试。也可保留手动模式，在「音源优选」点选该音源。自动匹配会提供公开曲目信息，可能消耗额度。"
    AccessIssue.Catalog -> "请启用 LX 支持的目标平台插件，核对「搜索」和「自动跨源匹配」权限。原平台可以保持停用。只有匹配到同一录音才能播放。"
    AccessIssue.SignIn -> "在账号管理里登录或重新验证对应的平台，再重试刚才的操作。登录或切换账号后，签名服务也需要单独授权。"
    AccessIssue.Membership -> "当前账号无权使用此音质。可切换有权限的账号，或在音源优选中选择可用版本。修改插件授权无法增加平台权益。"
    AccessIssue.Signer -> "在签名服务中选择「智能优选」或填写可信的 HTTPS 服务地址。核对服务后，按使用方式勾选游客请求或当前账号。"
    AccessIssue.SignerGuest -> "重新审核当前签名服务，核对地址后勾选「允许游客请求」。登录账号的授权不会自动用于游客。"
    AccessIssue.SignerAccount -> "确认正在使用的账号，在签名服务里单独勾选当前账号。游客授权和其他账号的授权不通用。"
    AccessIssue.SignerToken -> "核对服务地址、令牌和使用资格。只在可信服务的审核框中更新令牌，不要把令牌放进地址或日志。"
}

@Composable
internal fun Session.AccessLink(help: AccessHelp, before: () -> Unit = {}) {
    Pill("权限引导", R.VerifiedUser) {
        before()
        accessGuide = help
    }
}

@Composable
internal fun Session.AccessGuidance() {
    LaunchedEffect(player) {
        var shown: Pair<String?,AccessHelp>? = null
        player.contentChanges.collect { p ->
            if (p.playing && !p.loading && p.error == null) shown = null
            val help = p.accessHelp ?: return@collect
            if (p.playing || p.loading || p.error == null || help.issue == AccessIssue.Membership) return@collect
            val key = p.currentId to help
            if (shown == key) return@collect
            shown = key
            // A background failure stays actionable in the player. Never
            // interrupt another review, a login or a full-screen application.
            if (!background && window.isActive && !ModalGate.active && !commands.menu.open &&
                prompt == null && playerSheet == null && accessGuide == null) accessGuide = help
        }
    }
    val help = accessGuide ?: return
    val state by online.state.collectAsState()
    val plugin = state.accessOwner(help.provider)
    val source = state.sources.find { it.id == help.provider }
    val issue = help.issue
    val lx = plugin?.lx == true
    fun close() { accessGuide = null }
    fun open(page: Page, id: String = "") { close(); go(page,id) }
    fun review(item: Extension) {
        close()
        work("权限已保存，请重试") { online.permissions(item.id, if (issue in serviceIssues) AccessIssue.Plugin else issue) }
    }
    CodaSheet(::close, width = 504.dp, height = Dp.Unspecified) {
        ReviewHeading("权限引导", R.VerifiedUser, ::close)
        ReviewBody(Modifier.weight(1f, fill = false).heightIn(max = 418.dp)) {
            val name = (source?.name ?: plugin?.name)?.let(::reviewLabel)
            val title = if (issue == AccessIssue.Plugin && lx) "请检查 LX 音源的联网权限" else issue.label
            ReviewText(if (name.isNullOrBlank() || issue == AccessIssue.Catalog) title else "$name · $title", true)
            ReviewText(issue.steps(lx))
            if (issue in setOf(AccessIssue.Membership, AccessIssue.Playback, AccessIssue.LxAutomatic) && currentSong != null) {
                Pill("打开音源优选") { close(); openQuality() }
            }
            when {
                issue == AccessIssue.Catalog -> {
                    val scripts = state.plugins.filter { it.lx && it.enabled && it.error == null && it.sources.isNotEmpty() }
                    state.matchTargets(help.provider).forEach { (target,id) ->
                        val active = state.sources.singleOrNull { it.id == id && it.pluginId == target.id }
                        ReviewGroup(reviewLabel(target.name)) {
                            val sign = active?.signingIssue
                            val expired = state.accounts.any { it.sourceId == id && it.id == active?.account && it.expired }
                            ReviewText(when {
                                active == null -> "请先检查插件和目标来源是否启用。"
                                expired -> "请重新登录此平台或切换到游客。"
                                sign != null -> sign.label
                                else -> "核对目标曲库的搜索、自动跨源匹配和网络权限。"
                            })
                            PreferenceActions {
                                if (active != null) Pill("审核权限") { review(target) }
                                if (expired) Pill("账号管理") { open(Page.Account,id) }
                                if (sign != null) Pill("签名授权") { accessGuide = AccessHelp(sign,id) }
                                Pill("插件详情") { open(Page.PluginDetail,target.id) }
                            }
                        }
                    }
                    if (scripts.isNotEmpty() && scripts.none { it.lxAutomatic }) {
                        ReviewText("已启用的 LX 音源目前只允许手动选择。要自动播放，请再开启「允许自动匹配」。音源会收到公开曲目信息，可能消耗额度。")
                    }
                    PreferenceActions {
                        scripts.singleOrNull()?.takeUnless { it.lxAutomatic }?.let { script ->
                            Pill("审核 LX 音源权限",R.Security) { review(script) }
                        }
                        BatchAccess(scripts, ::close)
                        Pill("管理 LX 音源", R.GraphicEq) { open(Page.CustomSources) }
                        Pill("选择目标平台", R.Extension) { open(Page.PluginIndexes) }
                    }
                }
                issue in serviceIssues -> {
                    ReviewWarning("服务会收到签名所需的请求信息。授权账号时可能包含会话 Cookie，请先核实服务地址。")
                    val service = plugin?.services?.entries?.singleOrNull()
                    if (plugin != null && service != null && plugin.details?.approved == true && source != null) {
                        val url = service.value.ifBlank { (plugin.details.serviceRecommendations[service.key] ?: plugin.details.servicePresets[service.key]).orEmpty() }
                        if (url.isNotBlank()) Pill(if (service.value.isBlank()) "审核推荐服务" else "审核当前签名服务",
                            R.VerifiedUser, true) {
                            close()
                            work("签名服务设置已保存") { online.service(plugin.id,service.key,url,"") }
                        }
                    }
                    PreferenceActions {
                        if (plugin != null && !lx) {
                            Pill("配置签名服务") { open(Page.PluginDetail,plugin.id) }
                            Pill("检查插件权限") { review(plugin) }
                        } else Pill("管理插件") { open(Page.Plugins) }
                        if (source?.canSignIn() == true) Pill("账号管理") { open(Page.Account,source.id) }
                    }
                }
                issue == AccessIssue.SignIn || issue == AccessIssue.Membership -> {
                    Pill("账号管理", R.Person, true) { open(Page.Account,help.provider) }
                }
                else -> PreferenceActions {
                    if (plugin != null) Pill(if (lx) "审核音源权限" else "审核插件权限", R.Security, true) { review(plugin) }
                    if (lx || issue == AccessIssue.LxAutomatic) {
                        Pill("管理 LX 音源") { open(Page.CustomSources) }
                    } else if (plugin != null) Pill("插件详情") { open(Page.PluginDetail,plugin.id) }
                    else Pill("管理插件") { open(Page.Plugins) }
                    if (plugin != null) BatchAccess(state.plugins.filter { it.lx == lx }, ::close)
                    source?.signingIssue?.let { sign -> Pill("检查签名授权") { accessGuide = AccessHelp(sign,source.id) } }
                }
            }
        }
        ReviewActions("关闭", ::close, null, "所有变更都需要你确认")
    }
}

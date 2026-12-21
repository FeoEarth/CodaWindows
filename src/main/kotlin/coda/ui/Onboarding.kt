// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda v0.1.7 OnboardingView and DisclaimerView.
package coda.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import coda.core.Source

// Keep About and the first-run gate on the same Windows-specific terms.
internal val clauses = listOf(
    "软件性质" to "Coda 是开源的第三方音乐播放器，本身不提供音乐内容。",
    "插件与音源" to "第三方插件和音源脚本会联网，并可能使用你的账号信息。请只安装可信来源的插件，按需授权。使用插件可能导致账号受限。",
    "版权与用途" to "音乐版权归原权利人所有。请支持正版，仅播放和保存有权使用的内容，未经授权不得传播或商用。",
    "隐私" to "登录信息保存在本机。插件可按授权访问网络和服务。开启同步后，所选数据会写入指定位置，请保护同步目录与账号。",
    "免责" to "本软件按现状提供。在法律允许的范围内，开发者不对使用造成的损失负责。项目遵循 AGPL-3.0-or-later。",
    "反馈" to "如有侵权，请在 GitHub Issues 反馈。条款实质变动后需重新确认。"
)

@Composable
internal fun Session.SetupSheet() {
    val services by online.state.collectAsState()
    val bothSteps = remember { !terms && !onboarded && services.accounts.isEmpty() }
    fun finish(next: Page) {
        prefs.putBoolean("onboarding.completed", true)
        onboarded = true
        selectRoot(next)
    }
    LaunchedEffect(services.accounts, terms) {
        if (terms && services.accounts.isNotEmpty()) finish(Page.Home)
    }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(colors.background),
        contentAlignment = Alignment.Center
    ) {
        val compact = maxHeight < 630.dp
        val inset = if (compact) 10.dp else 20.dp
        Surface(
            Modifier.padding(horizontal = 12.dp, vertical = inset)
                .widthIn(max = 480.dp).heightIn(max = 640.dp).fillMaxSize(),
            shape = RoundedCornerShape(20.dp),
            color = colors.surface,
            contentColor = colors.onSurface,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = .65f)),
            shadowElevation = 8.dp
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (bothSteps) StepIndicator(if (terms) 2 else 1)
                if (!terms) {
                    Disclaimer(compact, onAgree = {
                        prefs.putInt("disclaimer.acceptedVersion", 1)
                        terms = true
                    }, onDecline = { app.quit() })
                } else {
                    Welcome(ordered(services.sources).filter { it.canSignIn() }, compact, ::finish)
                }
            }
        }
    }
}

@Composable
private fun StepIndicator(current: Int) {
    Row(Modifier.padding(top = 14.dp).semantics { contentDescription = "第 $current 步，共 2 步" },
        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (step in 1..2) {
            val selected = current == step
            val width by animateDpAsState(if (selected) 18.dp else 6.dp)
            Spacer(Modifier.size(width, 6.dp).background(
                if (selected) colors.primary else colors.onSurfaceVariant.copy(alpha = .28f), CircleShape))
        }
    }
}

@Composable
private fun ColumnScope.Disclaimer(compact: Boolean, onAgree: () -> Unit, onDecline: () -> Unit) {
    val scroll = rememberScrollState()
    Box(Modifier.weight(1f).fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll)
            .padding(horizontal = 24.dp, vertical = if (compact) 9.dp else 12.dp)) {
            Icon(Icons.Outlined.GppMaybe, null, Modifier.size(34.dp), tint = colors.primary)
            Text("免责声明", Modifier.padding(top = 6.dp).semantics { heading() },
                fontWeight = FontWeight.SemiBold, fontSize = 27.sp, lineHeight = 33.sp)
            Text("使用 Coda 前请阅读以下条款。点击“同意并继续”即表示接受。", Modifier.padding(top = 5.dp),
                fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurfaceVariant)
            clauses.forEachIndexed { index, (label, body) ->
                Column(Modifier.fillMaxWidth().padding(top = if (compact) 8.dp else 9.dp)
                    .semantics(mergeDescendants = true) {}) {
                    Text("${index + 1}. $label", fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp)
                    Text(body, Modifier.padding(top = 2.dp), fontSize = 13.sp, lineHeight = 18.sp,
                        color = colors.onSurfaceVariant)
                }
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
    HorizontalDivider(color = colors.outlineVariant)
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = if (compact) 7.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        GuideButton("同意并继续", primary = true, onClick = onAgree)
        SecondaryAction("不同意并退出", onDecline)
    }
}

@Composable
private fun Session.Welcome(platforms: List<Source>, compact: Boolean, finish: (Page) -> Unit) {
    val canLogin = platforms.isNotEmpty()
    var links by remember { mutableStateOf(false) }
    if (links) PluginLinks({ links = false }) { urls ->
        links = false
        finish(Page.Plugins)
        importPlugins(urls)
    }
    var selected by remember { mutableStateOf<String?>(null) }
    val platform = platforms.find { it.id == selected } ?: platforms.firstOrNull()
    var request by remember(platform) { mutableStateOf<LoginRequest?>(null) }
    val scroll = rememberScrollState()
    LaunchedEffect(request) { scroll.scrollTo(0) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 400.dp).fillMaxWidth().verticalScroll(scroll)
            .padding(horizontal = 24.dp, vertical = if (compact) 10.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            val login = request
            if (login == null || !compact) {
                val iconShape = RoundedCornerShape(15.dp)
                Image(appIconPainter(), null, Modifier.size(if (compact) 52.dp else 64.dp).shadow(7.dp, iconShape).clip(iconShape))
                Text("欢迎使用 Coda", Modifier.padding(top = 14.dp).semantics { heading() },
                    fontSize = 26.sp, fontWeight = FontWeight.SemiBold, lineHeight = 32.sp)
                Text(
                    if (canLogin) "登录音乐平台账号，集中管理歌单与收藏。也可以直接欣赏电脑里的音乐。"
                    else "可以直接听本地音乐，也可以添加在线平台。",
                    Modifier.padding(top = 8.dp), textAlign = TextAlign.Center, color = colors.onSurfaceVariant,
                    fontSize = 14.sp, lineHeight = 21.sp
                )
                Spacer(Modifier.height(if (compact) 18.dp else 28.dp))
            }
            if (platform != null) {
                if (login == null) {
                    LoginPlatform(platforms, platform) { selected = it.id }
                    Spacer(Modifier.height(8.dp))
                    LoginButtons(platform) { request = it }
                } else key(login) {
                    Title("登录 · ${reviewLabel(platform.name)}", size = 15)
                    Spacer(Modifier.height(10.dp))
                    LoginFlow(login, if (compact) 160.dp else 208.dp) { request = null }
                }
                Spacer(Modifier.height(16.dp))
            }
            if (login == null) {
                fun importMusic(folder: Boolean) {
                    choose(if (folder) "添加音乐文件夹" else "导入音乐文件", directory = folder, multi = true) { files ->
                        finish(Page.Library)
                        scan(files)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Title("听本地音乐", size = 15)
                    GuideButton("选择音乐文件", R.LibraryMusic, !canLogin) { importMusic(false) }
                    GuideButton("选择文件夹", R.FolderOpen) { importMusic(true) }
                    Spacer(Modifier.height(6.dp))
                    Title("在线听歌", size = 15)
                    Text("安装平台插件后就能搜歌，查看个人歌单时再登录。",
                        fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurfaceVariant)
                    GuideButton("选择音乐平台", R.RssFeed, !canLogin) { finish(Page.PluginIndexes) }
                    GuideButton("从文件导入", R.Extension) {
                        choose("选择插件或音源", multi = true, extensions = coda.plugins.pluginFileExtensions) { files ->
                            finish(Page.Plugins)
                            importPlugins(files)
                        }
                    }
                    GuideButton("从链接导入", R.Link) { links = true }
                }
                Spacer(Modifier.height(10.dp))
                SecondaryAction("跳过，稍后设置") { finish(Page.Home) }
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

@Composable
private fun GuideButton(label: String, icon: ImageVector? = null, primary: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(40.dp).clip(RoundedCornerShape(11.dp))
        .background(if (primary) colors.primary else colors.surfaceVariant).action(onClick),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        val tint = if (primary) colors.onPrimary else colors.onSurface
        if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint)
        Text(label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun SecondaryAction(label: String, onClick: () -> Unit) {
    Box(Modifier.padding(top = 5.dp).height(32.dp).clip(small).action(onClick).padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center) {
        Text(label, fontSize = 13.sp, color = colors.onSurfaceVariant)
    }
}

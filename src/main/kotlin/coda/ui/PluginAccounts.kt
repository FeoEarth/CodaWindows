// SPDX-License-Identifier: AGPL-3.0-or-later
// Account presentation adapted from Coda 0.1.7 MusicAccountsSection and LoginQRCodeFrame.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.accessHelp
import coda.plugins.PluginFailure
import coda.plugins.loginRateLimited
import kotlinx.coroutines.*

internal fun Source.loginModes() = buildSet {
    if ("createQr" in members && "checkLogin" in members) add("qr")
    if ("smsLogin" in members && "sendSmsCode" in members) add("sms")
    if ("webLogin" in members) add("web")
}

internal fun Source.canSignIn() = !matchOnly && loginModes().isNotEmpty()

@Composable
internal fun Session.LoginPlatform(platforms: List<Source>, selected: Source, choose: (Source) -> Unit) {
    Bar {
        Line("登录账号", Modifier.weight(1f))
        if (platforms.size == 1) {
            ChoiceMark(selected)
            Line(reviewLabel(selected.name).ifBlank { selected.id },Modifier.weight(2f,fill = false))
        } else SourceChoices(platforms,selected.id,all = null) { id -> platforms.find { it.id == id }?.let(choose) }
    }
}

internal data class LoginRequest(val source: Source, val mode: String, val channel: String?)

@Composable
internal fun Session.MusicAccounts(state: PlatformState) {
    val platforms = ordered(state.sources.filterNot { it.matchOnly })
    val start = loginPresenter(state)
    val selection = route
    LaunchedEffect(selection) {
        val requested = platforms.indexOfFirst { it.id == selection.id }
        if (requested > 0 && selection.scroll.firstVisibleItemIndex == 0)
            selection.scroll.scrollToItem(requested + 1)
    }
    PreferenceFeed {
        item {
            PreferenceHeading("账号管理")
            PreferenceActions {
                Pill("管理插件", R.Extension) { go(Page.Plugins) }
                Pill("歌单迁移", R.SyncAlt) { go(Page.Transfer) }
                Pill("刷新", R.Refresh) { work { online.refresh() } }
            }
            Spacer(Modifier.height(16.dp))
            if (platforms.size > 1) PreferenceNote("使用箭头调整平台顺序，同一平台的账号一起移动。", Modifier.padding(bottom = 10.dp))
            if (platforms.isEmpty()) {
                val step = state.platformStep()
                Blank(R.AccountCircle, "还没有可登录的平台", if (step.page == Page.PluginIndexes)
                    "先选择常用的音乐平台，安装并启用后再来登录。"
                    else "在插件详情里启用音乐平台。只用于匹配的来源不会出现在这里。") {
                    Pill(step.label, R.Extension, true) { go(step.page) }
                }
            }
        }
        itemsIndexed(platforms, key = { _, source -> source.id }) { n, source ->
            Login(source, state, n, platforms.lastIndex, start)
        }
        item { PreferenceGroup("通过剪贴板传递登录状态") { LoginClipboard() } }
    }
}

@Composable
private fun Session.Login(source: Source, state: PlatformState, index: Int, lastIndex: Int, start: (LoginRequest) -> Unit) {
    val id = source.id
    val members = source.members
    val accounts = state.accounts.filter { it.sourceId == id }
    val plugin = state.plugins.find { it.id == source.pluginId }
    Panel {
        Bar {
            SourceMark(platformMarks.declaration(source), source.name, 34)
            Column(Modifier.weight(1f)) {
                Title(reviewLabel(source.name), size = 15)
                Caption(when {
                    source.account == null -> "游客模式"
                    accounts.any { it.id == source.account && it.expired } -> "登录已过期"
                    else -> "已登录"
                })
            }
            if (lastIndex > 0) {
                Glyph(R.ArrowUpward, "上移来源", enabled = index > 0) { moveSource(id, -1) }
                Glyph(R.ArrowDownward, "下移来源", enabled = index < lastIndex) { moveSource(id, 1) }
            }
        }
        source.problem?.let { Text(it, color = colors.error) }
        if (source.serviceRevision != null) {
            Bar {
                val issue = source.signingIssue
                Caption(issue?.label ?: "当前身份已获签名授权", Modifier.weight(1f))
                if (issue != null) AccessLink(AccessHelp(issue,id))
                else Pill("签名服务", R.VerifiedUser) { go(Page.PluginDetail, source.pluginId) }
            }
        }
        if (source.account != null && "getMembership" in members) key(source.account) {
            var retry by remember { mutableIntStateOf(0) }
            val membership by produceState("", source, plugin?.version, retry) {
                value = "正在查询会员信息…"
                try {
                    val binding = app.transferIdentity(id)
                    check(binding.third == source.account) { "账号已切换" }
                    val cached = memberships[id to binding]
                    if (retry == 0 && cached != null && System.nanoTime() - cached.first < 300_000_000_000L) {
                        value = cached.second
                    } else {
                        val info = withTimeout(10_000) { reviewLabel(online.membership(id)) }
                        ensureActive()
                        check(binding == app.transferIdentity(id)) { "账号已切换" }
                        value = info.ifBlank { "暂未提供会员信息" }
                        memberships[id to binding] = System.nanoTime() to value
                    }
                } catch (e: Exception) { ensureActive(); value = safeError(e) }
            }
            Bar {
                PreferenceNote(membership, Modifier.weight(1f))
                Glyph(R.Refresh, "刷新会员信息") { retry++ }
            }
        }
        accounts.forEach { account -> key(account.id) {
            Bar {
                AccountAvatar(source, account)
                Column(Modifier.weight(1f)) {
                    Line(reviewLabel(account.name))
                    if (account.expired) Caption("登录已过期")
                    else if (source.account == account.id) Caption("当前账号")
                }
                if (!account.expired && source.account != account.id) Pill("切换") { work { online.select(id, account.id) } }
                if (source.account == account.id && "revoke" in members) Pill("撤销授权") {
                    ask("撤销授权并退出？", reviewLabel(account.name), "撤销", destructive = true) { work { online.logout(id, account.id, true) } }
                }
                Glyph(Mirror.Logout, "退出登录") {
                    ask("退出账号？", "将移除本机保存的 ${reviewLabel(account.name)} 登录凭据。", "退出", destructive = true) { work { online.logout(id, account.id, false) } }
                }
            }
        } }
        if (source.account != null) Pill("切换为游客") { work { participate(id, guest = true); online.select(id, null) } }
        state.missingAccess(id,AccessIssue.Login)?.let { help ->
            Bar {
                Caption("部分登录方式可能需要额外权限", Modifier.weight(1f))
                AccessLink(help)
            }
        }
        LoginButtons(source, start)
    }
    Spacer(Modifier.height(15.dp))
}

internal fun Source.supports(login: LoginRequest): Boolean =
    id == login.source.id && pluginId == login.source.pluginId && installation == login.source.installation &&
        account == login.source.account && login.mode in loginModes() && (login.channel == null || login.channel in channels)

@Composable
internal fun Session.loginPresenter(state: PlatformState): (LoginRequest) -> Unit {
    // Keep the login session independent of lazy row recycling, including while
    // the OS opens a WebView or the user scans a QR code.
    var request by remember(route) { mutableStateOf<LoginRequest?>(null) }
    request?.let { login ->
        if (state.sources.none { it.supports(login) }) {
            LaunchedEffect(login) { request = null }
        } else {
            key(login) {
                CodaSheet({ request = null }, width = if (login.mode == "qr") 368.dp else 410.dp, height = Dp.Unspecified) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Title("登录 · ${reviewLabel(login.source.name)}", Modifier.weight(1f), 17)
                        PanelClose({ request = null }, if (login.mode == "sms") "暂时关闭" else "取消登录")
                    }
                    HorizontalDivider(color = colors.outlineVariant)
                    BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                        // Reserve space for the prompt and actions even on a short desktop.
                        val frame = (maxHeight - 108.dp).coerceIn(160.dp, 208.dp)
                        val scroll = rememberScrollState()
                        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(16.dp, 10.dp),
                            Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            LoginFlow(login, frame) { request = null }
                        }
                        Box(Modifier.matchParentSize()) {
                            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                        }
                    }
                }
            }
        }
    }
    return { request = it }
}

@Composable
internal fun LoginButtons(source: Source, start: (LoginRequest) -> Unit) {
    val modes = source.loginModes()
    fun login(mode: String, channel: String? = null) = start(LoginRequest(source, mode, channel))
    PreferenceActions {
        if ("qr" in modes) {
            if (source.channels.size <= 1) Pill("扫码登录", R.QrCode) { login("qr", source.channels.keys.singleOrNull()) }
            else Choices("扫码登录", source.channels.map { (key, title) ->
                reviewLabel(title) to { login("qr", key) }
            }, R.QrCode)
        }
        if ("sms" in modes) Pill("短信登录", R.Sms) { login("sms") }
        if ("web" in modes) Pill("网页登录", R.Language) { login("web") }
        if (modes.isEmpty()) Caption("此来源没有可用的登录方式")
    }
}

internal suspend fun awaitQrConfirmation(
    poll: suspend () -> String, scanned: () -> Unit, pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun waitForChange(confirming: Boolean): Boolean {
        var failures = 0
        while (true) {
            pause(if (failures == 0) 2200L else 3000L)
            val status = try {
                poll().also { failures = 0 }
            } catch (e: PluginFailure) {
                if (e.code !in setOf("network", "timeout") || e.loginRateLimited() || ++failures >= 15) throw e
                continue
            }
            when (status) {
                "confirmed" -> return true
                "scanned" -> if (!confirming) return false
                "expired" -> error("二维码已过期，请刷新")
                "error" -> error("扫码失败，请重试")
            }
        }
    }
    if (!withTimeout(180_000) { waitForChange(false) }) {
        scanned()
        // Start one verification window. Repeated "scanned" replies must not extend it.
        withTimeout(600_000) { waitForChange(true) }
    }
}

@Composable
internal fun Session.LoginFlow(login: LoginRequest, frame: Dp, dismiss: () -> Unit) {
    val (source, mode, channel) = login
    val id = source.id
    var refresh by remember { mutableIntStateOf(0) }
    var scanned by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf<AccessHelp?>(null) }
    var status by remember { mutableStateOf(if (mode == "web") "请在登录窗口中完成授权" else "正在请求登录…") }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    val receipt = remember(login) { if (mode == "sms") online.pendingSms(id) else null }
    var smsNumber by remember { mutableStateOf(receipt?.phone.orEmpty()) }
    var country by remember { mutableStateOf(receipt?.country ?: "86") }
    var code by remember { mutableStateOf("") }
    var task by remember { mutableStateOf(mode) }
    var loading by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf(receipt != null) }
    var cancel by remember { mutableStateOf(false) }
    var seconds by remember(id) { mutableIntStateOf(online.smsRetrySeconds(id)) }
    LaunchedEffect(id, seconds > 0, sent) {
        while (seconds > 0 || sent) {
            delay(1000)
            seconds = online.smsRetrySeconds(id)
            if (sent && task.isEmpty() && online.pendingSms(id) == null) {
                sent = false
                code = ""
                status = "验证码会话已失效，请重新获取"
            }
        }
    }
    var key by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            if (mode != "sms" || cancel) scope.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { runCatching { online.cancelLogin(id, key) } }
            }
        }
    }
    LaunchedEffect(task, refresh) {
        if (task.isBlank()) return@LaunchedEffect
        help = null
        loading = true
        try {
            when (task) {
                "web" -> online.webLogin(id)
                "qr" -> {
                    val qr = online.qr(id, channel)
                    key = qr.key
                    image = withContext(Dispatchers.IO) { requireNotNull(decode(qr.png, 1024)) }
                    status = reviewLabel(qr.prompt)
                    awaitQrConfirmation({ online.poll(id, qr.key) }, {
                        scanned = true
                        status = "已扫码，请在手机或验证窗口中完成确认"
                    })
                }
                "sms" -> {
                    status = if (sent) "请继续输入短信验证码" else "请输入区号和手机号"
                    task = ""
                    return@LaunchedEffect
                }
                "send" -> {
                    val number = smsNumber
                    val prefix = country
                    online.sendSms(id, number, prefix)
                    sent = number == smsNumber && prefix == country
                    status = if (sent) "已请求验证码，请查看短信" else "号码已更改，请重新获取验证码"
                    task = ""
                    return@LaunchedEffect
                }
                "verify" -> online.smsLogin(id, smsNumber, country, code)
            }
            ensureActive()
            val issue = online.state.value.sources.firstOrNull { it.id == id && it.pluginId == source.pluginId }?.signingIssue
            if (issue == AccessIssue.SignerAccount) accessGuide = AccessHelp(issue, id)
            notify("登录成功")
            dismiss()
        } catch (e: Exception) {
            ensureActive()
            diagnostics.event(when (mode) {
                "qr" -> "login.qr.failed"
                "web" -> "login.web.failed"
                else -> "login.sms.failed"
            }, e)
            if (mode == "qr") {
                val old = key
                runCatching { online.cancelLogin(id, old) }
                ensureActive()
                key = null
            }
            help = e.accessHelp(id,login = true)
            status = when {
                mode == "qr" && e is TimeoutCancellationException -> "二维码已过期，请刷新"
                e is PluginFailure -> coda.plugins.loginProblem(e)
                else -> safeError(e)
            }
            image = null
            scanned = false
            task = ""
        } finally {
            if (mode == "sms") seconds = online.smsRetrySeconds(id)
            loading = false
        }
    }
    if (mode == "sms") {
        val idle = task.isEmpty() && !loading
        fun resetCode(changed: Boolean = true) {
            if (sent && changed) scope.launch(start = CoroutineStart.UNDISPATCHED) { online.cancelLogin(id) }
            sent = false
            code = ""
            status = "请输入区号和手机号"
        }
        val ready = idle && seconds == 0 && validSmsNumber(country, smsNumber)
        fun sendCode() {
            if (!ready || task.isNotEmpty()) return
            resetCode(changed = false)
            status = "正在发送验证码…"
            task = "send"
        }
        Bar {
            CodaInput(country, {
                country = it.filter { digit -> digit in '0'..'9' }.take(4)
                smsNumber = smsNumberInput(country, smsNumber).second
                resetCode()
            }, Modifier.width(76.dp), "区号", enabled = idle)
            CodaInput(smsNumber, {
                val (prefix, number) = smsNumberInput(country, it)
                country = prefix
                smsNumber = number
                resetCode()
            },
                Modifier.weight(1f), "手机号", enabled = idle, onSubmit = if (sent) null else ::sendCode)
            Pill(when {
                seconds > 0 -> "${seconds} 秒后重发"
                sent -> "重新发送"
                else -> "获取验证码"
            }, enabled = ready, onClick = ::sendCode)
        }
        if (sent) Bar {
            fun submit() {
                if (task.isEmpty() && !loading && code.isNotBlank()) {
                    status = "正在验证…"
                    task = "verify"
                }
            }
            CodaInput(code, { code = it.take(16) }, Modifier.weight(1f), "验证码", password = true,
                enabled = idle, onSubmit = ::submit)
            Pill("登录", strong = true, enabled = idle && code.isNotBlank(), onClick = ::submit)
        }
    }
    if (mode == "qr") {
        val channelName = channel?.let { source.channels[it] }?.let(::reviewLabel)
        Text(listOfNotNull(channelName, status).joinToString(" · "), textAlign = TextAlign.Center,
            fontSize = 12.sp, lineHeight = 18.sp, color = if (task.isEmpty()) colors.error else colors.onSurfaceVariant)
        if (task.isNotEmpty()) {
            val shape = RoundedCornerShape(14.dp)
            Box(Modifier.size(frame).shadow(8.dp, shape).background(Color.White, shape), Alignment.Center) {
                val bitmap = image
                if (bitmap == null) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                else Image(bitmap, "登录二维码", Modifier.size(frame - 28.dp), filterQuality = FilterQuality.None)
            }
        }
    }
    help?.let { AccessLink(it,dismiss) }
    Bar {
        if (mode == "qr") {
            DialogButton("刷新二维码", enabled = !scanned && (image != null || task.isEmpty())) {
                status = "正在获取二维码…"
                image = null
                key = null
                task = "qr"
                refresh++
            }
            Spacer(Modifier.weight(1f))
        } else {
            if (loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            PreferenceNote(status, Modifier.weight(1f))
            if (mode == "web" && !loading) DialogButton("重新打开") {
                status = "请在登录窗口中完成授权"
                task = mode
            }
        }
        if (mode == "sms" && sent) DialogButton("稍后验证", enabled = !loading && task.isEmpty(), onClick = dismiss)
        DialogButton(if (mode == "sms" && sent) "取消登录" else "取消") {
            cancel = true
            dismiss()
        }
    }
}

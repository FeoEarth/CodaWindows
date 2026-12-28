// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.*
import coda.plugins.*

// Keep untrusted names on a single line and prevent explicit overrides of reading order.
internal fun reviewLabel(text: String) = text.take(160).filterNot {
    it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069'
}

@Composable
internal fun PluginReviewHost(defaults: Set<ImportDefault>) {
    DisposableEffect(Unit) {
        pluginInteractions.start()
        onDispose { pluginInteractions.stop() }
    }
    val active by pluginInteractions.current.collectAsState()
    val request = active ?: return
    key(request) {
        when (request) {
            is PackageReview -> ReviewPackages(request, defaults)
            is PluginIndexReview -> ReviewIndex(request)
            is LxReview -> ReviewLx(request, defaults)
            is LxBatchReview -> ReviewLxBatch(request, defaults)
            is AddressReview -> ReviewAddress(request)
            is ServiceReview -> ReviewService(request)
            is HttpImportReview -> ReviewDialog(request, "通过明文 HTTP 读取？", R.Warning,
                if (request.count > 1) "允许本次 ${request.count} 条" else "仅本次读取",
                { request.accept(Unit) }, height = 380) {
                ReviewWarning("链接、查询参数和下载的代码可能被窃听或篡改。请优先使用 HTTPS，勿在链接中携带凭据。")
                ReviewGroup("下载地址") {
                    request.addresses.forEach { (origin, count) ->
                        ReviewText(if (count > 1) "$origin · $count 条" else origin, emphasized = true)
                    }
                }
                ReviewText("仅允许本次读取插件包或 LX 脚本。安装前仍需核对内容、来源和权限。")
            }
            is BrowserReview -> ReviewDialog(request,"打开系统浏览器",Icons.AutoMirrored.Rounded.OpenInNew,"允许打开",
                { request.accept(Unit) }, height = 320) {
                ReviewText("插件“${reviewLabel(request.name)}”请求打开以下网站。浏览器将使用自己的登录状态。")
                ReviewGroup("目标网站") { ReviewText(request.origin, emphasized = true) }
            }
            is TakeoverReview -> ReviewDialog(request,"替换音乐来源",R.SwapHoriz,"确认替换",
                { request.accept(Unit) }, height = 340) {
                ReviewWarning("替换后，其他插件中的同名来源会停用。")
                ReviewText(request.details)
            }
            is InstallSummary -> ReviewDialog(request,"安装结果",if (request.errors.isEmpty()) R.CheckCircle else R.Info,
                "完成",{ request.accept(Unit) },height = 430) {
                if (request.installed.isNotEmpty()) ReviewGroup("已完成 ${request.installed.size} 项操作") {
                    request.installed.forEach { ReviewText(it) }
                }
                if (request.errors.isNotEmpty()) ReviewGroup("未完成 ${request.errors.size} 项操作") {
                    request.errors.forEach { ReviewText(it) }
                }
            }
        }
    }
}

@Composable
internal fun ReviewHeading(title:String, icon:ImageVector, dismiss:()->Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal=18.dp,vertical=10.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(32.dp).clip(small).background(colors.primary.copy(alpha=.1f)),Alignment.Center) {
            Icon(icon,null,Modifier.size(18.dp),colors.primary)
        }
        Title(title,Modifier.weight(1f),18)
        PanelClose(dismiss)
    }
    HorizontalDivider(color=colors.outlineVariant)
}

@Composable
internal fun ReviewActions(confirm:String,onConfirm:()->Unit,cancel:(()->Unit)?,summary:String="",error:String="",enabled:Boolean=true) {
    HorizontalDivider(color=colors.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(horizontal=18.dp,vertical=10.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        if (error.isEmpty()) Caption(summary, Modifier.weight(1f))
        else Text(error, Modifier.weight(1f).heightIn(max = 48.dp).verticalScroll(rememberScrollState()),
            fontSize = 12.sp, lineHeight = 16.sp, color = colors.error)
        if(cancel!=null) DialogButton("取消",onClick=cancel)
        DialogButton(confirm,primary=true,enabled=enabled,onClick=onConfirm)
    }
}

@Composable
internal fun ReviewBody(modifier:Modifier=Modifier,content:@Composable ColumnScope.()->Unit) {
    val scroll = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxWidth().background(colors.background)) {
        val compact = maxHeight < 250.dp
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(if (compact) 10.dp else 16.dp),
            Arrangement.spacedBy(if (compact) 8.dp else 14.dp),content=content)
        Box(Modifier.matchParentSize()) {
            VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical=5.dp))
        }
    }
}

@Composable
internal fun ReviewDialog(request:PluginInteraction<*>,title:String,icon:ImageVector,confirm:String,
                         submit:()->Unit,error:String="",height:Int=520,enabled:Boolean=true,body:@Composable ColumnScope.()->Unit) {
    val done = request is InstallSummary
    val close: ()->Unit = if (done) submit else request::dismiss
    CodaSheet(close,width=500.dp,height=Dp.Unspecified) {
        ReviewHeading(title,icon,close)
        ReviewBody(Modifier.weight(1f,fill=false).heightIn(max=(height-110).dp),body)
        ReviewActions(confirm,submit,if(done) null else close,error=error,enabled=enabled)
    }
}

@Composable
internal fun ReviewGroup(label:String,content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Line(label,Modifier.padding(start=2.dp),14,weight=FontWeight.Medium)
        Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(12.dp),color=colors.surface,
            border=BorderStroke(1.dp,colors.outlineVariant)) {
            Column(Modifier.padding(horizontal=12.dp,vertical=9.dp),verticalArrangement=Arrangement.spacedBy(4.dp),content=content)
        }
    }
}

@Composable
internal fun ReviewText(text:String,emphasized:Boolean=false) {
    SelectionContainer {
        Text(text,fontSize=13.sp,lineHeight=19.sp,
            color=if (emphasized) colors.onSurface else colors.onSurfaceVariant,
            fontWeight=if (emphasized) FontWeight.Medium else FontWeight.Normal)
    }
}

@Composable
internal fun PluginDigest(digest: String) {
    Text("SHA-256  $digest", fontFamily = FontFamily.Monospace, fontSize = 12.sp,
        lineHeight = 17.sp, color = colors.onSurfaceVariant)
}

@Composable
internal fun ReviewWarning(text:String) {
    Row(Modifier.fillMaxWidth().clip(small).background(colors.primary.copy(alpha=.075f)).padding(11.dp),
        horizontalArrangement=Arrangement.spacedBy(9.dp)) {
        Icon(R.WarningAmber,null,Modifier.size(17.dp),colors.primary)
        Text(text,fontSize=13.sp,lineHeight=18.sp,color=colors.onSurface)
    }
}

@Composable
internal fun ReviewToggle(label:String,checked:Boolean,note:String="",enabled:Boolean=true,change:(Boolean)->Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    Row(Modifier.fillMaxWidth().heightIn(min=38.dp).clip(small)
        .then(if (enabled) hand else Modifier)
        .then(if (hovered && enabled) Modifier.background(colors.onSurface.copy(.055f)) else Modifier)
        .then(if (focused) Modifier.border(1.dp, colors.primary, small) else Modifier)
        .toggleable(checked, source, null, enabled, Role.Checkbox, change).padding(vertical=4.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        CodaCheck(checked,null,enabled=enabled)
        Column(Modifier.weight(1f)) {
            Text(label,fontSize=13.sp,lineHeight=18.sp,color=colors.onSurface.copy(alpha=if(enabled) 1f else .48f))
            if(note.isNotEmpty()) Text(note,fontSize=12.sp,lineHeight=17.sp,color=colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ReviewEditor(value:String,hint:String,modifier:Modifier = Modifier,
                          onLoginPaste: (() -> Unit)? = null, change:(String)->Unit) {
    var focus by remember { mutableStateOf(false) }
    var blocked by remember { mutableStateOf(false) }
    BasicTextField(value,{ input ->
        blocked = looksLikeLoginData(input)
        if (blocked) onLoginPaste?.invoke() else change(input)
    },modifier.fillMaxWidth().onFocusChanged { focus=it.isFocused }
        .background(colors.background,small).border(1.dp,if(focus) colors.primary else colors.outlineVariant,small)
        .padding(10.dp),minLines=3,maxLines=6,textStyle=TextStyle(colors.onSurface,13.sp,lineHeight=19.sp),
        cursorBrush=SolidColor(colors.primary),decorationBox={ field ->
            Box {
                if(value.isEmpty()) Text(hint,fontSize=13.sp,color=colors.onSurfaceVariant)
                field()
            }
        })
    if (blocked && onLoginPaste == null) ReviewWarning(LOGIN_PASTE_HINT)
}

@Composable
private fun ReviewService(request:ServiceReview) {
    var anonymous by remember { mutableStateOf(request.anonymous) }
    var accounts by remember { mutableStateOf(request.allowed) }
    var clear by remember { mutableStateOf(false) }
    var replacement by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    val noAccess = !anonymous && accounts.isEmpty()
    val confirm = if (noAccess) "保存但不授权" else "保存授权"
    ReviewDialog(request,"授权签名服务",R.VerifiedUser,confirm,{
        if (problem.isNotEmpty() && !clear) return@ReviewDialog
        val secret = try {
            replacement.takeIf { !clear && it.isNotBlank() }?.let { PluginSecret(serviceToken(it)) }
        } catch (_: IllegalArgumentException) {
            problem = "请检查服务令牌格式"
            return@ReviewDialog
        }
        request.accept(ServiceChoice(anonymous,accounts,clear,secret))
    },error=if (clear) "" else problem,height=620,enabled=problem.isEmpty() || clear) {
        ReviewWarning("服务将收到签名所需的请求信息。授权账号时可能包含该账号的 Cookie，请核实服务地址。")
        if (noAccess) ReviewText("只保存配置不会授权签名。需要使用时，请确认服务可信并选择游客或当前账号。")
        ReviewGroup("实际服务地址") { ReviewText(request.address,true) }
        ReviewGroup("授权范围") {
            if (!request.canGrant) ReviewText("请先启用来源并检查插件网络权限。这里仍可撤销授权。")
            ReviewToggle("允许游客请求",anonymous,"未登录时的签名请求可能包含搜索词。",
                request.canGrant || anonymous) { anonymous=it }
            if (request.active == null) ReviewText("如需授权账号，请先登录并选中账号，再返回这里。")
            for ((id,name) in request.accounts) {
                val status = if (id == request.active) "当前账号" else "已授权账号"
                val ref = remember(id) { coda.online.serviceAccountRef(id) }
                ReviewToggle(reviewLabel(name),id in accounts,"$status  ·  $ref",
                    id in accounts || request.canGrant && id == request.active) {
                    accounts=if(it) accounts+id else accounts-id
                }
            }
        }
        ReviewGroup("服务令牌") {
            if (request.challenges.isNotEmpty()) {
                val failed = request.challenges.map { (id, sent) ->
                    val scope = if (id == null) "游客" else "账号 ${coda.online.serviceAccountRef(id)}"
                    "$scope（${if (sent) "已附令牌" else "未附令牌"}）"
                }
                ReviewWarning("服务曾返回 401：${failed.joinToString("、")}。请更换令牌或核对服务地址。")
            }
            when {
                request.savingToken -> ReviewText("将保存本次输入的自定义令牌。被拒绝后不会自动更换令牌。")
                request.hasToken && request.bundled -> ReviewToggle("恢复默认令牌",clear,
                    "勾选后将删除自定义令牌，改用通过校验的插件随附令牌。") { clear=it }
                request.hasToken -> ReviewToggle("清除已保存的令牌",clear,"不勾选将保留原令牌。") { clear=it }
                request.bundled -> ReviewText("服务地址和插件随附令牌通过校验后，将使用该令牌。无需手动填写。")
                else -> ReviewText("仅填写服务方提供的令牌。更改服务地址不会迁移旧令牌。")
            }
            if (!request.savingToken && !clear) {
                OutlinedTextField(replacement, { value ->
                    problem = when {
                        value.length > 4112 -> "令牌过长，请核对内容"
                        looksLikeLoginData(value) -> "已拦截登录数据。请填写服务方提供的令牌，或取消。"
                        else -> ""
                    }
                    replacement = if (problem.isEmpty()) value else ""
                }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (request.hasToken) "更换令牌（留空保留）" else "自定义令牌（可选）") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                if (problem.isNotEmpty()) Pill("放弃本次输入") {
                    replacement = ""
                    problem = ""
                }
                if (replacement.isNotBlank()) ReviewText("将优先使用自定义令牌，失败后不会自动切换。")
            }
        }
        ReviewGroup("插件请求信息") { ReviewText(request.description) }
    }
}

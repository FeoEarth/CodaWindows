// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import coda.system.pickFiles
import coda.update.UpdateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.KeyboardFocusManager

@Composable
internal fun UpdateChecks(service: UpdateStore, open: () -> Unit) {
    val state by service.state.collectAsState()
    LaunchedEffect(service, state.automatic) {
        while (state.automatic) {
            service.check(background = true)
            delay(60L * 60 * 1000)
        }
    }
    if (state.notify) {
        var show by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            snapshotFlow { ModalGate.active }.first { !it }
            show = true
        }
        if (show) CodaDialog(state.message,service::dismiss,"查看更新",{ service.dismiss(); open() },cancel = "稍后") {
            Text("可在「关于与更新」中查看发行说明、下载并校验新版本。")
        }
    }
}

@Composable
internal fun UpdatePanel(service: UpdateStore, quit: () -> Unit) {
    val state by service.state.collectAsState()
    val uiScope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf<Boolean?>(null) }
    var tokenEditor by remember { mutableStateOf(false) }
    var fileError by remember { mutableStateOf("") }
    val ready = !state.busy
    PreferenceGroup("应用更新") {
        Bar {
            Line("每天自动检查",Modifier.weight(1f))
            CodaSwitch(state.automatic,service::automatic,enabled = ready)
        }
        Bar {
            Line("包含预发布版本",Modifier.weight(1f))
            CodaSwitch(state.preview,service::preview,enabled = ready)
        }
        PreferenceActions {
            Pill("检查更新",R.Refresh,strong = true,enabled = ready) {
                fileError = ""
                service.startCheck()
            }
            Pill("校验本地包",R.FolderOpen,enabled = ready) {
                fileError = ""
                val file = try {
                    pickFiles(KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow,"选择 Coda Windows 发行包",
                        extensions = listOf(if (service.installed) "exe" else "zip")).singleOrNull()
                } catch (e: Exception) {
                    fileError = safeError(e)
                    null
                }
                if (file != null) service.startLocal(file.toPath())
            }
        }
        if (fileError.isNotEmpty()) Text(fileError,color = colors.error)
        if (state.message.isNotEmpty()) Text(state.message)
        state.progress?.let { value ->
            LinearProgressIndicator(progress = { value / 100f },modifier = Modifier.fillMaxWidth())
            Pill("取消下载 · $value%") { service.cancel() }
        }
        state.release?.let { release ->
            if (release.notes.isNotBlank()) PreferenceNote(release.notes)
            if (state.verified == null) Pill("下载并校验 · ${release.payload.size / 1048576} MiB",R.Download,
                strong = true,enabled = ready) { service.startDownload(release) }
        }
        state.verified?.let { item ->
            SelectionContainer { PreferenceNote("${item.file.fileName}\nSHA-256  ${item.digest}") }
            if (service.installed) {
                Pill("退出并安装 ${item.version.name}",strong = true,enabled = ready) { confirm = false }
            } else {
                PreferenceNote("请退出后将 ZIP 解压到新的目录。保留旧目录即可回退。")
                Pill("打开下载目录",R.FolderOpen,enabled = ready) {
                    uiScope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) { java.awt.Desktop.getDesktop().open(item.file.parent.toFile()) }
                        }.onFailure { fileError = "无法打开下载目录" }
                    }
                }
            }
        }
        service.previous?.let { old ->
            Pill("回退到 ${old.name}",enabled = ready) { confirm = true }
        }
        PreferenceNote("公开更新无需令牌。也可选择本项目发布的${if (service.installed) "安装程序" else "免安装 ZIP"}及同目录的 SHA256SUMS 离线校验。")
        PreferenceActions {
            Pill(if (state.saved) "更换令牌" else "保存令牌",R.Key,enabled = ready) { tokenEditor = true }
            if (state.saved) Pill("移除令牌",enabled = ready) { service.startToken(null) }
        }
    }
    if (tokenEditor) {
        var value by remember { mutableStateOf("") }
        var blocked by remember { mutableStateOf(false) }
        fun cancel() { value = ""; tokenEditor = false }
        fun save() {
            if (ready && value.isNotBlank()) {
                val token = value
                cancel()
                service.startToken(token)
            }
        }
        CodaDialog("保存 GitHub 细粒度令牌",::cancel,"保存",::save,enabled = ready && value.isNotBlank()) {
            Text("通常无需令牌。如需提高访问限额，请仅授予 FeoEarth/CodaWindows 的 Contents 只读权限。")
            PreferenceNote("令牌只会发送至 api.github.com，并由当前 Windows 用户的 DPAPI 保护。")
            CodaInput(value,{ blocked = false; value = it },Modifier.fillMaxWidth(),"令牌",password = true,
                onSubmit = ::save, onLoginPaste = { blocked = true; value = "" })
            if (blocked) Text("已拦截登录数据。这里只能填写 GitHub 令牌。",color = colors.error)
        }
    }
    confirm?.let { revert ->
        CodaDialog(if (revert) "退出并恢复上个版本？" else "退出并启动安装程序？",{ confirm = null },
            if (revert) "确认回退" else "确认安装", {
                confirm = null
                service.startLaunch(revert, quit)
            },enabled = ready) {
            Text("音乐播放会停止。用户数据将保留，旧版可能无法读取新版数据。")
            Text("安装包未签名，SHA-256 仅核对文件完整性，请确认来源可信。",color = colors.error)
        }
    }
}

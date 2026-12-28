// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.Link
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import coda.plugins.LINK_INPUT_LIMIT
import coda.plugins.PLUGIN_BATCH_LIMIT
import coda.plugins.pluginLinks

internal fun Session.importPlugins(inputs: List<String>) {
    if (inputs.isEmpty()) return
    work {
        val before = online.state.value.plugins
        online.installBatch(inputs)
        // Multi-item operations already present a per-item summary.
        if (inputs.size != 1) return@work
        val item = online.state.value.plugins.singleOrNull { it !in before } ?: return@work
        val status = when {
            item.error != null || !item.enabled || item.lx && "net" !in item.permissions -> item.statusLabel()
            item.lx && !item.lxAutomatic -> "仅手动选源，可在自定义音源中授权自动匹配"
            item.lx -> "已启用自动匹配"
            item.services.values.any { it.isBlank() } -> "请在插件详情中配置签名服务"
            else -> item.statusLabel()
        }
        notify("${reviewLabel(item.name)} · $status")
    }
}

@Composable
internal fun PluginLinks(dismiss: () -> Unit, submit: (List<String>) -> Unit) {
    var text by remember { mutableStateOf("") }
    var rejected by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    // Changing the text must invalidate the previous submit action immediately.
    val input = text
    val parsed by key(input) {
        produceState<Result<List<String>>?>(null) {
            value = withContext(Dispatchers.Default) { runCatching { pluginLinks(input, manual = true) } }
        }
    }
    val links = parsed?.getOrNull().orEmpty()
    val issue = rejected.ifEmpty { parsed?.exceptionOrNull()?.message.orEmpty() }
    CodaSheet(dismiss, 500.dp, 370.dp) {
        ReviewHeading("从链接导入", R.Link, dismiss)
        ReviewBody(Modifier.weight(1f)) {
            ReviewText("支持插件包、订阅和 LX 音源。每行一个公网直链，最多 ${PLUGIN_BATCH_LIMIT} 条。")
            LaunchedEffect(focus) { focus.requestFocus() }
            ReviewEditor(text, "https://…/plugin.codaplugin\nhttps://…/index.json", Modifier.focusRequester(focus),
                onLoginPaste = { rejected = LOGIN_PASTE_HINT }) {
                rejected = if (it.length > LINK_INPUT_LIMIT) "内容过长，请分批导入" else ""
                if (rejected.isEmpty()) text = it
            }
            if (rejected.isNotEmpty()) Pill("放弃本次粘贴") { rejected = "" }
            ReviewText("推荐 HTTPS。HTTP 直链可一次确认，仅限本次读取插件包和 LX 脚本。重复链接只读取一次。")
        }
        ReviewActions("读取并审核", { submit(links) }, dismiss,
            summary = "共 ${links.size} 个链接", error = issue, enabled = issue.isEmpty() && links.isNotEmpty())
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.unit.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import coda.core.Account
import coda.library.AccountReview
import coda.library.syncID

private fun Account.label(): String {
    val display = name.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.take(42)
    return "$sourceId · $display · ${id.take(24)}"
}

@Composable
internal fun Session.AccountSync(dir: String, scope: String, review: MutableState<AccountReview?>) {
    var snapshot by review
    val current = snapshot
    if (dir.isEmpty()) {
        PreferenceNote("请先连接受信任的同步目录。普通同步不交换登录凭据。")
        return
    }
    Text("共享文件中的登录凭据为明文，目录读者可能以你的身份登录。仅在自己控制的私有目录使用。",
        color = colors.error, fontSize = 13.sp, lineHeight = 19.sp)
    Bar {
        Pill(if (current == null) "读取共享账户" else "重新读取", enabled = busy == 0) {
            val location = if (dir == ":icloud:") "iCloud Drive · ${scope.take(8)}" else dir
            ask("读取共享登录记录？", "将从 $location 读取账户文件。此操作不会登录或发布。", "读取") {
                snapshot = null
                work { snapshot = library.reviewAccounts(scope) }
            }
        }
        if (current != null) Pill("收起", enabled = busy == 0) { snapshot = null }
    }
    if (current == null) return
    val local by online.state.collectAsState()
    fun change(message: String, action: suspend () -> Unit) {
        if (snapshot !== current || busy != 0) return
        work {
            check(snapshot === current) { "共享记录已变化，请重新读取" }
            try {
                action()
                notify(message)
            } finally {
                if (snapshot === current) snapshot = null
            }
            if (library.accountDestination() == scope) snapshot = library.reviewAccounts(scope)
        }
    }
    Text(current.location)
    Title("从本机发布", size = 15)
    if (local.accounts.isEmpty()) Caption("没有可发布的本机账户")
    local.accounts.forEach { account ->
        Bar {
            PreferenceNote(account.label(), Modifier.weight(1f))
            Pill("发布", enabled = busy == 0) {
                val warning = if (current.offered.any { it.syncID == account.syncID })
                    "同一账户已有共享版本，发布可能覆盖其他设备使用的登录状态。" else ""
                ask("明文共享登录凭据？",
                    "${account.label()}\n${current.location}\n$warning 其他设备可读取并使用这份凭据。仅发布本次副本，不会自动续传。",
                    "确认发布") {
                    change("已发布此账户的登录状态") { library.publishAccount(current, account) }
                }
            }
        }
    }
    Title("读取并验证", size = 15)
    if (current.offered.isEmpty()) Caption("暂无共享登录记录")
    current.offered.forEach { account ->
        val exists = local.accounts.any { it.syncID == account.syncID }
        Bar {
            PreferenceNote(account.label(), Modifier.weight(1f))
            val enabled = local.sources.any { it.id == account.sourceId && !it.matchOnly && it.problem == null }
            if (!enabled && !exists) Pill("管理插件") { go(Page.Plugins) }
            else Pill(if (exists) "本机已存在" else "验证并保存", enabled = !exists && busy == 0) {
                ask("允许插件验证这份凭据？",
                    "${account.label()}\n${current.location}\n凭据将交给此来源已启用的插件进行联网验证，验证通过后在本机加密保存，不切换当前账户。",
                    "验证并保存") {
                    change("已保存，可在账号管理中切换") { library.receiveAccount(current, account) }
                }
            }
        }
    }
    if (current.published.isNotEmpty()) Title("本机发布的副本", size = 15)
    current.published.forEach { account ->
        Bar {
            PreferenceNote(account.label(), Modifier.weight(1f))
            Pill("撤下", enabled = busy == 0) {
                ask("从目录撤下本机副本？",
                    "${account.label()}\n${current.location}\n不会撤销服务登录，也不能清除其他设备或历史版本中保存的副本。",
                    "撤下") {
                    change("已撤下本机副本") { library.withdrawAccount(current, account) }
                }
            }
        }
    }
}

@Composable
internal fun Session.LoginClipboard() {
    val local by online.state.collectAsState()
    fun clipboard() = java.awt.Toolkit.getDefaultToolkit().systemClipboard
    var preview by remember(selection) { mutableStateOf<List<Account>>(emptyList()) }
    var digest by remember(selection) { mutableStateOf("") }
    fun fingerprint(text: String) = java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
    fun content(): String {
        val format = java.awt.datatransfer.DataFlavor.stringFlavor
        val data = clipboard().getContents(null)
        return (data?.takeIf { it.isDataFlavorSupported(format) }?.getTransferData(format) as? String)
            ?.takeIf { it.isNotBlank() } ?: error("剪贴板里没有登录数据。请先从另一台设备的 Coda 导出并复制。")
    }
    PreferenceNote("登录数据和密码一样重要。只在自己的可信设备间传递，不要发给别人。用完请清空剪贴板和历史。")
    PreferenceActions {
        Pill("从剪贴板导入") {
            ask("读取剪贴板中的登录数据？", "仅在本机预览账户。选择账户并确认后，才会交给对应插件验证。", "预览") {
                work {
                    preview = emptyList()
                    val text = content()
                    val data = coda.library.LoginTransfer.decode(text)
                    digest = fingerprint(text)
                    preview = data.accounts
                }
            }
        }
        val accounts = local.accounts
        Pill("导出登录数据", enabled = accounts.isNotEmpty()) {
            ask("复制全部 ${accounts.size} 个账号的登录数据？",
                "其他应用、剪贴板历史和云剪贴板可能保留这些凭据。请只在可信设备间传递，使用后清空剪贴板和历史。", "复制到剪贴板") {
                work("已复制。导入后请清空剪贴板和历史。") {
                    check(accounts == online.state.value.accounts) { "账号已变化，请重新导出" }
                    val text = coda.library.LoginTransfer.encode(accounts, app.logins::export)
                    clipboard().setContents(java.awt.datatransfer.StringSelection(text), null)
                }
            }
        }
        if (preview.isNotEmpty()) Pill("收起") { preview = emptyList() }
    }
    for (account in preview) {
        val source = local.sources.find { it.id == account.sourceId }
        val duplicate = local.accounts.any { it.syncID == account.syncID }
        Bar {
            PreferenceNote(account.label(), Modifier.weight(1f))
            if (source == null && !duplicate) {
                val step = local.platformStep(provider = account.sourceId)
                Pill(step.label) { go(step.page) }
            } else Pill(if (duplicate) "本机已存在" else "验证并保存", enabled = !duplicate) {
                work {
                    val recipient = app.logins.recipient(account)
                    val expected = digest
                    ask("允许 ${recipient.pluginId} 验证这份凭据？",
                        "${account.label()}\n验证通过后加密保存，不会切换当前账户。", "验证并保存") {
                        work("账户已保存") {
                            val text = content()
                            check(fingerprint(text) == expected) { "剪贴板内容已更改，请重新预览" }
                            val fields = coda.library.LoginTransfer.decode(text).credentials(account)
                            recipient.receive(fields)
                            preview = preview - account
                        }
                    }
                }
            }
        }
    }
}

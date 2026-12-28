// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.*
import coda.plugins.HttpMode
import java.util.prefs.Preferences

// These options only prefill a fresh installation sheet. They do not change
// runtime policy, synced packages, upgrades or grants already on this device.
internal enum class ImportDefault(
    val label: String,
    val recommended: Boolean = false,
    val lx: Boolean = false,
) {
    DeclaredHttps("插件声明的公网 HTTPS 地址", true),
    AudioCdn("允许从其他公网 HTTPS 域名读取音频", true),
    LoginPage("插件明确申请的交互登录页面", true),
    Automatic("自动跨源匹配"),
    Prefetch("提前解析下一首"),
    Probe("查询可用音质"),
    PluginAskHttp("按地址询问 HTTP", true),
    PluginPublicHttp("允许公网 HTTP"),
    LxPublicHttp("允许公网 HTTP", lx = true),
    LxAskHttp("遇到新 HTTP 地址时询问", true, lx = true),
    LxAutomatic("允许自动匹配", lx = true),
    LxOfflineStartup("启动时不联网", lx = true),
    ;

    val key get() = "import.defaults.$name"

    companion object {
        val standard = entries.filterTo(mutableSetOf()) { it.recommended }

        fun read(prefs: Preferences) = entries.filterTo(mutableSetOf()) { prefs.getBoolean(it.key, it.recommended) }
    }
}

private fun httpDefaults(lx: Boolean) = if (lx) ImportDefault.LxAskHttp to ImportDefault.LxPublicHttp
    else ImportDefault.PluginAskHttp to ImportDefault.PluginPublicHttp

internal fun Set<ImportDefault>.httpMode(lx: Boolean): HttpMode {
    val (ask, allow) = httpDefaults(lx)
    return when {
        ask in this -> HttpMode.Ask
        allow in this -> HttpMode.Public
        else -> HttpMode.Blocked
    }
}

@Composable
internal fun Session.ImportDefaults(lx: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    val options = ImportDefault.entries.filter { it.lx == lx }
    val (ask, allow) = httpDefaults(lx)
    val toggles = options - ask - allow
    val mode = importDefaults.httpMode(lx)
    val count = toggles.count { it in importDefaults } + if (mode == HttpMode.Blocked) 0 else 1
    Disclosure("导入默认项  ·  已选 $count / ${toggles.size + 1}", open) { open = !open }
    if (!open) return
    PreferenceNote("只影响新导入时的预选，确认后才生效。已安装、更新和同步的项目不会改变。")
    fun change(option: ImportDefault, on: Boolean) {
        prefs.putBoolean(option.key, on)
        importDefaults = if (on) importDefaults + option else importDefaults - option
    }
    for (option in toggles) Toggle(option.label, option in importDefaults) { change(option, it) }
    HttpOptions(mode) { choice ->
        change(allow, choice == HttpMode.Public)
        change(ask, choice == HttpMode.Ask)
    }
    PreferenceNote(if (lx) "询问不会自动放行明文 HTTP。自动匹配会发送公开曲目信息，可能消耗额度。部分脚本需要联网才能启动。"
        else "交互登录仍需你主动登录。跨源匹配会发送公开曲目信息，提前解析和查询音质可能消耗额度。签名服务需要另行确认。")
    Pill("恢复默认项", enabled = options.any { (it in importDefaults) != it.recommended }) {
        options.forEach { change(it, it.recommended) }
    }
}

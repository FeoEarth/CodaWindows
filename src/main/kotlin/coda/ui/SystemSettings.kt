// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun Session.SystemSettings() {
    // Keep in-flight changes at page scope, independent of lazy row disposal.
    var auto by remember { mutableStateOf<Boolean?>(null) }
    var changingAuto by remember { mutableStateOf(false) }
    var keys by remember { mutableStateOf(prefs.getBoolean("hotkeys", true)) }
    var changingKeys by remember { mutableStateOf(false) }
    val registered by app.registeredKeys.collectAsState()
    LaunchedEffect(app) { auto = withContext(Dispatchers.IO) { app.autoStart } }
    SettingsPage {
        settingGroup("启动、托盘与通知") {
            Toggle("开机启动", auto == true, enabled = auto != null && !changingAuto) { enabled ->
                work {
                    changingAuto = true
                    try {
                        auto = withContext(Dispatchers.IO) {
                            app.autoStart = enabled
                            app.autoStart
                        }
                    } finally { changingAuto = false }
                }
            }
            Pref("notifications", "切歌时显示通知", false)
            Pref("minimizeToTray", "关闭窗口时收起到托盘", true)
            Toggle("启用全局快捷键", keys, enabled = !changingKeys) { enabled ->
                work {
                    changingKeys = true
                    try {
                        val changed = withContext(Dispatchers.IO) {
                            app.hotkeys(enabled).also { if (it) prefs.putBoolean("hotkeys", enabled) }
                        }
                        if (changed) keys = enabled else notify("快捷键注册失败，请检查是否被占用")
                    } finally { changingKeys = false }
                }
            }
            PreferenceNote("全局  Ctrl + Alt + 空格 / ← / →    播放或暂停 / 上一首 / 下一首")
            if (keys) registered?.let { mask ->
                val unavailable = listOf("播放或暂停", "上一首", "下一首").filterIndexed { i, _ -> mask and (1 shl i) == 0 }
                if (unavailable.isNotEmpty()) {
                    PreferenceNote("未生效 · " + unavailable.joinToString("、") + "。请检查是否已被其他应用占用。")
                    Pill("重新注册", enabled = !changingKeys) {
                        work {
                            changingKeys = true
                            try { withContext(Dispatchers.IO) { app.hotkeys(true) } }
                            finally { changingKeys = false }
                        }
                    }
                }
            }
            Pill("应用内快捷键") { go(Page.Shortcuts) }
            PreferenceNote("搜索  " + commands.label(Command.Search) + "     队列  " + commands.label(Command.Queue) +
                "     播放页  " + commands.label(Command.Full))
        }
        settingGroup("系统组件与诊断") {
            val version by produceState("正在检查…", app) {
                value = withContext(Dispatchers.IO) { app.webVersion() ?: "不可用" }
            }
            PreferenceNote("WebView2  $version")
            PreferenceActions {
                Pill("安装 WebView2") { work { withContext(Dispatchers.IO) { app.installWeb() } } }
                Pill("导出诊断日志") {
                    choose("保存诊断", save = "Coda-diagnostics.zip") { work("已导出") { app.exportLogs(it.first()) } }
                }
            }
        }
        item { PreferenceActions { Pill("退出 Coda", R.PowerSettingsNew) { app.quit() } } }
    }
}

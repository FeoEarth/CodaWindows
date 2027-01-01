// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import androidx.compose.material3.Text
import coda.core.*
import coda.system.MusicProxy
import coda.system.WindowsSettings
import coda.playback.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun Session.openWindowsSettings(page: WindowsSettings) = work {
    withContext(Dispatchers.IO) { page.open() }
}

@Composable
internal fun Session.PlaybackSettings() = SettingsPage {
    settingGroup("音质偏好") {
        val metered = currentNetworkMetered()
        for (cost in listOf(false,true)) key(cost) {
            val name = if (cost) "audioQualityMetered" else "audioQuality"
            var tier by audioPreference(name,"exhigh")
            ListeningPreference(cost,cost == metered,tier,true) {
                tier = it
                prefs.put(name,it)
            }
        }
        SpatialPreference()
        DownloadPreference()
        PreferenceNote("实际音质取决于歌曲、账号和音源。点击播放页的音质标识可为当前歌曲选择音源。")
    }
    settingGroup("网络") {
        MusicProxySettings()
    }
    settingGroup("封面") {
        Pref("artwork.anonymousDisplay","匿名加载公开封面", true)
        PreferenceNote("仅用于显示受支持平台的公开封面，遵守网络授权和拒绝规则，不发送登录信息。")
    }
    settingGroup("播放") {
        Pref(LX_RACE_PREFERENCE,"LX 双路错峰竞速",true)
        PreferenceNote("自动选源时，首个 LX 脚本等待 1.5 秒仍未返回，就会尝试第二个。最多同时请求两个脚本，可能额外消耗额度。关闭后按顺序请求。")
        PreferenceLink(Page.Devices,R.Speaker)
        PreferenceLink(Page.Mix,R.GraphicEq)
        PreferenceLink(Page.CustomSources,R.Waves)
    }
}

@Composable
private fun Session.MusicProxySettings() {
    var saved by remember { mutableStateOf(MusicProxy.read(prefs)) }
    val modes = mapOf(MusicProxy.SYSTEM to "跟随系统", MusicProxy.DIRECT to "直连", "manual" to "手动代理")
    var mode by remember { mutableStateOf(if (saved in modes) saved else "manual") }
    var address by remember { mutableStateOf(saved.takeUnless { it in modes }.orEmpty()) }
    fun apply(value: String) {
        prefs.put(MusicProxy.PREFERENCE, value)
        MusicProxy.configure(prefs)
        saved = value
        notify("网络设置已应用于新请求")
    }
    Bar {
        Line("音乐请求", Modifier.weight(1f))
        Choices(modes.getValue(mode), modes.map { (key, label) ->
            label to {
                mode = key
                if (key != "manual" && key != saved) apply(key)
            }
        })
    }
    when (mode) {
        MusicProxy.SYSTEM -> {
            PreferenceNote("跟随 Windows 手动 HTTP 或 SOCKS 代理及例外列表。系统未设置代理时直接联网。")
            if (windows) Pill("打开 Windows 代理设置", Mirror.OpenInNew) { openWindowsSettings(WindowsSettings.Proxy) }
        }
        MusicProxy.DIRECT -> PreferenceNote("音乐请求不使用应用代理或系统代理。")
        else -> {
            val value = address.trim()
            val valid = MusicProxy.endpoint(value) != null
            PreferenceNote("仅使用你信任的代理。填写地址和端口，如 127.0.0.1:7890 或 socks5://127.0.0.1:1080。不支持账号密码。")
            Field(address, "代理地址和端口", Modifier.fillMaxWidth()) { address = it }
            if (!valid && value.isNotEmpty()) Text("请检查地址，端口应为 1 至 65535。", color = colors.error)
            Bar {
                Pill("应用代理", strong = true, enabled = valid && value != saved) { apply(value) }
                Caption(if (value == saved && valid) "已应用" else "当前使用 · ${modes[saved] ?: saved}", Modifier.weight(1f))
            }
        }
    }
    if (mode != MusicProxy.DIRECT) PreferenceNote("代理连接失败时不会自动改为直连。此设置仅保存在本机。")
}

@Composable
internal fun Session.DownloadPreference() {
    val key = "downloadQuality"
    val items = mapOf("" to "跟随播放音质") + qualityChoices
    var value by audioPreference(key,"")
    Bar {
        Line("下载音质",Modifier.weight(1f))
        Choices(items[value] ?: qualityName(value),items.map { (tier,title) ->
            title to {
                value = tier
                if (tier.isEmpty()) prefs.remove(key) else prefs.put(key,tier)
            }
        })
    }
}

@Composable
internal fun Session.MixSettings() {
    val p = playbackLayout()
    val o by player.mixOptions.collectAsState()
    fun set(next: MixOptions) = player.configure(next)
    SettingsPage {
        if (directOutput) {
            settingGroup("纯净直通模式") {
                PreferenceNote("正在绕过软件音量、响度均衡、自动混音和音效。切换到标准模式或高品质独占模式后，会恢复原有设置。")
                Pill("选择输出模式", R.Speaker) { go(Page.Devices) }
            }
            return@SettingsPage
        }
        settingGroup("混音与响度") {
            Toggle("自动混音", p.autoMix, onChange = player::autoMix)
            Toggle("响度均衡", p.normalized, onChange = player::normalize)
            if (p.mixStatus.isNotEmpty()) Text(p.mixStatus, color = colors.onSurfaceVariant)
            Bar {
                Line("过渡方式", Modifier.weight(1f))
                Choices(o.method.label, MixMethod.entries.map { it.label to { set(o.copy(method = it)) } })
            }
        }
        if (o.smart) settingGroup("智能过渡") {
            Bar {
                Line("混音时长", Modifier.weight(1f))
                Choices("${o.bars} 小节", MixOptions.lengths.map { "$it 小节" to { set(o.copy(bars = it)) } })
            }
            Bar {
                Line("提前结束当前歌曲", Modifier.weight(1f))
                Choices("${o.earlyBars} 小节", MixOptions.early.map { "$it 小节" to { set(o.copy(earlyBars = it)) } })
            }
            Toggle("自动对齐速度", o.speed) { set(o.copy(speed = it)) }
            if (o.speed) Bar {
                Line("最大变速", Modifier.weight(1f))
                Choices("${o.maxPercent}%", MixOptions.halfPercents.map { "${it / 2.0}%" to { set(o.copy(maxPercent = it / 2.0)) } })
            }
            Toggle("跳过安静片段", o.skipQuiet) { set(o.copy(skipQuiet = it)) }
            Toggle("允许分析在线歌曲", o.online) { set(o.copy(online = it)) }
            SettingSlider("节拍匹配阈值", o.confidence, MixOptions.thresholds, "%") { set(o.copy(confidence = it)) }
            Bar {
                Line("无法分析节拍时", Modifier.weight(1f))
                Choices(o.fallback.label, MixFallback.entries.map { it.label to { set(o.copy(fallback = it)) } })
            }
            PreferenceNote(o.fallback.detail)
        }
        settingGroup("音量与预加载") {
            Bar {
                Line("音量曲线", Modifier.weight(1f))
                Choices(o.curve.label, MixCurve.entries.map { it.label to { set(o.copy(curve = it)) } })
            }
            PreferenceNote(o.curve.detail)
            SettingSlider("交叉淡化时长", o.fixedDuration, MixOptions.durations, " 秒") { set(o.copy(fixedDuration = it)) }
            SettingSlider("提前加载下一首", o.preload, MixOptions.leads, " 秒") { set(o.copy(preload = it)) }
            Pill("恢复默认混音参数") { set(MixOptions()) }
        }
    }
}

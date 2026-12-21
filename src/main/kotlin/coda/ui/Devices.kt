// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.focus.*
import androidx.compose.ui.semantics.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import coda.playback.*
import kotlinx.coroutines.*

private data class Outputs(val entries: List<Endpoint>, val issue: String?)

internal val OutputMode.title get() = when (this) {
    OutputMode.Standard -> "标准模式"
    OutputMode.Exclusive -> "高品质独占模式"
    OutputMode.Direct -> "纯净直通模式"
}

private val OutputMode.connection get() = when (this) {
    OutputMode.Standard -> "WASAPI 共享 · 48 kHz Float32"
    OutputMode.Exclusive -> "WASAPI Exclusive · DSP"
    OutputMode.Direct -> "WASAPI Exclusive · Bit-perfect"
}

private val OutputMode.detail get() = when (this) {
    OutputMode.Standard -> "保留全部音效和智能混音，可同时听到系统声音，适合日常使用。"
    OutputMode.Exclusive -> "绕过系统混音，保留 Coda 的均衡器、智能混音和音效。"
    OutputMode.Direct -> "自动匹配原始采样率，关闭混音、均衡器、响度调整和软件音量处理，适合外置 DAC 和 Hi-Fi 用户。"
}

internal fun Session.selectOutputMode(mode: OutputMode) {
    if (mode == player.audioRoute.value.mode) return
    if (mode == OutputMode.Direct) {
        ask("开启纯净直通模式？",
            "Coda 的软件音量和静音将失效，声音可能突然变大。请先调低 DAC 或功放的音量。设备不支持原始格式时，播放会停止并提示。",
            "已调低，开启直通") { player.chooseOutputMode(mode) }
    } else player.chooseOutputMode(mode)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Session.OutputModes(short: Boolean) {
    val route = audioRoute
    val compact = short || compactWindow
    Panel {
        Bar {
            Title(if (short && !full) "播放设备 · 输出模式" else "输出模式", Modifier.weight(1f), 15)
            if (route.mode.exclusive && route.deviceFormat != null) Caption("独占中")
        }
        Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (mode in OutputMode.entries) {
                val chosen = route.mode == mode
                val enabled = windows || mode == OutputMode.Standard
                val tint = when {
                    chosen -> colors.primary
                    !enabled -> colors.onSurfaceVariant
                    else -> colors.onSurface
                }
                Row(Modifier.fillMaxWidth().clip(small)
                    .background(if (chosen) colors.primary.copy(.075f) else Color.Transparent)
                    .semantics { selected = chosen; role = Role.RadioButton }
                    .control(enabled, { selectOutputMode(mode) }, small)
                    .padding(horizontal = 11.dp, vertical = if (compact) 6.dp else 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(Modifier.padding(top = 2.dp).size(17.dp).border(1.5.dp,
                        if (chosen) colors.primary else colors.outline, CircleShape), Alignment.Center) {
                        if (chosen) Box(Modifier.size(9.dp).background(colors.primary, CircleShape))
                    }
                    Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        FlowRow(maxItemsInEachRow = if (compact) 2 else 1,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                            itemVerticalAlignment = Alignment.CenterVertically) {
                            Line(mode.title + if (mode == OutputMode.Standard) "（默认）" else "",
                                color = tint, weight = FontWeight.SemiBold)
                            Text(mode.connection, color = tint, fontSize = 12.sp, lineHeight = 17.sp)
                        }
                        Text(mode.detail, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
            }
        }
        route.deviceFormat?.let {
            Text("当前输出  ·  $it", color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
        }
        if (route.mode.exclusive) {
            val error = playerDisplay.error
            if (error != null) Text(error, color = colors.error, fontSize = 12.sp, lineHeight = 17.sp)
            else PreferenceNote(if (route.mode == OutputMode.Direct)
                "请先调低设备音量。直通时 Coda 无法静音，暂停即可释放设备。"
            else "其他应用可能暂时无法发声。暂停播放即可释放设备。")
        }
    }
}

@Composable
private fun outputs(version: Int = 0): Outputs {
    var entries by remember { mutableStateOf(emptyList<Endpoint>()) }
    var issue by remember { mutableStateOf<String?>("正在查找音频设备…") }
    if (windows) LaunchedEffect(version) {
        while (isActive) {
            try {
                entries = withContext(Dispatchers.IO) { endpoints() }
                issue = if (entries.isEmpty()) "未检测到可用的音频输出设备" else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                issue = "缺少 WASAPI 组件，请检查安装目录"
                break
            } catch (_: Exception) {
                entries = emptyList()
                issue = "无法枚举音频设备"
            }
            delay(3000)
        }
    }
    return Outputs(entries, issue)
}

@Composable
private fun OutputChoice(name: String, detail: String?, chosen: Boolean, follow: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(small).semantics { selected = chosen }.action(choose)
        .padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Box(Modifier.size(26.dp).background(if (chosen) colors.primary else colors.onSurface.copy(.09f),CircleShape),
            Alignment.Center) {
            Icon(if (follow) R.Laptop else R.Speaker, null, Modifier.size(15.dp),
                if (chosen) colors.onPrimary else colors.onSurface)
        }
        Column(Modifier.weight(1f),Arrangement.spacedBy(1.dp)) {
            Line(name)
            if (detail != null) Caption(detail, size = 11)
        }
        if (chosen) Icon(R.Check, "当前输出", Modifier.size(16.dp), colors.primary)
    }
}

@Composable
private fun Session.OutputPanel(devices: Outputs, close: () -> Unit, settings: Boolean) {
    val id by player.endpoint.collectAsState()
    val first = remember { FocusRequester() }
    CodaOutputFrame(first, settings, close) {
        val actual = devices.entries.firstOrNull { it.system }
        OutputChoice("跟随系统默认设备", actual?.name ?: if (!windows) "Java Sound" else null, id == null, true) {
            player.chooseEndpoint(null)
            close()
        }
        if (windows) {
            Caption("固定应用输出", Modifier.padding(start = 8.dp,top = 8.dp,bottom = 2.dp), size = 11)
            val unavailable = devices.issue ?: if (id != null && devices.entries.none { it.id == id }) "指定设备已断开" else null
            if (unavailable != null) Caption(unavailable,Modifier.padding(8.dp))
            devices.entries.forEach { device ->
                key(device.id) {
                    OutputChoice(device.name,if (device.system) "当前系统默认" else "WASAPI", id == device.id,false) {
                        player.chooseEndpoint(device.id)
                        close()
                    }
                }
            }
            if (settings) {
                HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), color = colors.outlineVariant)
                Caption("输出模式", Modifier.padding(start = 8.dp, bottom = 3.dp), size = 11)
                for (mode in OutputMode.entries) {
                    Menu(mode.title, checked = audioRoute.mode == mode) {
                        close()
                        selectOutputMode(mode)
                    }
                }
                audioRoute.deviceFormat?.let { Caption(it, Modifier.padding(horizontal = 8.dp), size = 11) }
            }
        }
    }
}

@Composable
private fun Session.CodaOutputFrame(first: FocusRequester, settings: Boolean, close: () -> Unit,
                                    rows: @Composable ColumnScope.() -> Unit) {
    CodaPopover(290.dp,close) {
        // Popup is a separate composition. Request focus only after the inner
        // controls are attached, never when the caller merely requests a popup.
        LaunchedEffect(first) { first.requestFocus() }
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
            Line("输出设备", Modifier.padding(horizontal = 14.dp, vertical = 6.dp),weight = FontWeight.SemiBold)
            val scroll = rememberScrollState()
            Box(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = 6.dp)
                    .focusRequester(first).focusGroup(),content = rows)
                Box(Modifier.matchParentSize()) {
                    VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
            }
            if (settings) {
                HorizontalDivider(Modifier.padding(horizontal = 14.dp,vertical = 6.dp), color = colors.outlineVariant)
                if (windows) Menu("声音设置…", Mirror.OpenInNew) { close(); soundSettings() }
                if (full) Menu("背景与画质", R.Palette) { close(); openGraphics() }
                Menu("播放设备设置", R.Settings) { close(); go(Page.Devices) }
            }
        }
    }
}

@Composable
internal fun Session.DevicePicker(hit: Int = 34, named: Boolean = false) {
    var show by remember { mutableStateOf(false) }
    val selected by player.endpoint.collectAsState()
    val devices = if (named || show) outputs() else null
    val click = { show = true }
    Box {
        if (named) {
            val active = devices?.entries?.find { if (selected == null) it.system else it.id == selected }
            val text = when {
                selected == null -> listOfNotNull("系统默认", active?.name).joinToString(" · ")
                active != null -> active.name
                else -> devices?.issue ?: "设备已断开"
            }
            val tint = Color.White.copy(.85f)
            Row(Modifier.height(36.dp).clip(small).action(click).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(R.Laptop, "播放设备", Modifier.size(18.dp), tint)
                Line(text, Modifier.weight(1f, fill = false), 13, tint, FontWeight.Medium)
            }
        } else Glyph(R.Speaker, "播放设备 · " + audioRoute.mode.title, active = audioRoute.mode.exclusive,
            size = 18, hit = hit, onClick = click)
        if (show && devices != null) OutputPanel(devices,{ show = false },settings = true)
    }
}

@Composable
internal fun Session.DevicesPanel(short: Boolean) {
    val id by player.endpoint.collectAsState()
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!full && !short) PreferenceHeading("播放设备")
            OutputModes(short)
            Panel {
                Title("音频输出", size = 15)
                if (windows) {
                    var version by remember { mutableIntStateOf(0) }
                    val devices = outputs(version)
                    val selected = devices.entries.find { if (id == null) it.system else it.id == id }
                    var choose by remember { mutableStateOf(false) }
                    Bar {
                        Line(if (id == null) "跟随系统" else "固定设备", Modifier.weight(1f))
                        Glyph(R.Refresh, "刷新设备列表") { version++ }
                        Box {
                            Pill("选择输出", R.ExpandMore) { choose = true }
                            if (choose) OutputPanel(devices,{ choose = false },settings = false)
                        }
                    }
                    val problem = devices.issue ?: if (selected != null) null
                        else if (id == null) "系统默认设备不可用" else "指定设备已断开，请重新连接或切换输出"
                    Text(problem ?: selected?.name.orEmpty(), color = if (selected == null && devices.issue == null)
                        colors.error else colors.onSurface, fontSize = 13.sp, lineHeight = 18.sp)
                    Text("固定设备断开时暂停播放，避免声音从其他设备传出。",
                        color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
                    Pill("打开系统声音设置", Mirror.OpenInNew) { soundSettings() }
                } else Text("开发环境使用 Java Sound 默认设备。Windows 支持选择 WASAPI 输出。",
                    color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp)
            }
            Panel { PlayerGraphics() }
        }
    }
}

private fun Session.soundSettings() = work {
    withContext(Dispatchers.IO) {
        java.awt.Desktop.getDesktop().browse(java.net.URI("ms-settings:sound"))
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// macOS CommandMenu and ShortcutManager behavior adapted for Windows.
package coda.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import coda.core.*
import java.awt.event.KeyEvent as VK
import java.util.prefs.Preferences

internal enum class Command(val title: String, val code: Int, val modifiers: Int = 1) {
    Toggle("播放或暂停", VK.VK_SPACE, 0), Previous("上一首", VK.VK_LEFT), Next("下一首", VK.VK_RIGHT),
    Order("播放顺序", VK.VK_S, 3), RepeatMode("循环模式", VK.VK_R, 3),
    Heart("喜欢或取消喜欢", VK.VK_L, 3), Lyrics("歌词侧栏", VK.VK_L), Queue("播放队列", VK.VK_U),
    Up("音量增加", VK.VK_UP), Down("音量降低", VK.VK_DOWN),
    Full("播放页", VK.VK_ENTER), Mini("迷你播放器", VK.VK_M), Flow("切换封面流", VK.VK_BACK_SLASH),
    Search("搜索", VK.VK_F), Folder("导入音乐文件夹", VK.VK_O), Settings("设置", VK.VK_COMMA),
    Overlay("桌面歌词", VK.VK_D, 3), Close("关闭播放页", VK.VK_ESCAPE, 0);
    val shortcut get() = code + (modifiers shl 16)
}

private fun KeyEvent.code() = key.nativeKeyCode + (if (isCtrlPressed) 65536 else 0) +
    (if (isShiftPressed) 131072 else 0) + (if (isAltPressed) 262144 else 0)

// Editors keep text input (including AltGr), movement, selection, IME and editing commands.
// A shortcut assigned outside a field can still be useful even if a field reserves it.
internal fun searchFromEditor(code: Int): Boolean {
    if (!shortcutAllowed(Command.Search, code)) return false
    val key = code and 65535
    val modifiers = code ushr 16
    if (modifiers and 4 != 0) return false
    if (key in VK.VK_F1..VK.VK_F12 || key in VK.VK_F13..VK.VK_F24) return true
    return modifiers and 1 != 0 && key in VK.VK_A..VK.VK_Z && key != VK.VK_A
}

internal fun shortcutAllowed(command: Command, code: Int): Boolean {
    val key = code and 65535
    val modifiers = code ushr 16
    if (key in listOf(VK.VK_CONTROL, VK.VK_ALT, VK.VK_ALT_GRAPH, VK.VK_SHIFT, VK.VK_TAB,
        VK.VK_WINDOWS, VK.VK_META, VK.VK_ESCAPE, VK.VK_UNDEFINED)) return false
    if (code == (65536 + VK.VK_A) || code == VK.VK_F10) return false
    if (modifiers and 4 != 0 && key in listOf(VK.VK_F4, VK.VK_SPACE, VK.VK_LEFT)) return false
    if (modifiers == 4 && MenuGroup.forKey(key) != null)
        return false
    if (command == Command.Search && modifiers and 1 != 0 &&
        key in listOf(VK.VK_C, VK.VK_V, VK.VK_X, VK.VK_Y, VK.VK_Z, VK.VK_INSERT)) return false
    // A bare or Shift-modified letter is text, even when a field is gaining focus.
    if (command == Command.Search && modifiers and 5 == 0 &&
        (key in VK.VK_A..VK.VK_Z || key in VK.VK_0..VK.VK_9 || key in VK.VK_NUMPAD0..VK.VK_NUMPAD9 ||
            key == VK.VK_SPACE)) return false
    return true
}

internal class Commands(private val prefs: Preferences) {
    val menu = ApplicationMenu()
    val keys = mutableStateMapOf<Command,Int>().apply {
        Command.entries.forEach { put(it, prefs.getInt("key.$it", it.shortcut)) }
    }
    fun reset() {
        Command.entries.forEach { keys[it] = it.shortcut; prefs.remove("key.$it") }
    }
    fun reset(command: Command): Boolean {
        if (keys.any { it.key != command && it.value == command.shortcut }) return false
        keys[command] = command.shortcut
        prefs.remove("key.$command")
        return true
    }
    fun assign(command: Command, code: Int): Boolean {
        if (!shortcutAllowed(command, code) || keys.any { it.key != command && it.value == code }) return false
        keys[command] = code
        prefs.putInt("key.$command", code)
        return true
    }
    fun match(e: KeyEvent) = keys.entries.firstOrNull { it.value == e.code() }?.key
    fun label(cmd: Command): String {
        val code = keys[cmd] ?: cmd.shortcut
        return buildList {
            if (code and 65536 != 0) add("Ctrl")
            if (code and 131072 != 0) add("Shift")
            if (code and 262144 != 0) add("Alt")
            add(when (val key = code and 65535) {
                VK.VK_LEFT -> "←"; VK.VK_RIGHT -> "→"; VK.VK_UP -> "↑"; VK.VK_DOWN -> "↓"
                VK.VK_SPACE -> "空格"
                VK.VK_COMMA -> ","
                VK.VK_BACK_SLASH -> "\\"
                VK.VK_PERIOD -> "."
                VK.VK_SLASH -> "/"
                else -> VK.getKeyText(key)
            })
        }.joinToString(" + ")
    }
}

internal fun Session.captureBinding(event: KeyEvent): Boolean {
    val action = binding ?: return false
    if (event.isAltPressed && event.key.nativeKeyCode in listOf(VK.VK_F4, VK.VK_SPACE, VK.VK_TAB)) {
        binding = null
        return false
    }
    if (event.key == Key.Escape) binding = null
    else if (event.key.nativeKeyCode !in setOf(VK.VK_CONTROL, VK.VK_SHIFT, VK.VK_ALT)) {
        if (!commands.assign(action, event.code())) {
            val conflict = commands.keys.entries.firstOrNull { it.value == event.code() && it.key != action }
            notify(if (conflict == null) "该组合不可用" else "已由「" + conflict.key.title + "」使用")
        }
        binding = null
    }
    return true
}

internal fun Command.available(hasTrack: Boolean, radio: Boolean = false) = when (this) {
    Command.Toggle, Command.Next,
    Command.Heart, Command.Full, Command.Lyrics -> hasTrack
    Command.Queue, Command.Previous, Command.Order, Command.RepeatMode -> hasTrack && !radio
    else -> true
}

internal fun Session.runCommand(action: Command) {
    val p = player.state.value
    if ((action == Command.Up || action == Command.Down) && directOutput) {
        notify("纯净直通模式下请用设备调节音量")
        return
    }
    if (!action.available(p.song != null, !p.radioSource.isNullOrBlank())) {
        if (action == Command.Queue && !p.radioSource.isNullOrBlank()) notify("私人 FM 播放时无法打开队列")
        return
    }
    when (action) {
        Command.Toggle -> player.toggle()
        Command.Next -> player.next()
        Command.Previous -> player.previous()
        Command.Order -> player.shuffle(!p.shuffle)
        Command.RepeatMode -> player.repeat(Repeat.entries[(p.repeat.ordinal + 1) % Repeat.entries.size])
        Command.Heart -> p.song?.let { toggleLike(it) }
        Command.Up -> player.volume((p.volume + .05f).coerceAtMost(1f))
        Command.Down -> player.volume((p.volume - .05f).coerceAtLeast(0f))
        Command.Search -> selectRoot(Page.Search, reset = true)
        Command.Folder -> importFolder()
        Command.Settings -> go(Page.Settings)
        Command.Lyrics -> {
            queue = false
            if (full) panel = if (panel == PlayerPanel.Lyrics) PlayerPanel.Artwork else PlayerPanel.Lyrics
            else lyricSide = !lyricSide
        }
        Command.Queue -> {
            lyricSide = false
            if (full) panel = if (panel == PlayerPanel.Queue) basePanel else PlayerPanel.Queue
            else queue = !queue
        }
        Command.Mini -> mini = !mini
        Command.Flow -> {
            if (compactWindow) return notify("扩大窗口后可使用封面流")
            if (!route.canFlow() || full) return notify("当前页面没有封面流")
            flowDefault = !(route.flowOverride ?: flowDefault)
            route.flowOverride = null
            route.flowBack = false
        }
        Command.Full -> { queue = false; lyricSide = false; panel = basePanel; full = !full }
        Command.Overlay -> overlay = !overlay
        Command.Close -> full = false
    }
}

@Composable
internal fun Session.KeySettings() {
    val focused = LocalWindowInfo.current.isWindowFocused
    val blocked = commands.menu.open || ModalGate.active
    LaunchedEffect(focused, blocked) { if (!focused || blocked) binding = null }
    DisposableEffect(this) { onDispose { binding = null } }
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        // Clear a prior capture on press, before a shortcut button arms itself on release.
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            binding = null
        }
    }) {
        ShortcutRows()
    }
}

@Composable
private fun Session.ShortcutRows() {
    PreferenceFeed {
        item {
            Bar {
                Title("应用内快捷键", Modifier.weight(1f).padding(top=8.dp,bottom=16.dp), 27)
                Pill("恢复默认") {
                    binding = null
                    ask("恢复所有应用内快捷键？", "将替换所有自定义组合键。", "恢复默认") { commands.reset() }
                }
            }
            PreferenceNote("Esc 固定用于关闭当前层或返回。关闭播放页可以另设快捷键。")
            PreferenceNote("点击组合键后按下新快捷键，Esc 取消。按 Alt 或 F10 打开菜单，左右键切换菜单，上下键选择，Enter 执行。")
            Spacer(Modifier.height(12.dp))
        }
        items(Command.entries) { cmd ->
            DisposableEffect(cmd) { onDispose { if (binding == cmd) binding = null } }
            Row(Modifier.fillMaxWidth().height(46.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Line(cmd.title, Modifier.weight(1f))
                if (commands.keys[cmd] != cmd.shortcut) Pill("重置") {
                    binding = null
                    if (!commands.reset(cmd)) notify("默认组合键已被其他命令使用")
                }
                Pill(if (binding == cmd) "按下快捷键…" else commands.label(cmd), strong = binding == cmd) {
                    binding = cmd
                }
            }
            if (cmd != Command.entries.last()) HorizontalDivider(color = colors.outlineVariant.copy(.65f))
        }
    }
}

internal val sessions = mutableStateMapOf<java.awt.Window, Session>()

internal fun sleepLabel(minutes: Int) = when (minutes) { -1 -> "当前歌曲结束"; 0 -> "关闭定时"; else -> "$minutes 分钟" }

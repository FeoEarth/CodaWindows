// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.unit.dp
import java.util.prefs.Preferences

internal enum class LyricMode(val command: Command) {
    Desktop(Command.Overlay), Sidebar(Command.Lyrics)
}

// Only the desktop window reopens on startup. A sidebar is transient, like
// the queue, but the next click should still open the user's chosen view.
internal class LyricDisplay(private val prefs: Preferences, private val beforeChange: () -> Unit = {}) {
    var visible by mutableStateOf(prefs.getBoolean("ui.overlay", false))
        private set
    var mode by mutableStateOf(
        if (!visible && prefs.getBoolean("ui.lyricsInSidebar", false)) LyricMode.Sidebar else LyricMode.Desktop
    )
        private set
    val active get() = mode.takeIf { visible }

    fun set(target: LyricMode, show: Boolean) {
        // Closing a page, or a late window close event, must not dismiss the
        // other view or change which one the user wants next.
        val alreadyShown = active == target
        if (alreadyShown == show) return
        beforeChange()
        val wasDesktop = active == LyricMode.Desktop
        mode = target
        visible = show
        val desktop = active == LyricMode.Desktop
        if (wasDesktop != desktop) prefs.putBoolean("ui.overlay", desktop)
        val sidebar = mode == LyricMode.Sidebar
        if (prefs.getBoolean("ui.lyricsInSidebar", false) != sidebar) prefs.putBoolean("ui.lyricsInSidebar", sidebar)
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun Session.LyricButton(itemId: String?, hit: Int) {
    val enabled = itemId != null || overlay
    // The desktop overlay survives a queue change. The chooser and its
    // keyboard focus belong to the queue item that opened it.
    var open by remember(itemId, enabled, full) { mutableStateOf(false) }
    val command = lyricDisplay.mode.command
    val action = if (lyricDisplay.visible) "关闭" else "显示"
    val label = "$action${command.title}  ${commands.label(command)} · 右键选择显示方式"
    val menu = if (!enabled) Modifier else Modifier.onPointerEvent(PointerEventType.Press) { event ->
        if (event.buttons.isSecondaryPressed) {
            open = true
            event.changes.forEach { it.consume() }
        }
    }.onPreviewKeyEvent {
        val context = it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed
        if (context && it.type == KeyEventType.KeyDown) open = true
        context
    }
    Box(menu) {
        Glyph(R.Subtitles, label, lyricDisplay.visible, enabled, 18, hit) { runCommand(command) }
        if (open) CodaPopover(200.dp, { open = false }, radius = 16.dp) {
            val first = remember { FocusRequester() }
            LaunchedEffect(first) { first.requestFocus() }
            Column(Modifier.padding(vertical = 6.dp).focusRequester(first).focusGroup()) {
                LyricDisplayOptions(focusOnHover = true) { open = false }
            }
        }
    }
}

@Composable
internal fun Session.LyricDisplayOptions(focusOnHover: Boolean = false, dismiss: () -> Unit) {
    val active = lyricDisplay.active
    fun select(target: LyricMode?) {
        dismiss()
        if (full || target == lyricDisplay.active) return
        (target ?: lyricDisplay.active)?.let { runCommand(it.command) }
    }
    Menu("桌面歌词 · 置顶", R.Subtitles, checked = active == LyricMode.Desktop,
        focusOnHover = focusOnHover) { select(LyricMode.Desktop) }
    Menu("歌词侧栏 · 窗口内", Mirror.ViewSidebar, enabled = currentSong != null,
        checked = active == LyricMode.Sidebar, focusOnHover = focusOnHover) { select(LyricMode.Sidebar) }
    if (active == LyricMode.Desktop && !lyricLock) {
        Menu("键盘操作工具栏", R.Keyboard, focusOnHover = focusOnHover) {
            dismiss()
            lyricToolFocus = true
        }
    }
    Menu("关闭歌词", R.SubtitlesOff, checked = active == null, focusOnHover = focusOnHover) { select(null) }
}

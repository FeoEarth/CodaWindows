// SPDX-License-Identifier: AGPL-3.0-or-later
// Windows access keys for the Coda 0.1.7 CodaApp.swift command groups.
package coda.ui

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.*
import coda.core.Playback
import java.awt.event.KeyEvent as VK

internal enum class MenuGroup(val title: String, val key: Int) {
    File("文件", VK.VK_F), View("显示", VK.VK_V), Playback("播放", VK.VK_P), Help("帮助", VK.VK_H);
    companion object {
        fun forKey(code: Int) = entries.find { it.key == code }
    }
}

internal class MenuAction(
    val title: String,
    val keys: String = "",
    val enabled: Boolean = true,
    val separate: Boolean = false,
    val timer: Boolean = false,
    val run: () -> Unit = {}
)

/** The window owns key dispatch. The focused editor or song row stays focused during menu tracking. */
internal class ApplicationMenu {
    var group by mutableStateOf<MenuGroup?>(null)
        private set
    val open get() = group != null
    var timer by mutableStateOf(false)
        private set
    var index by mutableIntStateOf(-1)
        private set
    var keyboard by mutableStateOf(false)
        private set
    var altPressed by mutableStateOf(false)
        private set
    private var parentIndex = -1

    fun show(target: MenuGroup?) {
        group = target
        timer = false
        index = -1
        parentIndex = -1
        altPressed = false
        keyboard = false
    }

    fun close() = show(null)
    fun pointerPressed() { altPressed = false }

    fun hover(i: Int) {
        keyboard = false
        index = i
    }

    fun leaveTimer() {
        index = parentIndex
        timer = false
        keyboard = true
    }

    fun choose(i: Int, item: MenuAction) {
        if (!item.enabled) return
        if (item.timer) {
            parentIndex = i
            index = -1
            timer = true
        } else {
            close()
            item.run()
        }
    }

    fun handle(code: Int, down: Boolean, alt: Boolean, shift: Boolean, ctrl: Boolean,
               rows: () -> List<MenuAction>): Boolean {
        // A lone Alt is activated on release. Never claim the OS window controls or AltGr.
        if (code == VK.VK_ALT && !ctrl && !shift) {
            if (down) altPressed = true
            else if (altPressed) show(if (open) null else MenuGroup.File)
            return true
        }
        // AWT sends a separate KEY_TYPED with VK_UNDEFINED after Alt+letter.
        // The search editor can retain focus beneath the menu.
        if (!down) return open && code == VK.VK_UNDEFINED
        altPressed = false
        if (alt && code in listOf(VK.VK_F4, VK.VK_SPACE, VK.VK_TAB)) {
            close()
            return false
        }
        if (!alt && !ctrl && !shift && code == VK.VK_F10) {
            show(if (open) null else MenuGroup.File)
            return true
        }
        val direct = MenuGroup.forKey(code)
        if (direct != null && !ctrl && !shift && (alt || open)) {
            show(direct)
            return true
        }
        val current = group ?: return false
        fun cycle(step: Int) = show(MenuGroup.entries[(current.ordinal + step).mod(MenuGroup.entries.size)])
        fun move(step: Int, edge: Boolean = false) {
            val list = rows()
            if (list.isEmpty()) return
            var next = if (!edge && index in list.indices) index else if (step > 0) -1 else 0
            repeat(list.size) {
                next = (next + step).mod(list.size)
                if (list[next].enabled) {
                    index = next
                    keyboard = true
                    return
                }
            }
        }
        when (code) {
            VK.VK_ESCAPE -> if (timer) leaveTimer() else close()
            VK.VK_TAB -> cycle(if (shift) -1 else 1)
            VK.VK_LEFT -> if (timer) leaveTimer() else cycle(-1)
            VK.VK_RIGHT -> {
                val row = rows().getOrNull(index)
                if (row?.timer == true) choose(index, row) else cycle(1)
            }
            VK.VK_DOWN -> move(1)
            VK.VK_UP -> move(-1)
            VK.VK_HOME -> move(1, edge = true)
            VK.VK_END -> move(-1, edge = true)
            VK.VK_ENTER, VK.VK_SPACE -> {
                if (index < 0) move(1)
                else rows().getOrNull(index)?.let { choose(index, it) }
            }
        }
        return true
    }
}

internal fun Session.openMainMenu() {
    if (terms && onboarded && prompt == null && !ModalGate.active) commands.menu.show(MenuGroup.File)
}

internal fun Session.menuKey(event: KeyEvent): Boolean {
    if (binding != null || prompt != null || localEditor != null || ModalGate.active) {
        commands.menu.close()
        return false
    }
    return commands.menu.handle(event.key.nativeKeyCode, event.type == KeyEventType.KeyDown,
        event.isAltPressed, event.isShiftPressed, event.isCtrlPressed || event.isMetaPressed) { menuActions() }
}

internal fun Playback.sleepMenuTitle() = when {
    sleepAtEnd -> "睡眠定时（本曲结束）"
    sleepUntilMs != null -> "睡眠定时（%tR 停止）".format(sleepUntilMs)
    else -> "睡眠定时"
}

internal fun Playback.sleepMenuRows(schedule: (Int) -> Unit): List<MenuAction> {
    val hasSong = song != null
    val active = sleepAtEnd || sleepUntilMs != null
    return listOf(-1, 10, 15, 20, 30, 45, 60, 90, 120, 0).map { n ->
        MenuAction(sleepLabel(n), enabled = if (n == 0) active else hasSong, separate = n == 0) { schedule(n) }
    }
}

internal fun Session.menuActions(liked: Boolean = false): List<MenuAction> {
    val group = commands.menu.group ?: return emptyList()
    val state = player.state.value
    val hasSong = state.song != null
    val radio = !state.radioSource.isNullOrBlank()
    fun cmd(action: Command, label: String = action.title, separate: Boolean = false) =
        MenuAction(label, commands.label(action), action.available(hasSong, radio) &&
            (!directOutput || action != Command.Up && action != Command.Down) &&
            (action != Command.Flow || !compactWindow && route.canFlow() && !full), separate) { runCommand(action) }
    if (commands.menu.timer) return state.sleepMenuRows(player::sleep)
    return buildList {
        when (group) {
            MenuGroup.File -> {
                add(MenuAction("导入文件…") { importFiles() })
                add(cmd(Command.Folder, "导入文件夹…"))
                add(MenuAction("新建歌单…") { create() })
                add(cmd(Command.Settings, "设置…", separate = true))
                add(MenuAction("退出 Coda") { app.quit() })
            }
            MenuGroup.View -> {
                add(MenuAction("返回", "Alt + ←", enabled = nav.canPop || queue || lyricSide || full ||
                    visibleSelection || showingFlow && route.flowBack) { back() })
                add(MenuAction("推荐") { selectRoot(Page.Home) })
                add(cmd(Command.Search, "探索"))
                add(MenuAction("音乐库") { selectRoot(Page.Library, reset = true) })
                for (page in listOf(Page.Cloud, Page.History, Page.Downloads, Page.Collections, Page.Likes, Page.Pending))
                    add(MenuAction(page.label, separate = page == Page.Cloud) { shortcut(page) })
                for (page in listOf(Page.Reports, Page.Account, Page.Plugins, Page.Transfer, Page.Sync))
                    add(MenuAction(page.label, separate = page == Page.Reports) { go(page) })
                add(cmd(Command.Flow, if ((route.flowOverride ?: flowDefault) && route.canFlow()) "切换为一般样式" else "切换为封面流", true))
                add(cmd(Command.Full, if (full) "退出播放页" else "播放页"))
                add(cmd(Command.Mini, if (mini) "关闭迷你播放器" else "迷你播放器"))
                add(cmd(Command.Overlay, if (overlay) "关闭桌面歌词" else "桌面歌词"))
            }
            MenuGroup.Playback -> {
                add(cmd(Command.Toggle, if (state.playing) "暂停" else "播放"))
                add(cmd(Command.Next))
                add(cmd(Command.Previous))
                add(cmd(Command.Order, separate = true))
                add(cmd(Command.RepeatMode))
                add(MenuAction(state.sleepMenuTitle(), enabled = hasSong || state.sleepAtEnd || state.sleepUntilMs != null,
                    separate = true, timer = true))
                add(cmd(Command.Heart, if (liked) "取消喜欢" else "喜欢", true))
                add(cmd(Command.Up))
                add(cmd(Command.Down))
                val lyrics = if (full) "播放页歌词" else Command.Lyrics.title
                val showingLyrics = if (full) panel == PlayerPanel.Lyrics else lyricSide
                add(cmd(Command.Lyrics, if (showingLyrics) "关闭$lyrics" else lyrics))
                add(cmd(Command.Queue))
                add(MenuAction("播放设备", separate = true) { go(Page.Devices) })
            }
            MenuGroup.Help -> {
                add(MenuAction("快捷键") { go(Page.Shortcuts) })
                add(MenuAction("运行日志") { go(Page.Logs) })
                add(MenuAction("关于与检查更新", separate = true) { go(Page.Update) })
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*

internal fun Session.setAnnotation(value: String) {
    phonetic = value == "romaji"
    furigana = value == "furigana"
    prefs.putBoolean("ui.phonetic",phonetic)
    prefs.putBoolean("ui.furigana",furigana)
}

internal fun Session.refreshLyricPreferences() {
    translation = prefs.getBoolean("showLyricsTranslation", true)
    phonetic = prefs.getBoolean("ui.phonetic", false)
    furigana = prefs.getBoolean("ui.furigana", false)
}

@Composable
internal fun Session.LyricSettings() = SettingsPage {
    settingGroup("播放页") {
        Toggle("显示翻译", translation, onChange = ::setTranslation)
        Bar {
            Line("歌词注释",Modifier.weight(1f))
            val choices = mapOf("off" to "关闭","romaji" to "罗马音","furigana" to "日语汉字读音")
            Choices(when { furigana -> "日语汉字读音"; phonetic -> "罗马音"; else -> "关闭" },
                choices.map { (key,title) -> title to { setAnnotation(key) } })
        }
        Bar {
            Line("歌词字体", Modifier.weight(1f))
            val fonts = availableLyricFonts()
            var open by remember { mutableStateOf(false) }
            Pill(lyricFont.ifEmpty { "系统默认" }, R.UnfoldMore, enabled = fonts != null) { open = true }
            if (open && fonts != null) LyricFontPicker(fonts) { open = false }
        }
        Toggle("逐字高亮", karaoke) { karaoke = it; prefs.putBoolean("ui.karaoke", it) }
        SettingSlider("歌词字号", lyricSize, 16..42, "") { lyricSize = it; prefs.putInt("ui.lyricSize", it) }
        PreferenceLink(Page.LyricSources, R.Language)
        PreferenceNote("点击歌词可跳转播放。歌词不同步时，可在「时间校正」中调整。")
    }
    settingGroup("桌面歌词") {
        Toggle("显示桌面歌词", overlay) { overlay = it }
        Toggle("锁定桌面歌词位置", lyricLock) { lockLyrics(it) }
        Toggle("水平居中", lyricCenter, onChange = ::centerLyrics)
        Toggle("双行歌词", lyricDouble) { lyricDouble = it; prefs.putBoolean("ui.lyricDouble", it) }
        SettingSlider("桌面歌词字号", overlaySize, 14..64, "", ::changeOverlaySize)
        SettingSlider("背景不透明度", lyricOpacity, 0..100, "%") { lyricOpacity = it; prefs.putInt("ui.lyricOpacity", it) }
        PreferenceNote("空间不足时歌词会自动缩小。解锁后可拖动边角放大窗口，悬停显示工具栏。")
        if (overlay && !lyricLock) Pill("键盘操作工具栏", R.Keyboard) { lyricToolFocus = true }
    }
}

// Save the original family name so aliases and locale changes don't invalidate a selection.
private val fontLabels = lazy {
    val locale = java.util.Locale.SIMPLIFIED_CHINESE
    runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().allFonts.associate {
            it.getFamily(java.util.Locale.ENGLISH) to it.getFamily(locale)
        }.filter { (name, label) -> label != name }
    }.getOrDefault(emptyMap())
}

@Composable
private fun Session.LyricFontPicker(fonts: List<String>, dismiss: () -> Unit) {
    var search by remember { mutableStateOf("") }
    val labels by produceState<Map<String, String>>(emptyMap()) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fontLabels.value }
    }
    fun label(name: String) = labels[name]?.let { "$it · $name" } ?: name.ifEmpty { "系统默认" }
    val matches = remember(fonts, search, labels) {
        (listOf("") + fonts).filter { label(it).contains(search.trim(), ignoreCase = true) }
    }
    fun select(name: String) {
        lyricFont = name
        prefs.put("ui.lyricFont", name)
        dismiss()
    }
    CodaSheet(dismiss, 420.dp, 480.dp) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Title("歌词字体", Modifier.weight(1f), 17)
            PanelClose(dismiss)
        }
        CodaInput(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), "搜索字体",
            search = true, focusKey = 0, onSubmit = { matches.singleOrNull()?.let(::select) })
        val list = rememberLazyListState()
        LaunchedEffect(search) {
            list.scrollToItem(if (search.isEmpty()) matches.indexOf(lyricFont).coerceAtLeast(0) else 0)
        }
        Box(Modifier.fillMaxWidth().weight(1f).padding(12.dp)) {
            if (matches.isEmpty()) Caption("没有匹配的字体", Modifier.padding(8.dp))
            LazyColumn(Modifier.fillMaxSize().padding(end = 10.dp), list) {
                items(matches) { name ->
                    Menu(label(name), checked = name == lyricFont) { select(name) }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(androidx.compose.ui.Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

private fun Session.centerLyrics(enabled: Boolean) {
    lyricCenter = enabled
    prefs.putBoolean("ui.lyricCenter", enabled)
}

@Composable
internal fun Session.AppearanceSettings() = SettingsPage {
    settingGroup("外观") {
        val themes = listOf("跟随系统", "浅色", "深色")
        Bar {
            Line("主题", Modifier.weight(1f))
            Segments(themes,theme.coerceIn(0,2)) { theme = it; prefs.putInt("ui.theme", it) }
        }
    }
    settingGroup("界面与字体") {
        SettingSlider("界面缩放", displayScale.zoom, DisplayScale.zoomRange, "%") {
            changeDisplayScale(displayScale.copy(zoom = it))
        }
        SettingSlider("字体大小", displayScale.font, DisplayScale.fontRange, "%") {
            changeDisplayScale(displayScale.copy(font = it))
        }
        val applied = LocalDisplayScale.current
        Bar {
            val note = if (applied.zoom < displayScale.zoom)
                "窗口较小，当前按 ${applied.zoom}% 显示。放大窗口后会自动恢复所选比例。"
            else "界面缩放同时调整文字和控件。字体大小只调整文字。"
            PreferenceNote(note, Modifier.weight(1f))
            Pill("恢复默认大小", enabled = displayScale != DisplayScale()) { changeDisplayScale(DisplayScale()) }
        }
    }
    settingGroup("播放器与性能") { PlayerGraphics() }
    settingGroup("桌面歌词") {
        Toggle("显示桌面歌词", overlay) { overlay = it }
        PreferenceNote("在屏幕上悬浮显示当前歌词，解锁后可拖动调整位置。")
        PreferenceLink(Page.Lyrics, R.Lyrics, "位置、字号与双行显示")
    }
}

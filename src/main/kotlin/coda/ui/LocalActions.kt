// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.core.Song
import coda.library.LibraryDetails
import java.nio.file.Path

internal val Song.pendingLocal get() = sourceId == "local" && path == null

internal class PlayableRows(val songs: List<Song>, val start: Int)

// A restored backup can contain local references without files. A scan may
// already have linked an older selection. Consult the current catalog only
// for such rows. Explicit clicks must never start a different recording.
internal fun LibraryDetails.playableRows(rows: List<Song>, index: Int? = null): PlayableRows {
    if (index != null && index !in rows.indices) return PlayableRows(emptyList(), 0)
    var start = index ?: 0
    var ready: ArrayList<Song>? = null
    for ((i, song) in rows.withIndex()) {
        if (song.pendingLocal && localPath(song) == null) {
            if (i == index) return PlayableRows(emptyList(), 0)
            if (index != null && i < index) start--
            if (ready == null) {
                ready = ArrayList(rows.size - 1)
                if (i > 0) ready.addAll(rows.subList(0, i))
            }
        } else ready?.add(song)
    }
    return PlayableRows(ready ?: rows, start)
}

private fun Session.readyRows(rows: List<Song>, index: Int? = null): PlayableRows {
    val result = library.snapshots.value.playableRows(rows, index)
    val skipped = rows.size - result.songs.size
    if (skipped > 0) {
        notify(if (result.songs.isEmpty()) "请先匹配本地文件，播放队列未改变" else "已跳过 $skipped 首待匹配的本地歌曲")
    }
    return result
}

internal fun Session.playFromRoute(
    songs: List<Song>, index: Int? = null, radio: Boolean = route.member == "getPersonalFm",
): List<Song> {
    val rows = readyRows(songs, index)
    if (rows.songs.isNotEmpty()) {
        if (route.page == Page.Search) rememberSearch(route.keyword)
        cancelEntryPlayback()
        if (radio) player.radio(rows.songs, rows.start) else player.play(rows.songs, rows.start)
    }
    return rows.songs
}

internal fun Session.enqueueFromRoute(songs: List<Song>, next: Boolean = false, announce: Boolean = false): List<Song> {
    val ready = readyRows(songs).songs
    if (ready.isNotEmpty()) {
        player.enqueue(ready, next)
        if (announce && ready.size == songs.size) notify("已加入播放队列")
    }
    return ready
}

internal fun Session.matchLocalFile(song: Song) {
    choose("选择对应的本地音频", extensions = coda.library.audioExtensions.toList()) { paths ->
        val file = paths.first()
        ask("匹配本地文件？", "将「${song.title}」在收藏、历史和歌单中的记录关联到以下文件。重复项将合并。\n$file", "匹配") {
            work("已匹配本地歌曲") { library.linkLocal(song, file) }
        }
    }
}

internal fun Session.editLocal(song: Song) { localEditor = song }

internal fun Session.hideLocal(song: Song) {
    work("原文件已保留。可在「本地音乐与备份」恢复隐藏歌曲") { library.hidden(song, true) }
}

@Composable
internal fun Session.LocalEditor() {
    val song = localEditor ?: return
    var title by remember(song) { mutableStateOf(song.title) }
    var artist by remember(song) { mutableStateOf(song.artist) }
    var album by remember(song) { mutableStateOf(song.album) }
    var art by remember(song) { mutableStateOf<Path?>(null) }
    fun finish(reset: Boolean) {
        work(if (reset) "已恢复文件标签与内嵌封面" else "已更新本地资料") {
            library.updateLocal(song, title, artist, album, art, reset)
            if (localEditor == song) localEditor = null
        }
    }
    CodaDialog("编辑本地音乐资料",{ localEditor = null },"保存",{ finish(false) },
        enabled = title.isNotBlank() && busy == 0,
        secondary = { Pill("恢复文件资料",enabled = busy == 0) {
            ask("恢复文件资料？", "将用原文件的标签和封面替换本地修改。", "恢复", destructive = true) { finish(true) }
        } }) {
        Caption("修改只保存在资料库中，不写入原文件。")
        listOf("歌名" to title,"歌手" to artist,"专辑" to album).forEachIndexed { i,(label,value) ->
            Bar {
                Line(label)
                CodaInput(value,{ next ->
                    when (i) {
                        0 -> title = next.take(200)
                        1 -> artist = next.take(500)
                        else -> album = next.take(500)
                    }
                },Modifier.weight(1f),hint = label, onSubmit = { if (title.isNotBlank() && busy == 0) finish(false) })
            }
        }
        Bar {
            Cover(art?.let { song.copy(cover = it.toString()) } ?: song, Modifier.size(48.dp), thumbnail = 48.dp)
            Pill("选择自定封面") {
                choose("选择封面", extensions = listOf("png","jpeg","jpg")) { art = Path.of(it.first()) }
            }
            Caption(art?.fileName?.toString() ?: "保留当前封面",Modifier.weight(1f))
        }
    }
}

@Composable
internal fun Session.HiddenTracks() {
    val state by library.snapshots.collectAsState()
    val hidden = remember(state.entries) { state.entries.filter { it.hidden } }
    val missing = remember(state.entries) { state.entries.count { it.missing } }
    if (missing > 0) {
        var show by remember { mutableStateOf(false) }
        Pill("查看不可用文件 · $missing 首") { show = true }
        if (show) ScanIssues(null) { show = false }
    }
    if (hidden.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    Pill("已隐藏  ${hidden.size} 首") { expanded = !expanded }
    if (expanded) {
        var query by rememberSaveable { mutableStateOf("") }
        Field(query,"搜索隐藏的歌曲",Modifier.fillMaxWidth()) { query = it }
        val matches = remember(hidden, query) {
            hidden.filter { it.song.title.contains(query, true) || it.song.artist.contains(query, true) }
        }
        if (matches.size > 1) Pill("恢复全部匹配项 · ${matches.size} 首", enabled = busy == 0) {
            val keys = matches.mapTo(hashSetOf()) { it.song.key }
            ask("恢复 ${keys.size} 首隐藏歌曲？", "仅取消这些歌曲的隐藏状态。缺失文件仍需单独找回。", "恢复") {
                work("已恢复 ${keys.size} 首歌曲") { library.setHidden(keys, false) }
            }
        }
        LocalRows(matches, query) { row ->
            Bar {
                Line(row.song.title + "    " + row.song.artist, Modifier.weight(1f))
                Pill("恢复") { work { library.hidden(row.song, false) } }
            }
        }
    }
}

@Composable
internal fun <T> LocalRows(rows: List<T>, query: String = "", render: @Composable (T) -> Unit) {
    var page by rememberSaveable(query) { mutableIntStateOf(0) }
    val current = page.coerceAtMost((rows.size - 1).coerceAtLeast(0) / 20)
    rows.subList(current * 20, minOf(rows.size, current * 20 + 20)).forEach { render(it) }
    if (rows.size > 20) Bar {
        Pill("上一页", enabled = current > 0) { page = current - 1 }
        Caption("${current + 1} / ${(rows.size + 19) / 20}")
        Pill("下一页", enabled = (current + 1) * 20 < rows.size) { page = current + 1 }
    }
}

@Composable
internal fun Session.SyncDomains() {
    val state by library.snapshots.collectAsState()
    val profiles by library.deviceProfiles.collectAsState()
    for ((key, label) in listOf("preferences" to "音质与歌词偏好", "library" to "收藏与本地歌单（Windows 之间）",
        "listening" to "听歌记录", "playback" to "播放接力", "profiles" to "账户提示（来源和昵称，不含凭据）")) {
        Toggle(label, key !in state.disabled) { enabled ->
            if (key == "profiles" && enabled) {
                ask("共享账户昵称？", "昵称和来源将以明文存入下次同步的目录。仅供识别，不会登录其他设备。", "允许") {
                    work { library.syncDomain(key, true) }
                }
            } else work { library.syncDomain(key, enabled) }
        }
    }
    Toggle("插件安装包（接收时逐个审查）", "packages" !in state.disabled) { enabled ->
        if (enabled) ask("分享插件文件？", "插件代码、来源和开关状态会写入所选目录。确认安装包内没有私人信息后再开启。", "允许") {
            work { library.syncDomain("packages", true) }
        } else work { library.syncDomain("packages", false) }
    }
    val packages by library.sharedPlugins.collectAsState()
    if (packages.isNotEmpty()) {
        Title("其他设备的插件", size = 15)
        packages.forEach { plugin ->
            Bar {
                Caption("${plugin.id}   ${plugin.version.take(32)}", Modifier.weight(1f))
                Pill("审查安装包") { work { library.reviewPlugin(plugin) } }
            }
        }
    }
    Caption("关闭后将停止交换该项，已发布的文件仍保留。")
    if (profiles.isNotEmpty()) {
        Title("其他设备的账户提示", size = 15)
        profiles.forEach { Caption(it) }
    }
}

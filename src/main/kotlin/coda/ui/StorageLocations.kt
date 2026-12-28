// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.library.StorageArea
import coda.library.StorageLocation
import coda.library.StorageSnapshot
import coda.library.defaultDownloadFolder
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val cacheAreas = setOf(StorageArea.Media, StorageArea.Lyrics, StorageArea.Covers)
private val areaNames = mapOf(
    StorageArea.Media to "播放缓存",
    StorageArea.Lyrics to "歌词缓存",
    StorageArea.Covers to "封面缓存",
    StorageArea.Offline to "离线音乐和下载暂存",
)

@Composable
internal fun Session.StorageLocations(snapshot: StorageSnapshot?, enabled: Boolean, refresh: () -> Unit) {
    val editable = enabled && snapshot != null && !snapshot.invalidPaths
    fun save(areas: Set<StorageArea>, parent: String?) {
        work("已保存存储位置") {
            app.storageLocation(areas,parent)
            refresh()
        }
    }
    fun select(areas: Set<StorageArea>) {
        val name = areas.singleOrNull()?.let { areaNames.getValue(it) } ?: "全部缓存"
        choose("选择${name}的存放位置",directory = true) { save(areas,it.first()) }
    }
    Panel {
        Title("存储位置", size = 16)
        PreferenceNote("选择文件夹后，Coda 会在其中创建专用子目录。完全退出并重新打开后生效。已有文件不移动，原下载任务继续使用原位置。")
        if (snapshot?.invalidPaths == true) {
            Text("无法读取存储位置配置，已暂用默认目录。请保留原文件并检查数据盘和目录权限。", color = colors.error)
        }
        PreferenceActions {
            Pill("统一设置缓存位置", R.FolderOpen, enabled = editable) { select(cacheAreas) }
            if (snapshot?.locations?.any { (area,entry) -> area in cacheAreas && entry.preferred != entry.default } == true)
                Pill("恢复缓存默认位置", enabled = editable) { save(cacheAreas,null) }
        }
        if (snapshot?.locations?.values?.any { it.pending } == true) ExitToApply()
        for ((area,name) in areaNames) {
            val location = snapshot?.locations?.get(area) ?: continue
            HorizontalDivider(color = colors.outlineVariant)
            LocationRow(name,location,editable, change = { select(setOf(area)) }, restore = { save(setOf(area),null) }) {
                work("已撤销位置更改") {
                    app.undoStorageLocation(area)
                    refresh()
                }
            }
        }
        PreferenceNote("手选歌词、自定义封面、离线封面和账号资料保留在本机数据目录。请使用可信磁盘，避免选择共享或自动同步的文件夹。")
        HorizontalDivider(color = colors.outlineVariant)
        ExportLocation(enabled)
    }
}

@Composable
private fun Session.LocationRow(
    name: String, location: StorageLocation, enabled: Boolean, change: () -> Unit, restore: () -> Unit, undo: () -> Unit,
) {
    val custom = location.path != location.default
    Bar {
        Line(name, Modifier.weight(1f))
        if (location.pending) Caption("重启后生效")
        else if (!custom && !location.fallback) Caption("默认位置")
        Pill("更改", enabled = enabled, onClick = change)
    }
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            PreferenceNote(location.path.toString())
            if (location.pending) PreferenceNote("下次启动  ·  ${location.preferred}")
            if (location.fallback) Text("首选目录不可用，本次暂用默认位置。连接原磁盘后重新启动可恢复。\n${location.preferred}",
                color = colors.error, style = MaterialTheme.typography.bodySmall)
        }
    }
    PreferenceActions {
        OpenDirectory(location.path.toString())
        location.available?.let { Caption("当前生效磁盘可用 ${storageSize(it)}") }
        if (location.pending) Pill("撤销更改",enabled = enabled, onClick = undo)
        if (location.preferred != location.default && (!location.pending || custom))
            Pill("恢复默认",enabled = enabled, onClick = restore)
    }
}

@Composable
internal fun Session.ExitToApply() {
    Pill("完全退出 Coda", R.PowerSettingsNew, enabled = busy == 0) {
        ask("完全退出 Coda？", "播放和运行中的任务会停止。下次打开时应用更改。", "退出") { app.quit() }
    }
}

@Composable
internal fun Session.OpenDirectory(path: String) {
    Pill("打开目录", R.FolderOpen) {
        work {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val folder = java.io.File(path)
                check(folder.isDirectory) { "目录尚未创建或当前不可用" }
                java.awt.Desktop.getDesktop().open(folder)
            }
        }
    }
}

@Composable
private fun Session.ExportLocation(enabled: Boolean) {
    val directory = remember(library) { library.state.map { it.downloadDir }.distinctUntilChanged() }
    val path by directory.collectAsState(library.state.value.downloadDir)
    val default = remember { defaultDownloadFolder().toString() }
    fun save(value: String) = work("已更改后续任务的下载位置") { library.downloadDir(value) }
    Bar {
        Line("下载位置", Modifier.weight(1f))
        if (path.isNotBlank() && path != default) Pill("恢复默认", enabled = enabled) { save(default) }
        Pill("更改",enabled = enabled) { choose("下载位置",directory = true) { save(it.first()) } }
    }
    SelectionContainer { PreferenceNote(path.ifBlank { default }) }
    OpenDirectory(path.ifBlank { default })
    PreferenceNote("仅用于允许导出的歌曲，立即对新任务生效。仅限本机播放的音乐仍保存在离线目录。")
}

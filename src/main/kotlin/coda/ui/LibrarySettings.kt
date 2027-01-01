// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import androidx.compose.material3.Text
import coda.cloud.DriveState
import coda.core.BackupSource
import coda.library.AccountReview

@Composable
internal fun Session.SyncSettings(syncDir: String) {
    // An explicit account review belongs to this destination, never to a recycled row.
    val drive = if (syncDir == ":icloud:") app.drive.state.collectAsState().value else null
    val destination = library.accountDestination()
    val review = remember(syncDir, destination, selection) { mutableStateOf<AccountReview?>(null) }
    SettingsPage {
        settingGroup("同步位置") {
            PreferenceLink(Page.iCloud, R.Cloud, when (drive) {
                DriveState.SAVED -> "需恢复会话"
                DriveState.ACTIVE -> "已连接"
                DriveState.SIGNED_OUT -> "请登录"
                DriveState.CODE -> "待验证"
                null -> ""
            })
            Text("选择受信任的共享文件夹。手动同步会按下方设置读写偏好、公开曲目的歌单、喜欢和播放历史。")
            PreferenceNote("与 iPhone 同步时，两端选择同一 Coda 目录，按需开启插件订阅或安装包同步。接收插件后请审查安装。")
            if (syncDir.isNotBlank() && syncDir != ":icloud:") PreferenceNote(syncDir)
            PreferenceActions {
                Pill("选择并同步", R.FolderOpen, true) {
                    choose("选择共享文件夹", directory = true) { paths ->
                        ask("开始同步？", paths.first(), "同步") { runSync(paths.first()) }
                    }
                }
                if (syncDir.isNotBlank()) {
                    when (drive) {
                        DriveState.SAVED -> Pill("恢复 iCloud 会话", R.Sync, enabled = busy == 0) { work { app.drive.restore() } }
                        DriveState.SIGNED_OUT, DriveState.CODE -> Pill("继续登录 iCloud") { go(Page.iCloud) }
                        else -> Pill("立即同步", R.Sync, enabled = busy == 0) { runSync(syncDir) }
                    }
                    Pill("断开同步目录") { work { library.sync("") } }
                }
            }
        }
        settingGroup("同步内容") {
            Pref("syncSubscriptions", "同步插件订阅地址", false)
            PreferenceNote("仅限公开 HTTPS 订阅，也会同步其他设备的移除操作。")
            SyncDomains()
        }
        settingGroup("手动传递登录状态") {
            if (drive == null || drive == DriveState.ACTIVE) AccountSync(syncDir, destination, review)
            else PreferenceNote("请先恢复或登录 iCloud 会话。")
        }
        settingGroup("接力播放") {
            PreferenceNote("iPhone 的在线歌单由同一平台账号提供。原版 iPhone 接力要求两端登录同一网易云账号。仅支持公开曲目，不传本地文件。")
            val enabled = "playback" !in library.snapshots.collectAsState().value.disabled
            val playlists = library.state.collectAsState().value.playlists
            if (syncDir.isNotBlank() && enabled && playlists.isNotEmpty() && (drive == null || drive == DriveState.ACTIVE)) {
                Choices("发送歌单到 iPhone", playlists.map { list ->
                    list.name to {
                        ask("发送「${list.name}」的 ${list.songs.size} 首歌曲？",
                            "将在共享目录中替换本机接力队列，不影响当前播放。请在下次同步前，用 iPhone 同步并接力播放。", "发送") {
                            work("已发送，请在 iPhone 上同步并接力") { library.sharePlaylist(list, destination) }
                        }
                    }
                })
            }
            val devices = handoffDevices()
            if (devices.isEmpty()) Caption("暂无可接力设备")
            devices.forEach { (id, label) ->
                HandoffRow(id, label)
                Pill("将此队列存为歌单", enabled = busy == 0) {
                    work { create(library.receive(id).queue.map { it.song }) }
                }
            }
        }
    }
}

private fun Session.runSync(path: String) {
    work {
        library.sync(path)
        refreshLyricPreferences()
        notify(library.state.value.error ?: "已同步")
    }
}

@Composable
internal fun Session.LocalSettings(folders: List<String>) = SettingsPage {
    settingGroup("本地音乐") {
        HiddenTracks()
        PreferenceLink(Page.Storage, R.Storage, "管理缓存")
        PreferenceNote("监视文件夹 · ${folders.size} 个")
        PreferenceActions {
            Pill("添加文件夹", R.FolderOpen) { importFolder() }
            Pill("重新扫描", R.Refresh, enabled = busy == 0) { scan() }
        }
        LocalRows(folders) { path ->
            Bar {
                PreferenceNote(path, Modifier.weight(1f))
                Glyph(R.RemoveCircleOutline, "移除文件夹") {
                    ask("停止扫描这个文件夹？", "只在这个文件夹里找到的歌曲将从音乐库移除。磁盘上的原文件会保留。\n$path",
                        "停止扫描", destructive = true) { work { library.removeFolder(path) } }
                }
            }
        }
    }
    settingGroup("备份与恢复") {
        PreferenceActions {
            Pill("导出备份") { choose("导出音乐库备份", save = "Coda.json") { work("已备份") { library.backup(it.first()) } } }
            Pill("恢复备份", enabled = busy == 0) {
                choose("选择音乐库备份", extensions = listOf("json")) { reviewBackup(BackupSource.File(it.first())) }
            }
            Pill("恢复上次副本", enabled = busy == 0) {
                reviewBackup(BackupSource.Previous)
            }
        }
    }
}

private fun Session.reviewBackup(source: BackupSource) {
    work {
        val preview = library.previewRestore(source)
        val message = with(preview) {
            buildString {
                appendLine("将替换当前收藏、播放历史和歌单。")
                appendLine("备份含收藏 ${favorites} 首、历史 ${history} 首、歌单 ${playlists} 个。")
                appendLine("本地歌曲已匹配 ${matched} 首，待匹配 ${unresolved} 首。")
                if (unresolved > 0) appendLine("待匹配条目会保留。可先取消并扫描音乐文件，或恢复后点击条目手动匹配。")
                append("恢复前自动保存当前副本，仅保留最近一次。")
            }
        }
        ask(if (source == BackupSource.Previous) "恢复上次副本？" else "从备份恢复音乐库？", message, "恢复", destructive = true) {
            val result = if (preview.unresolved == 0) "已恢复音乐库" else "已恢复，仍有 ${preview.unresolved} 首本地歌曲待匹配"
            work(result) { library.restore(source, preview) }
        }
    }
}

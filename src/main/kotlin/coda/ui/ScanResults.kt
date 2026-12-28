// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import coda.core.ScanReport
import coda.library.audioExtensions
import coda.plugins.pluginFile
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal data class DropBatch(
    val music: List<String>, val plugins: List<String>, val skipped: Int, val singleAudio: Boolean,
)

internal fun droppedFiles(uris: List<String>): DropBatch {
    val music = mutableListOf<String>()
    val plugins = mutableListOf<String>()
    var skipped = 0
    var single = false
    for (uri in uris.distinct()) {
        val file = runCatching { File(URI(uri)).toPath().toFile() }.getOrNull()
        when {
            file == null -> skipped++
            file.isDirectory -> music.add(file.absolutePath)
            pluginFile(file.path) -> plugins.add(file.absolutePath)
            file.extension.lowercase() in audioExtensions -> {
                music.add(file.absolutePath)
                single = uris.size == 1
            }
            else -> skipped++
        }
    }
    return DropBatch(music, plugins, skipped, single)
}

internal fun Session.canDrop() = prompt == null && !ModalGate.active && !commands.menu.open

internal fun Session.acceptDrop(batch: DropBatch) {
    if (batch.skipped > 0) notify("已忽略 ${batch.skipped} 项，仅支持本地音频、文件夹或插件文件")
    if (batch.music.isNotEmpty()) scan(batch.music, offerPlayback = batch.singleAudio, ignored = batch.skipped)
    if (batch.plugins.isNotEmpty()) importPlugins(batch.plugins)
}

// Avoid holding the scanned Song objects for the lifetime of the banner.
internal class ScanResult(report: ScanReport, offerPlayback: Boolean = false, ignored: Int = 0) {
    val playKey = if (offerPlayback) report.songs.singleOrNull()?.key else null
    val unavailable = report.missing
    val failures = report.failures
    val summary = with(report) {
        "新增 $added · 更新 $updated · 跳过 ${skipped + ignored} · 失败 ${failures.size}" +
            if (missing > 0) "\n库中有 $missing 首文件缺失或暂时无法读取" else ""
    }
}

@Composable
internal fun Session.PlayScanResult(result: ScanResult) {
    val key = result.playKey ?: return
    Pill("立即播放", strong = true) {
        val song = library.state.value.local.firstOrNull { it.key == key }
        if (song == null || result !== scanResult) notify("歌曲已变更，请重新选择")
        else {
            clearScanNotice()
            cancelEntryPlayback()
            player.play(listOf(song), 0)
        }
    }
}

@Composable
internal fun Session.ScanResults(result: ScanResult) {
    var expanded by remember(result) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Text(result.summary, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.onSurface, fontSize = 13.sp, lineHeight = 18.sp)
        PlayScanResult(result)
        if (result.failures.isNotEmpty() || result.unavailable > 0) Pill("查看问题") { expanded = true }
        PanelClose({ scanResult = null }, "关闭扫描结果")
    }
    if (expanded) ScanIssues(result) { expanded = false }
}

@Composable
internal fun Session.ScanIssues(result: ScanResult?, close: () -> Unit) {
    val snapshot by library.snapshots.collectAsState()
    val failures = result?.failures.orEmpty()
    val missing = remember(snapshot.entries, failures) {
        val failed = failures.mapTo(hashSetOf()) { it.path }
        snapshot.entries.filter { it.missing && it.song.path !in failed }
    }
    CodaSheet(close, 550.dp, 510.dp) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Title("扫描问题 · ${failures.size + missing.size} 项", Modifier.weight(1f), 17)
            PanelClose(close)
        }
        val scroll = rememberLazyListState()
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { PreferenceNote("可先连接原磁盘再重试。文件移到新目录后，可扫描新目录重新匹配。不会自动删除记录。") }
                items(failures) { (path, reason) ->
                    Column {
                        Text(File(path).name.ifBlank { path }, fontSize = 14.sp)
                        Text(reason, fontSize = 13.sp, lineHeight = 18.sp)
                        FileIssueActions(path)
                    }
                }
                items(missing, key = { it.song.key }) { entry ->
                    val path = entry.song.path
                    Column {
                        Line(entry.song.title, size = 14)
                        if (path == null) Pill("匹配本地文件") { close(); matchLocalFile(entry.song) }
                        else {
                            val reason by produceState("正在检查文件…", path) {
                                value = withContext(Dispatchers.IO) {
                                    val file = runCatching { File(path).toPath() }.getOrNull()
                                    when {
                                        file == null -> "路径无效，请重新匹配本地文件"
                                        Files.notExists(file) -> "原路径不存在，请检查磁盘或文件位置"
                                        Files.isRegularFile(file) -> "文件存在，可重新扫描"
                                        else -> "路径暂时不可用，请检查访问权限"
                                    }
                                }
                            }
                            PreferenceNote(reason)
                            FileIssueActions(path)
                        }
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
        val retry = remember(missing, failures) {
            (failures.map { it.path } + missing.mapNotNull { it.song.path }).distinct()
        }
        if (retry.isNotEmpty()) DialogButton("重新扫描 ${retry.size} 项", Modifier.align(Alignment.End).padding(16.dp),
            primary = true, enabled = busy == 0) {
            close()
            scan(retry, retry = true)
        }
    }
}

@Composable
private fun Session.FileIssueActions(path: String) {
    Text(path, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
    Bar {
        Pill("复制路径") {
            work("已复制文件路径") {
                java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(path), null)
            }
        }
        Pill("打开所在目录") {
            work {
                withContext(Dispatchers.IO) {
                    val folder = File(path).absoluteFile.parentFile
                    check(folder != null && folder.isDirectory) { "目录不存在或不可用" }
                    java.awt.Desktop.getDesktop().open(folder)
                }
            }
        }
    }
}

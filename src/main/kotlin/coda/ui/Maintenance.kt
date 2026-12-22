// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.*
import androidx.compose.ui.Alignment
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.*
import coda.library.StorageArea
import coda.library.StorageSnapshot
import coda.online.*
import coda.system.home
import kotlinx.coroutines.*
import java.awt.Desktop
import java.net.URI
import java.nio.file.Files

@Composable
internal fun Session.About() {
    PreferenceFeed {
        item {
            PreferenceHeading("关于与更新")
            PreferenceGroup("Coda Windows") {
                val version = Session::class.java.`package`.implementationVersion ?: "开发版"
                Caption("$version   ·   Windows 10 / 11   ·   x64")
                Text("遵循 GNU Affero General Public License 第 3 版或更高版本。本项目是 Coda 的非官方 Windows 移植版，部分代码改编自 Coda Android。")
                PreferenceActions {
                    mapOf("项目主页" to "FeoEarth/CodaWindows", "原版项目" to "Wow-CaiCai/Coda",
                        "Android 项目" to "FeoEarth/CodaAndroid").forEach { (title, repo) ->
                        Pill(title, Mirror.OpenInNew) { work { withContext(Dispatchers.IO) { Desktop.getDesktop().browse(URI("https://github.com/$repo")) } } }
                    }
                }
            }
            UpdatePanel(app.updates, app::quit)
            Spacer(Modifier.height(20.dp))
            PreferenceGroup("许可与声明") {
                Pill("免责声明", R.Policy) { ask("免责声明", clauses.joinToString("\n\n") { it.first + "\n" + it.second }, "关闭") {} }
                Text("本软件按现状提供，不保证第三方服务始终可用。安装第三方插件前请核对来源及授权。仅播放或保存有权使用的音乐。")
                PreferenceLink(Page.Licenses, R.Description)
                PreferenceActions {
                    mapOf("LICENSE" to "开源协议", "NOTICE.md" to "版权声明", "licenses" to "第三方许可").forEach { (path, label) ->
                        val target = home.resolve(path)
                        Pill(label, enabled = Files.exists(target)) {
                            work {
                                if (Files.isDirectory(target)) withContext(Dispatchers.IO) { Desktop.getDesktop().open(target.toFile()) }
                                else {
                                    val text = withContext(Dispatchers.IO) { Files.readString(target) }
                                    ask(label, text, "关闭") {}
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun storageSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1_048_576 -> "%.1f KiB".format(bytes / 1024.0)
    bytes < 1_073_741_824 -> "%.1f MiB".format(bytes / 1_048_576.0)
    else -> "%.1f GiB".format(bytes / 1_073_741_824.0)
}

@Composable
internal fun Session.Storage() {
    val scope = rememberCoroutineScope()
    val scroll = route.scroll
    val animate = detailMotion
    var version by remember { mutableIntStateOf(0) }
    var sizes by remember { mutableStateOf<StorageSnapshot?>(null) }
    var problem by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(version) {
        loading = true
        problem = ""
        try { sizes = app.storage() }
        catch (e: Exception) { ensureActive(); problem = safeError(e) }
        finally { if (isActive) loading = false }
    }
    PreferenceFeed {
        item {
            PreferenceHeading("存储空间")
            Panel {
                Bar {
                    Title("本机存储", Modifier.weight(1f), 16)
                    Pill("存储位置",R.FolderOpen) {
                        scope.launch { if (animate) scroll.animateScrollToItem(1) else scroll.scrollToItem(1) }
                    }
                    Glyph(R.Refresh, "刷新占用", enabled = !loading && busy == 0) { version++ }
                }
                if (problem.isNotBlank()) Text(problem, color = colors.error)
                if (loading && sizes == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                sizes?.let { stats ->
                    StorageUsage(stats, !loading && problem.isEmpty() && busy == 0) { version++ }
                }
            }
            Spacer(Modifier.height(16.dp))
            Panel {
                DownloadPreference()
                PlaybackCacheSettings()
            }
        }
        item {
            Spacer(Modifier.height(16.dp))
            StorageLocations(sizes, !loading && busy == 0) { version++ }
        }
    }
}

@Composable
private fun Session.StorageUsage(stats: StorageSnapshot, enabled: Boolean, refreshStats: () -> Unit) {
    val volume = stats.volume
    if (volume == null) PreferenceNote("暂时无法读取磁盘容量")
    else {
        Bar {
            Line("数据所在磁盘", Modifier.weight(1f))
            Caption("可用 ${storageSize(volume.available)} / ${storageSize(volume.total)}")
        }
        Box(Modifier.fillMaxWidth().height(8.dp).clip(small).background(colors.surfaceVariant)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(volume.usedFraction).background(colors.primary))
        }
    }
    Bar {
        Line(if (stats.partial) "已统计的 Coda 数据" else "Coda 数据", Modifier.weight(1f))
        Line(storageSize(stats.dataBytes))
    }
    if (stats.partial) PreferenceNote("部分文件暂时无法读取，已从统计中跳过。")
    HorizontalDivider(color = colors.outlineVariant)
    for (area in StorageArea.entries) {
        val (icon, label) = when (area) {
            StorageArea.Media -> R.PlayCircle to "播放缓存"
            StorageArea.Lyrics -> R.Lyrics to "歌词"
            StorageArea.Covers -> R.Image to "封面"
            StorageArea.Offline -> R.ArrowDownward to "离线音乐"
        }
        Bar {
            Icon(icon,null,Modifier.size(17.dp),colors.onSurfaceVariant)
            Line(label,Modifier.weight(1f))
            Caption(storageSize(stats.bytes(area)))
            if (area == StorageArea.Offline) Pill("管理") { go(Page.Downloads) }
            else Pill("清理",enabled = enabled && stats.cleanable(area) > 0) {
                val note = when (area) {
                    StorageArea.Media -> "保留正在使用的音频和离线下载。"
                    StorageArea.Covers -> "保留自定义封面和离线音乐封面。"
                    else -> "只清理自动获取的歌词，保留手动指定的版本。"
                }
                ask("清理$label？","可清理约 ${storageSize(stats.cleanable(area))}，包括原位置中可访问的缓存。$note","清理",destructive = true) {
                    work {
                        try {
                            app.clearCache(area)
                            if (area == StorageArea.Covers) clearThumbnails()
                        } finally { refreshStats() }
                    }
                }
            }
        }
    }
    PreferenceNote("统计包含本机数据和已设置的缓存、离线目录，不含导入的音乐文件夹和单独导出的歌曲。")
}

@Composable
private fun Session.PlaybackCacheSettings() {
    var enabled by remember { mutableStateOf(prefs.getBoolean(CACHE_ENABLED, true)) }
    var automatic by remember { mutableStateOf(prefs.automaticCache()) }
    var manual by remember { mutableIntStateOf(prefs.manualCacheMiB()) }
    val effective by app.playbackCacheMiB.collectAsState()
    Toggle("歌曲缓存", enabled) { enabled = it; prefs.putBoolean(CACHE_ENABLED, it) }
    if (!enabled) {
        PreferenceNote("仅保留播放和下载所需的临时文件，空闲后自动清理。离线音乐不受影响。")
        return
    }
    Toggle("自动管理播放缓存上限", automatic) { automatic = it; prefs.putBoolean(CACHE_AUTOMATIC, it) }
    if (automatic) {
        PreferenceNote(if (effective == 0) "可用空间不足或暂时无法读取，暂停保留缓存。"
            else "当前上限 $effective MiB，随磁盘可用空间调整，预留 1 GB。")
    } else SettingSlider("播放缓存上限", manual, manualCacheRange, " MiB") {
        manual = it
        prefs.putInt(CACHE_SIZE, it)
    }
}

@Composable
internal fun Session.Onboarding() = SetupSheet()

@Composable
internal fun Session.Licenses() {
    var names by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(home) {
        try {
            names = withContext(Dispatchers.IO) {
                val folder = home.resolve("licenses")
                val components = if (Files.isDirectory(folder)) Files.walk(folder).use { paths ->
                    paths.filter { Files.isRegularFile(it,java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                        .map { home.relativize(it).toString() }.sorted().toList()
                } else emptyList()
                listOf("LICENSE","NOTICE.md").filter { Files.isRegularFile(home.resolve(it)) } + components
            }
        } catch (failure: Exception) { ensureActive(); error = safeError(failure) }
    }
    PreferenceFeed {
        item {
            PreferenceHeading("开源许可")
            PreferenceNote("Coda Windows  ·  GNU AGPL-3.0-or-later")
            Spacer(Modifier.height(12.dp))
            if (error.isNotEmpty()) Text(error,color = colors.error)
            if (names?.isEmpty() == true) PreferenceNote("未找到随包分发的许可文件")
        }
        val files = names.orEmpty()
        items(files.size,key = { files[it] }) { index ->
            val name = files[index]
            Row(Modifier.fillMaxWidth().action {
                work {
                    val data = withContext(Dispatchers.IO) {
                        val file = home.resolve(name)
                        require(file.toRealPath().startsWith(home.toRealPath()))
                        require(Files.size(file) <= 1_048_576) { "文件较大，请在许可目录中打开" }
                        Files.readString(file)
                    }
                    ask(name,data,"关闭") {}
                }
            }.padding(horizontal = 8.dp,vertical = 9.dp),verticalAlignment = Alignment.CenterVertically) {
                Line(name.substringAfter("licenses/").substringAfter("licenses\\"),Modifier.weight(1f))
                Icon(R.ChevronRight,null,Modifier.size(16.dp),colors.onSurfaceVariant)
            }
        }
    }
}

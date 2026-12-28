// SPDX-License-Identifier: AGPL-3.0-or-later
// Period, ranking and device controls follow Coda v0.1.7 ListeningReportView.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.unit.dp
import coda.reports.*
import kotlinx.coroutines.*
import java.nio.file.Path
import java.time.Duration
import java.time.ZonedDateTime
import java.util.Locale

private fun Long.durationLabel() = if (this in 1..29999) "${this / 1000} 秒" else reportDuration(Locale.CHINA)

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Bars(values: List<Long>, labels: List<String>) {
    val peak = values.maxOrNull()?.coerceAtLeast(1) ?: return
    var selected by remember(labels, values) { mutableIntStateOf(values.indexOf(peak).coerceAtLeast(0)) }
    Caption("${labels[selected]}    ${values[selected].durationLabel()}")
    Row(Modifier.fillMaxWidth().height(106.dp), Arrangement.spacedBy(3.dp), Alignment.Bottom) {
        values.forEachIndexed { i, n ->
            Box(Modifier.weight(1f).fillMaxHeight()
                .onPointerEvent(PointerEventType.Enter) { selected = i }
                .onFocusChanged { if (it.isFocused) selected = i }.action { selected = i },
                contentAlignment = Alignment.BottomCenter) {
                Box(Modifier.fillMaxWidth().height((4f + n * 100f / peak).dp).clip(small)
                    .background(if (i == selected) colors.primary else colors.primary.copy(alpha = 0.37f)))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
        Caption(labels.first())
        if (labels.size > 3) Caption(labels[labels.size / 2])
        if (labels.size > 1) Caption(labels.last())
    }
}

internal fun reportDeviceLabels(devices: Map<String, String>): Map<String, String> {
    val options = recentSources(emptyList(), devices)
    val labels = recentLabels(options)
    return options.filterIsInstance<RecentSource.Device>().associate { it.id to labels.getValue(it) }
}

@Composable
internal fun Session.ReportsPanel() {
    val snapshot by library.snapshots.collectAsState()
    var period by remember { mutableStateOf(ReportPeriod.Month) }
    var offset by remember { mutableIntStateOf(0) }
    var device by remember { mutableStateOf<String?>(null) }
    val all = remember(snapshot.events, snapshot.remote, snapshot.clearedAt) {
        (snapshot.events + snapshot.remote).filter { it.startedAt > snapshot.clearedAt }
            .distinctBy { it.id.lowercase() }.sortedByDescending { it.startedAt }
    }
    val devices = remember(all) { reportDeviceLabels(recentDevices(all, snapshot.clearedAt)) }
    val selected = device
    val scopeEvents = remember(all, selected) { all.filter { selected == null || it.device == selected } }
    // A quiet library does not emit a new snapshot when the local week changes.
    val calendar by produceState(remember { ZonedDateTime.now().let { it.toLocalDate() to it.zone } }) {
        while (isActive) {
            val now = ZonedDateTime.now()
            val date = now.toLocalDate()
            value = date to now.zone
            val midnight = date.plusDays(1).atStartOfDay(now.zone)
            // Recheck the wall clock after sleep or a system time change.
            delay(Duration.between(now, midnight).toMillis().coerceIn(1L, 60_000L))
        }
    }
    val (today, zone) = calendar
    val range = period.range(offset, today, Locale.CHINA)
    // Never offer the previous card under the next date or device while it is being computed.
    val report by key(scopeEvents, range, selected, calendar) {
        produceState<ListeningReport?>(null) {
            value = withContext(Dispatchers.Default) {
                listeningReport(scopeEvents.asSequence(), range, scopeEvents.lastOrNull()?.startedAt, zone, today)
            }
        }
    }
    val current = report
    var expanded by remember(range, selected) { mutableStateOf(false) }
    val songs = remember(current) { current?.songs?.map { it.item }.orEmpty() }
    PreferenceFeed {
        item {
            Bar {
                Title("听歌报告", Modifier.weight(1f).padding(top = 8.dp,bottom = 16.dp), 27)
                if (current != null && !current.isEmpty) Pill("导出分享卡", R.Share) {
                    choose("保存听歌报告", save = "Coda-${current.range.label}.png", extensions = listOf("png")) { paths ->
                        work("已保存分享卡") {
                            withContext(Dispatchers.IO) { current.exportCard(Path.of(paths.first())) }
                        }
                    }
                }
                if (snapshot.events.isNotEmpty()) Glyph(R.DeleteOutline, "清除本机听歌记录") {
                    ask("清除本机听歌记录？", "下次同步会更新本机快照。保留最近播放与其他设备的记录。", "清除", destructive = true) {
                        work { library.clearListening() }
                    }
                }
            }
            Panel {
                Bar {
                    ReportPeriod.entries.forEachIndexed { index, item ->
                        Pill(listOf("周", "月", "年", "全部")[index], strong = period == item) {
                            period = item
                            offset = 0
                        }
                    }
                }
                Bar {
                    if (period != ReportPeriod.All) Glyph(R.ChevronLeft, "更早", enabled = current?.earlier == true) { offset++ }
                    Title(range.label, size = 17)
                    if (period != ReportPeriod.All) Glyph(R.ChevronRight, "更近", enabled = offset > 0) { offset-- }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        Caption(when (selected) { null -> "全部设备"; "" -> "本机"; else -> devices[selected] ?: "设备已移除" })
                    }
                    Choices("选择设备", buildList {
                        add("全部设备" to { device = null; offset = 0 })
                        add("本机" to { device = ""; offset = 0 })
                        for ((id, name) in devices) add(name to { device = id; offset = 0 })
                    }, R.Devices)
                }
            }
        }
        if (current == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        else if (current.isEmpty) item {
            Blank(R.Headphones, "这段时间还没有听歌记录", "播放至少 5 秒后计入听歌时长，也可切换日期或设备。")
        } else {
            item {
                Spacer(Modifier.height(12.dp))
                Panel {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Cover(songs.firstOrNull(), Modifier.size(98.dp), thumbnail = 98.dp)
                        Spacer(Modifier.width(18.dp))
                        Column {
                            Title(current.totalMs.durationLabel(), size = 25)
                            Caption("有效播放 ${current.plays} 次   ·   ${songs.size} 首歌   ·   ${current.artists.size} 位歌手")
                            Caption("活跃 ${current.activeDays} 天   ·   最长连续 ${current.longestStreak} 天   ·   活跃日均 ${current.dailyMinutes ?: 0} 分钟")
                        }
                    }
                    current.peak?.let { Caption("听得最多的一天    ${it.key}    ${it.value.durationLabel()}") }
                    Title("听歌趋势", size = 17)
                    if (current.buckets.size > 100) Caption("展示最近 100 个时间段")
                    val buckets = current.buckets.takeLast(100)
                    Bars(buckets.map { it.ms }, buckets.map { when (current.bucketUnit) {
                        BucketUnit.Day -> it.start.shortDate(Locale.CHINA)
                        BucketUnit.Month -> "${it.start.year}年${it.start.monthValue}月"
                        BucketUnit.Year -> it.label
                    } })
                    Title(current.listenerType, size = 17)
                    if (current.listenerDetail.isNotBlank()) Caption(current.listenerDetail)
                    Bars(current.hours, List(24) { "${it.toString().padStart(2,'0')}:00" })
                    for ((source, ms) in current.providers) {
                        val label = if (source == "local") "本地音乐" else sourceIndex[source]?.name?.takeIf { it.isNotBlank() } ?: source
                        Caption("$label     ${ms.durationLabel()}")
                    }
                }
            }
            item {
                Bar {
                    Title("常听歌曲", Modifier.weight(1f))
                    Pill("播放全部", R.PlayArrow, true) { playFromRoute(songs) }
                    Pill("存为歌单") { create(songs) }
                }
            }
            itemsIndexed(if (expanded) current.songs else current.songs.take(5)) { index, rank ->
                Row(Modifier.fillMaxWidth().action { playFromRoute(songs, index) }.padding(vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Caption("${index + 1}", Modifier.width(38.dp))
                    Cover(rank.item, Modifier.size(44.dp), thumbnail = 44.dp)
                    Column(Modifier.weight(1f)) {
                        Line(rank.item.title)
                        Caption(rank.item.artist)
                    }
                    Caption("${rank.plays} 次   ·   ${rank.ms.durationLabel()}")
                }
            }
            if (songs.size > 5) item {
                Disclosure(if (expanded) "收起歌曲榜" else "查看全部 ${songs.size} 首", expanded) { expanded = !expanded }
            }
            if (current.artists.isNotEmpty()) item { Title("常听歌手") }
            itemsIndexed(current.artists) { index, rank ->
                val tracks = current.artistTracks[rank.item].orEmpty()
                Row(Modifier.fillMaxWidth().action { playFromRoute(tracks) }.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Caption("${index + 1}", Modifier.width(38.dp))
                    Cover(tracks.firstOrNull(), Modifier.size(40.dp), thumbnail = 40.dp)
                    Line(rank.item, Modifier.weight(1f))
                    Caption("${rank.plays} 次   ·   ${rank.ms.durationLabel()}")
                }
            }
            item { Text("播放至少 5 秒才记录时长。听满半首或 30 秒计为有效播放，活跃日需听满 1 分钟。",
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        }
    }
}

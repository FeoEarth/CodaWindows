// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coda.core.*
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.roundToLong

internal class VersionReview(val row: QualityOption, val alternatives: List<Song>, options: List<QualityOption>,
                             val searched: Boolean = true) {
    val provider = row.selection.provider
    val tiers = options.filter { it.group == QualityGroup.Platform && it.issue == null &&
        it.selection.provider == provider && it.revision == row.revision }
    fun accepts(hit: Song) = hit.sourceId == provider && hit.installation == row.revision?.first &&
        hit.accountId == row.revision.third
}

internal fun lengthComparison(original: Long, candidate: Long): String {
    if (original <= 0 || candidate <= 0) return ""
    val diff = candidate - original
    val tenths = (abs(diff) / 100.0).roundToLong()
    if (diff == 0L) return "时长相同"
    if (tenths == 0L) return "相差 <0.1 秒"
    val seconds = if (tenths % 10 == 0L) "${tenths / 10}" else "${tenths / 10}.${tenths % 10}"
    return (if (diff > 0) "长 " else "短 ") + seconds + " 秒"
}

@Composable
internal fun Session.VersionHeader(song: Song, playback: String? = null) {
    Row(Modifier.fillMaxWidth(),Arrangement.spacedBy(12.dp),Alignment.CenterVertically) {
        val size = if (playback == null) 50.dp else 58.dp
        if (song.cover.isNullOrBlank() && song.path == null) {
            Box(Modifier.size(size).background(colors.surfaceVariant,small),Alignment.Center) {
                Icon(R.MusicNote,null,Modifier.size(25.dp),colors.onSurfaceVariant)
            }
        } else Cover(song,Modifier.size(size),thumbnail = size)
        Column(Modifier.weight(1f),Arrangement.spacedBy(3.dp)) {
            Title(song.title,size = 16)
            Caption(listOf(song.artist,song.album).filter(String::isNotBlank).joinToString(" · "))
            if (playback != null) Line(playback,size = 12,color = colors.secondary)
        }
        if (song.durationMs > 0) Caption(time(song.durationMs))
    }
}

@Composable
internal fun Session.VersionRow(original: Song, hit: Song, index: Int, hint: VersionHint,
                                chosen: Boolean, enabled: Boolean = true, select: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    val tint = if (chosen) colors.primary else colors.outline
    val duration = if (hit.durationMs > 0) time(hit.durationMs) else "时长未知"
    val delta = lengthComparison(original.durationMs,hit.durationMs)
    val info = listOf(hit.artist,hit.album).filter(String::isNotBlank).joinToString(" · ")
    Row(Modifier.fillMaxWidth().clip(shape).background(if (chosen) colors.primaryContainer else colors.surface)
        .semantics { selected = chosen; contentDescription = "版本 ${index + 1}" }
        .control(enabled,select,shape).heightIn(min = 68.dp).padding(10.dp),
        Arrangement.spacedBy(11.dp),Alignment.CenterVertically) {
        if (hit.cover.isNullOrBlank()) {
            Box(Modifier.size(44.dp).background(if (chosen) colors.surface else colors.surfaceVariant,small),Alignment.Center) {
                Line((index + 1).toString().padStart(2,'0'),size = 15,weight = FontWeight.Medium,
                    color = if (chosen) colors.secondary else colors.onSurfaceVariant)
            }
        } else Cover(hit,Modifier.size(44.dp), thumbnail = 44.dp)
        Column(Modifier.weight(1f),Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(),Arrangement.spacedBy(7.dp),Alignment.CenterVertically) {
                Line(hit.title,Modifier.weight(1f,fill = false),14,weight = FontWeight.Medium)
                Line(hint.label,size = 11,color = if (hint == VersionHint.Manual) colors.onSurfaceVariant else colors.secondary)
            }
            Caption(info.ifEmpty { "暂无歌手或专辑信息" })
        }
        Column(horizontalAlignment = Alignment.End,verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Line(duration)
            if (delta.isNotEmpty()) Caption(delta,size = 11)
        }
        Icon(if (chosen) R.CheckCircle else R.RadioButtonUnchecked,null,Modifier.size(20.dp),tint)
    }
}

@Composable
internal fun Session.VersionPicker(song: Song, review: VersionReview, service: QualityService,
                                  valid: () -> Boolean, back: () -> Unit, apply: (QualityOption) -> Unit) {
    val scope = rememberCoroutineScope()
    var row by remember(review) { mutableStateOf(review.row) }
    val model = remember(review) { MatchState(song,review.provider) }
    val scroll = rememberLazyListState()
    var choices by remember(review) { mutableStateOf(model.choices(review.alternatives.filter(review::accepts))) }
    var selected by remember(review) { mutableStateOf<Pair<Song,VersionHint>?>(null) }
    var query by remember(review) { mutableStateOf(model.query) }
    var searched by remember(review) { mutableStateOf(review.searched) }
    var error by remember(review) { mutableStateOf("") }
    var operation by remember(review) { mutableStateOf("") }
    var job by remember(review) { mutableStateOf<Job?>(null) }
    val busy = operation.isNotEmpty()
    val changed = model.query.trim() != query
    fun search() {
        val text = model.query.trim()
        if (operation.isNotEmpty() || text.isEmpty() || !valid()) return
        selected = null
        error = ""
        operation = "正在搜索…"
        job = scope.launch {
            try {
                val found = withTimeout(18_000) {
                    withContext(Dispatchers.Default) {
                        model.choices(online.search(review.provider,text).songs.filter(review::accepts))
                    }
                }
                ensureActive()
                if (!valid()) return@launch
                query = text
                choices = found
                searched = true
                scroll.scrollToItem(0)
            } catch (e: Exception) {
                ensureActive()
                error = safeError(e)
            } finally { operation = "" }
        }
    }
    fun use(hit: Song) {
        if (operation.isNotEmpty() || !valid()) return
        error = ""
        operation = "正在验证音源…"
        job = scope.launch {
            try {
                val verified = withTimeout(45_000) { service.query(song,row,hit) }
                ensureActive()
                if (valid() && verified.verified != null && verified.issue == null) apply(verified)
                else error = "暂时无法切换，请重试"
            } catch (e: Exception) {
                ensureActive()
                error = if (qualityFailure(e) == QualityFailure.Duration) "时长不符或仅供试听，请选择其他版本" else safeError(e)
            } finally { operation = "" }
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val short = maxHeight < 480.dp
        val pad = if (short) 5.dp else 10.dp
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 9.dp,end = 18.dp,top = pad,bottom = pad),
                Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Glyph(R.ChevronLeft,"返回音源优选",size = 24,onClick = back)
                Column(Modifier.weight(1f)) {
                    Title("查找版本",size = if (short) 15 else 18)
                    if (short) Caption(listOf(song.title,song.artist).filter(String::isNotBlank).joinToString(" · "))
                }
                sourceIndex[review.provider]?.let { ChoiceMark(it) }
                Caption(row.title,Modifier.widthIn(max = 128.dp))
                val tier = qualityName(row.selection.quality)
                if (review.tiers.size < 2 || busy) Line(tier,weight = FontWeight.Medium)
                else Choices(tier,review.tiers.map { option ->
                    qualityName(option.selection.quality) to { row = option; error = "" }
                },selectedIndex = review.tiers.indexOf(row),maxWidth = 126.dp)
            }
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.fillMaxWidth().padding(18.dp,if (short) 7.dp else 14.dp),Arrangement.spacedBy(14.dp)) {
                if (!short) VersionHeader(song)
                Bar {
                    Field(model.query,"输入歌名或歌手",Modifier.weight(1f),search = true,submit = ::search) {
                        if (!busy) {
                            model.query = it
                            error = ""
                            selected = null
                        }
                    }
                    Pill("搜索",strong = true,enabled = !busy && model.query.isNotBlank(),onClick = ::search)
                }
            }
            Column(Modifier.weight(1f).fillMaxWidth().background(colors.background)) {
                if (changed || choices.isEmpty()) {
                    val title = when {
                        busy -> operation
                        changed -> "按新关键词搜索"
                        !searched -> "点击搜索，查找其他版本"
                        else -> "没有匹配到相同录音"
                    }
                    val hint = "试试只输入歌名，或换用歌手的另一个名字。"
                    if (short) Column(Modifier.padding(18.dp),Arrangement.spacedBy(6.dp)) {
                        Title(title,size = 15)
                        Caption(hint)
                    } else Blank(R.Search,title,hint)
                } else {
                    if (!short) Row(Modifier.fillMaxWidth().padding(start = 20.dp,end = 20.dp,top = 12.dp,bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Title("选择版本",Modifier.weight(1f),14)
                        Caption("${choices.size} 个结果")
                    }
                    Box(Modifier.fillMaxSize()) {
                        LazyColumn(Modifier.fillMaxSize(),scroll,PaddingValues(14.dp,7.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            itemsIndexed(choices) { index,item ->
                                VersionRow(song,item.first,index,item.second,selected == item,!busy) {
                                    selected = item
                                    error = ""
                                }
                            }
                        }
                        VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    }
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(18.dp,if (short) 7.dp else 14.dp),Arrangement.spacedBy(10.dp),Alignment.CenterVertically) {
                val choice = selected
                val other = choice?.second == VersionHint.Manual
                if (busy) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth = 2.dp)
                val note = when {
                    busy -> operation
                    error.isNotEmpty() -> error
                    other -> "录音信息不同，可单独加入队列。"
                    choice == null -> "选中相近版本后可切换音源"
                    else -> "保留当前进度和播放队列"
                }
                Text(note,Modifier.weight(1f),style = MaterialTheme.typography.bodySmall,
                    color = if (error.isNotEmpty()) colors.error else colors.onSurfaceVariant)
                when {
                    busy -> Pill("取消") { job?.cancel() }
                    other -> Pill("下一首播放",Mirror.QueueMusic) {
                        if (valid()) {
                            player.enqueue(listOf(choice.first),true)
                            back()
                            notify("已加入下一首")
                        }
                    }
                    else -> Pill("切换音源",R.SwapHoriz,strong = true,enabled = choice != null) { choice?.let { use(it.first) } }
                }
            }
        }
    }
}

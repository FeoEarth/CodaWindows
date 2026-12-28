// SPDX-License-Identifier: AGPL-3.0-or-later
// Wow-CaiCai/Coda v0.1.7 Panels.swift and IOSPlaybackQueueView.swift.
// History switch and current item menu follow FeoEarth/CodaAndroid QueuePanel.kt.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.core.*
import coda.playback.QueueEdit
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// Index ranges address the live queue directly, including repeated recordings and shuffle.
internal class QueueSections(queue: List<QueueItem>, currentId: String?) {
    val current = queue.slotOf(currentId)
    val upcoming = current + 1 until queue.size
    val history = 0 until current
    val remaining = queue.size - current.coerceAtLeast(0)
}

// Use the exact displayed slots, including the destination, until pointer release.
// A shuffle, deletion or track advance can otherwise move a row past the current song.
internal fun Playback.queueMoveValid(live: Playback, from: Int, to: Int, section: IntRange): Boolean =
    radioSource == null && live.radioSource == null && currentId == live.currentId &&
        from != to && from in section && to in section && from in queue.indices && to in queue.indices &&
        queue[from].id != currentId && queue[to].id != currentId &&
        (live.queue === queue || live.queue.size == queue.size && queue.indices.all { queue[it].id == live.queue[it].id })

// Keep pixel movement on the dragged row's graphics layer. The other rows
// only need to react when the pointer crosses another slot's midpoint.
internal fun queueEdgeSpeed(pointer: Float, height: Int, stride: Int): Float {
    if (!pointer.isFinite() || height <= 0 || stride <= 0) return 0f
    val edge = minOf(stride * .85f, height / 3f)
    val direction = when {
        pointer < edge -> (pointer - edge) / edge
        pointer > height - edge -> (pointer - height + edge) / edge
        else -> 0f
    }
    return direction.coerceIn(-1f, 1f) * stride * 8f
}

internal class DragHandle(val pointer: PointerId, val time: Long, val index: Int, val range: IntRange)

internal class QueueDrag {
    var source by mutableIntStateOf(-1)
        private set
    var destination by mutableIntStateOf(-1)
        private set
    var distance by mutableFloatStateOf(0f)
        private set

    var handle: DragHandle? = null
    private var travel = 0f
    private var initialTop = 0f
    private var scrolled by mutableFloatStateOf(0f)
    private var pointer = 0f
    private var stride = 0
    private var range = IntRange.EMPTY
    val top get() = initialTop + distance - scrolled

    fun start(index: Int, section: IntRange, step: Int, y: Float, rowTop: Int) {
        clear()
        range = section
        stride = step
        pointer = y
        initialTop = rowTop.toFloat()
        update(index, section, step, 0f)
    }

    fun move(y: Float) {
        if (!y.isFinite() || source < 0) return
        update(source, range, stride, y - pointer)
        pointer = y
    }

    fun scroll(consumed: Float) {
        if (!consumed.isFinite() || source < 0) return
        scrolled += consumed
        update(source, range, stride, consumed)
    }

    fun scrollSpeed(height: Int): Float {
        if (source < 0) return 0f
        val speed = queueEdgeSpeed(pointer, height, stride)
        if (speed < 0 && destination == range.first && top >= 0) return 0f
        if (speed > 0 && destination == range.last && top + stride <= height) return 0f
        return speed
    }

    fun update(index: Int, range: IntRange, stride: Int, delta: Float) {
        if (index !in range || stride <= 0 || !delta.isFinite()) return
        travel = if (source == index) travel + delta else delta
        source = index
        distance = travel.coerceIn((range.first - index) * stride.toFloat(), (range.last - index) * stride.toFloat())
        destination = (index + (distance / stride).roundToInt()).coerceIn(range)
    }

    fun shift(index: Int) = when {
        index > source && index <= destination -> -1f
        index < source && index >= destination -> 1f
        else -> 0f
    }

    fun clear() {
        source = -1
        destination = -1
        distance = 0f
        handle = null
        scrolled = 0f
        travel = 0f
    }
}

// Only the current row's meter needs playback state. Volume, mix progress
// and clock changes must not rebuild visible queue rows.
internal fun sameQueueLayout(old: Playback, next: Playback) =
    old.currentId == next.currentId && old.playing == next.playing && old.loading == next.loading &&
        old.radioSource == next.radioSource && old.queue == next.queue

internal fun Session.currentQueueActions(p: Playback): List<Pair<String, () -> Unit>> {
    val song = p.song ?: return emptyList()
    val actions = actions(song, rowContext = false)
    if (p.radioSource != null) return actions
    return actions + ("从队列移除当前歌曲" to { player.editQueue(p, QueueEdit.RemoveCurrent) })
}

@Composable
internal fun Session.handoffDevices() = key(selection) {
    library.handoffs.collectAsState(emptyMap()).value
}

@Composable
internal fun Session.HandoffRow(id: String, label: String) {
    Bar {
        Icon(R.Devices, "接力播放", Modifier.size(18.dp), colors.primary)
        Line(label, Modifier.weight(1f), size = 13)
        Pill("接力", enabled = busy == 0) {
            ask("替换当前播放队列？", label, "接力") { work { app.restore(library.receive(id)) } }
        }
    }
}

@Composable
internal fun Session.QueueBody(inline: Boolean = false) {
    val layout = remember(player) { player.contentChanges.distinctUntilChanged(::sameQueueLayout) }
    val p = layout.collectAsState(player.state.value).value
    val sections = remember(p.queue, p.currentId) { QueueSections(p.queue, p.currentId) }
    val index = sections.current
    var showHistory by remember { mutableStateOf(false) }
    val history = showHistory && index > 0
    val state = rememberLazyListState()
    val past = rememberLazyListState()
    var anchor by remember { mutableStateOf(p.currentId) }
    LaunchedEffect(p.currentId, p.queue) {
        if (anchor != null && p.queue.none { it.id == anchor }) {
            showHistory = false
            state.scrollToItem(0)
            past.scrollToItem(0)
        }
        anchor = p.currentId
    }
    val list = if (inline && history) past else state
    val devices = handoffDevices()
    val drag = remember(p.queue, p.currentId, inline, history) { QueueDrag() }
    val jobs = rememberCoroutineScope()
    LaunchedEffect(p.radioSource) {
        if (p.radioSource != null) { panel = basePanel; queue = false }
    }
    if (p.radioSource != null) return
    Column(Modifier.fillMaxSize().padding(horizontal = if (inline) 0.dp else 10.dp)) {
        Row(Modifier.fillMaxWidth().height(46.dp),
            Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
            if (inline) {
                Column(Modifier.weight(1f)) {
                    Line(if (history) "已播放" else "待播清单", size = 20, weight = FontWeight.Bold)
                    Line("${if (history) index else sections.upcoming.count()} 首歌曲", size = 13,
                        color = Color.White.copy(.55f), weight = FontWeight.Medium)
                }
                if (index > 0) Glyph(if (history) Mirror.QueueMusic else R.History,
                    if (history) "返回待播清单" else "已播放 · $index 首", hit = 28) { showHistory = !history }
            } else {
                Title("播放队列", size = 16)
                Caption("${sections.remaining} 首", Modifier.weight(1f))
            }
            Glyph(R.MyLocation, if (inline) "定位待播清单开头" else "定位正在播放", hit = 28, enabled = index >= 0 && (!inline || !sections.upcoming.isEmpty())) {
                if (inline) showHistory = false
                if (inline && sections.upcoming.isEmpty()) return@Glyph
                jobs.launch { state.animateScrollToItem(devices.size) }
            }
            Glyph(Mirror.PlaylistAdd, "保存为歌单", hit = 28, enabled = p.queue.isNotEmpty()) { create(p.queue.map { it.song }) }
            Glyph(R.DeleteSweep, "清空队列", hit = 28, enabled = p.queue.isNotEmpty()) {
                ask("清空播放队列？", "会停止播放并清空队列。歌单、收藏和音乐文件都会保留。", "清空", destructive = true) { player.editQueue(p, QueueEdit.Clear) }
            }
            Glyph(R.Close, "收起队列", hit = 28) { panel = basePanel; queue = false }
        }
        if (!inline) HorizontalDivider(color = colors.onSurface.copy(.1f))
        if (devices.isEmpty() && p.queue.isEmpty()) Blank(Mirror.QueueMusic, "播放队列为空", "从音乐库选择歌曲即可开始播放。")
        else if (devices.isEmpty() && inline && !history && sections.upcoming.isEmpty()) {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                Line("没有待播歌曲", size = 14, color = Color.White.copy(.55f))
            }
        } else QueueViewport(p, list, inline, drag) {
            if (!inline || !history) devices.forEach { (id, label) ->
                item(key = "handoff" to id) { HandoffRow(id, label) }
            }
            fun rows(range: IntRange) {
                items(range.count(), key = { p.queue[range.first + it].id }) { offset ->
                    QueueRow(p, range.first + offset, index, range, inline, drag)
                }
            }
            if (inline) {
                rows(if (history) sections.history else sections.upcoming)
            } else {
                if (index >= 0) {
                    item {
                        val status = when { p.loading -> "正在载入"; p.playing -> "正在播放"; else -> "已暂停" }
                        Caption(status, Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                    rows(index..index)
                }
                if (!sections.upcoming.isEmpty()) {
                    item { Caption("即将播放", Modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp)) }
                    rows(sections.upcoming)
                }
                if (!sections.history.isEmpty()) {
                    item {
                        Row(Modifier.fillMaxWidth().clip(small).action { showHistory = !history }.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Caption("已播放 · $index 首", Modifier.weight(1f))
                            Icon(if (history) R.ExpandLess else R.ExpandMore, if (history) "折叠" else "展开")
                        }
                    }
                    if (history) rows(sections.history)
                }
            }
        }
    }
}

// The originating row can leave the composition during edge scrolling.
@Composable
private fun Session.QueueViewport(
    p: Playback, list: LazyListState, inline: Boolean, drag: QueueDrag, rows: LazyListScope.() -> Unit,
) {
    val focused = LocalWindowInfo.current.isWindowFocused
    val source = drag.source
    LaunchedEffect(drag, source, list) {
        if (source < 0) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (drag.source == source) {
            val now = withFrameNanos { it }
            val speed = drag.scrollSpeed(list.layoutInfo.viewportSize.height)
            val seconds = (now - last).coerceIn(0L, 40_000_000L) / 1_000_000_000f
            last = now
            if (speed != 0f) drag.scroll(list.scrollBy(speed * seconds))
        }
    }
    Box(Modifier.fillMaxSize().clipToBounds().pointerInput(drag, list, focused) {
        if (!focused) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val handle = drag.handle
            drag.handle = null
            if (handle == null || handle.pointer != down.id || handle.time != down.uptimeMillis || down.isConsumed) return@awaitEachGesture
            val layout = list.layoutInfo
            val row = p.queue[handle.index]
            val item = layout.visibleItemsInfo.find { it.key == row.id } ?: return@awaitEachGesture
            down.consume()
            drag.start(handle.index, handle.range, item.size, down.position.y, item.offset - layout.viewportStartOffset)
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull()?.takeIf { it.id == down.id && !it.isConsumed } ?: break
                    drag.move(change.position.y)
                    change.consume()
                    if (!change.pressed) {
                        val target = drag.destination
                        if (event.type == PointerEventType.Release &&
                            p.queueMoveValid(player.state.value, handle.index, target, handle.range)) {
                            player.editQueue(p, QueueEdit.Move(row.id, target))
                        }
                        break
                    }
                }
            } finally { drag.clear() }
        }
    }) {
        Feed(list, if (inline) 0 else 2, 8, content = rows)
        if (source >= 0) {
            val song = p.queue[source].song
            val height = if (inline) 62.dp else 52.dp
            Row(Modifier.offset {
                val bottom = (list.layoutInfo.viewportSize.height - height.roundToPx()).coerceAtLeast(0)
                IntOffset(0, drag.top.roundToInt().coerceIn(0, bottom))
            }.fillMaxWidth()
                .height(height).clip(small).background(colors.surfaceVariant)
                .padding(horizontal = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Cover(song, Modifier.size(36.dp), thumbnail = 36.dp)
                Line(song.title, Modifier.weight(1f), color = colors.onSurfaceVariant)
                Caption("第 ${drag.destination + 1} 首")
                Icon(R.DragHandle, null, Modifier.size(20.dp), colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun Session.QueueRow(p: Playback, i: Int, index: Int, range: IntRange, inline: Boolean, drag: QueueDrag) {
    val row = p.queue[i]
    val active = i == index
    val height = if (inline) 62.dp else 52.dp
    val dragging = drag.source == i
    val shift = if (drag.source < 0) null else detailProgress(drag.shift(i), 115)
    var focused by remember { mutableStateOf(false) }
    val hover = remember { MutableInteractionSource() }
    val over by hover.collectIsHoveredAsState()
    var show by remember(drag, row.id) { mutableStateOf(false) }
    val showActions = over || focused || show || dragging
    fun move(to: Int) {
        if (p.queueMoveValid(player.state.value, i, to, range)) player.editQueue(p, QueueEdit.Move(row.id, to))
    }
    fun remove() = player.editQueue(p, QueueEdit.Remove(row.id))
    fun transfer(target: Int) = player.editQueue(p, QueueEdit.Move(row.id, target))
    fun options() = if (active) currentQueueActions(p) else buildList<Pair<String, () -> Unit>> {
        if (index >= 0 && i != index + 1) add("移到下一首" to { transfer(if (i < index) index else index + 1) })
        if (i > range.first) add("上移  Alt+↑" to { move(i - 1) })
        if (i < range.last) {
            add("下移  Alt+↓" to { move(i + 1) })
        }
        if (i < p.queue.lastIndex) add("移至末尾" to { transfer(p.queue.lastIndex) })
        add("从队列移除" to ::remove)
        addAll(actions(row.song, rowContext = false))
    }
    Row(Modifier.height(height).fillMaxWidth()
        .graphicsLayer {
            alpha = if (dragging) 0f else 1f
            translationY = (shift?.value ?: 0f) * size.height
        }.clip(small)
        .hoverable(hover).onFocusChanged { focused = it.hasFocus }.focusGroup()
        .background(if (dragging) colors.surfaceVariant else if (over) colors.onSurface.copy(.06f) else Color.Transparent)
        .onPreviewKeyEvent { event ->
            if (active || drag.source >= 0 || event.isCtrlPressed || event.isMetaPressed || event.isShiftPressed)
                return@onPreviewKeyEvent false
            val down = event.type == KeyEventType.KeyDown
            when {
                event.isAltPressed && event.key == Key.DirectionUp -> if (down) move(i - 1)
                event.isAltPressed && event.key == Key.DirectionDown -> if (down) move(i + 1)
                else -> return@onPreviewKeyEvent false
            }
            true
        }
        .semantics {
            selected = active
            if (!active) customActions = buildList {
                if (i > range.first) add(CustomAccessibilityAction("上移") { move(i - 1); true })
                if (i < range.last) add(CustomAccessibilityAction("下移") { move(i + 1); true })
                add(CustomAccessibilityAction("从队列移除") { remove(); true })
            }
        }.padding(horizontal = if (inline) 0.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            ContentMenu(remember(drag, row.id) { Any() }, ::options) {
                Row(Modifier.fillMaxWidth().fillMaxHeight().clip(small).then(if (active) Modifier else Modifier.action {
                    player.editQueue(p, QueueEdit.Select(row.id))
                }), verticalAlignment = Alignment.CenterVertically) {
                    val thumb = if (inline) 48.dp else 36.dp
                    Cover(row.song, Modifier.size(thumb)
                        .clip(RoundedCornerShape(if (inline) 5.dp else 6.dp)), thumbnail = thumb)
                    Column(Modifier.weight(1f).padding(horizontal = 9.dp)) {
                        Line(row.song.title, size = if (inline) 14 else 12,
                            color = if (active) colors.primary else if (inline) Color.White.copy(.95f) else colors.onSurface,
                            weight = FontWeight.Medium)
                        val provider = sourceIndex[row.song.sourceId]?.takeIf { row.song.belongsTo(it) }
                        val artist = row.song.artist.ifBlank { "未知歌手" }
                        val credit = if (provider == null) artist else "$artist · ${provider.name}"
                        if (inline) Line(credit, size = 13, color = Color.White.copy(.55f))
                        else Caption(credit)
                    }
                }
            }
        }
        if (showActions && row.song.sourceId != "local") {
            Glyph(R.Download, "下载", hit = 26, size = 16) { requestDownloads(listOf(row.song)) }
        }
        if (active) {
            Box(Modifier.width(36.dp), Alignment.Center) {
                if (p.loading) Icon(R.HourglassEmpty, "正在载入", Modifier.size(17.dp), colors.primary)
                else if (p.playing) PlaybackMeter(p, colors.primary)
                else Icon(R.Pause, "已暂停", Modifier.size(17.dp), colors.primary)
            }
        }
        if (active || showActions) {
            Box {
                Glyph(R.MoreHoriz, if (active) "当前歌曲操作" else "队列操作", hit = 26, size = 17) { show = true }
                CodaMenu(show, { show = false }, Modifier.heightIn(max = if (active) 408.dp else 390.dp)) {
                    for ((name, apply) in options()) Menu(name) { show = false; apply() }
                }
            }
            if (!active) Glyph(R.Close, "移除", hit = 26, size = 15) { remove() }
        } else if (!inline) {
            Caption(if (row.song.durationMs > 0) time(row.song.durationMs) else "–", size = 11)
        }
        if (!active && (inline || showActions) && range.first < range.last) {
            Icon(R.DragHandle, "拖动调整顺序", Modifier.size(30.dp).then(hand)
                .pointerInput(drag, i, range) {
                    awaitEachGesture {
                        val down = awaitFirstDown(pass = PointerEventPass.Initial)
                        if (down.type != PointerType.Mouse || currentEvent.buttons.isPrimaryPressed)
                            drag.handle = DragHandle(down.id, down.uptimeMillis, i, range)
                    }
                }.padding(5.dp), if (inline) Color.White.copy(.55f) else colors.onSurfaceVariant)
        }
    }
}

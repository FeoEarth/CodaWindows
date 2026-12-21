// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 AggregateLibrarySections and LibraryPlaylistOrderSheet.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.*
import coda.core.Entry
import coda.core.Source
import coda.core.Category
import coda.online.editablePlaylist
import java.util.prefs.Preferences
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay

internal val Entry.orderKey get() = artwork().key

internal fun applyPlaylistOrder(entries: List<Entry>, order: List<String>, job: Job? = null): List<Entry> {
    val remaining = LinkedHashMap<String, Entry>()
    entries.forEach {
        job?.ensureActive()
        remaining.putIfAbsent(it.orderKey, it)
    }
    // Unranked entries keep their original order ahead of the saved arrangement.
    val ranked = order.mapNotNull {
        job?.ensureActive()
        remaining.remove(it)
    }
    return remaining.values + ranked
}

// Split large libraries at the Windows Preferences value limit. Switch slots only after a full write.
private const val orderKey = "libraryPlaylistOrder"
internal fun readPlaylistOrder(prefs: Preferences): List<String> {
    val prefix = orderKey + prefs.getInt(orderKey, 0)
    val parts = prefs.getInt(prefix, 0)
    if (parts !in 1..4096) return emptyList()
    val text = buildString { repeat(parts) { append(prefs.get("$prefix.$it", "")) } }
    return runCatching { org.json.JSONArray(text).let { array -> List(array.length()) { array.getString(it) } } }
        .getOrDefault(emptyList())
}

internal fun savePlaylistOrder(prefs: Preferences, keys: List<String>) {
    val previous = prefs.getInt(orderKey, 0)
    val next = 1 - previous
    val prefix = orderKey + next
    val chunks = org.json.JSONArray(keys).toString().chunked(Preferences.MAX_VALUE_LENGTH)
    require(chunks.size <= 4096)
    chunks.forEachIndexed { index, chunk -> prefs.put("$prefix.$index", chunk) }
    prefs.putInt(prefix, chunks.size)
    prefs.putInt(orderKey, next)
    val old = orderKey + previous
    repeat(prefs.getInt(old, 0).coerceIn(0,4096)) { prefs.remove("$old.$it") }
    prefs.remove(old)
}

internal fun playlistChanges(entry: Entry, source: Source): Set<String> {
    if (entry.category != Category.PLAYLIST || source.id != entry.sourceId || entry.accountId.isBlank() ||
        source.account != entry.accountId || source.installation != entry.installation || source.problem != null)
        return emptySet()
    val raw = entry.raw.jsonObjectOrNull() ?: return emptySet()
    if (raw.optBoolean("isDaily") || raw.optBoolean("isLiked")) return emptySet()
    val allowed = when {
        entry.editablePlaylist() -> setOf("renamePlaylist", "deletePlaylist")
        raw.opt("isSubscribed") == true && !raw.optBoolean("isOwned") &&
            raw.optString("ownerId") != entry.accountId -> setOf("subscribePlaylist")
        else -> emptySet()
    }
    return allowed.intersect(source.members)
}

internal fun onlinePlaylistWarning(platform: String, title: String) =
    "会从${reviewLabel(platform)}的当前账号删除「${reviewLabel(title)}」。其他设备也会受影响，Coda 无法撤销。"

private fun Session.playlistActions(entry: Entry): List<Pair<String, () -> Unit>> = buildList {
    add("播放" to { playEntry(entry) })
    add("打开歌单" to { go(Page.Detail, entry.sourceId, entry = entry) })
    val source = online.state.value.sources.find { it.id == entry.sourceId } ?: return@buildList
    val changes = playlistChanges(entry, source)
    if (changes.isEmpty()) return@buildList
    val identity = runCatching { app.transferIdentity(source.id) }.getOrNull() ?: return@buildList
    fun change(action: String, name: String = "") {
        work {
            fun checkSource() = check(source in online.state.value.sources &&
                identity == app.transferIdentity(source.id) && identity.first == entry.installation && identity.third == entry.accountId) { "来源或账号已变化" }
            checkSource()
            val resolved = if ("getPlaylistDetail" in source.members) online.detail(entry).detail ?: entry else entry
            checkSource()
            check(resolved.id == entry.id && action in playlistChanges(resolved, source)) { "歌单或权限已变化，请刷新后重试" }
            online.mutate(source.id, action, resolved, name = name, enabled = action != "subscribePlaylist")
            refresh++
        }
    }
    if ("renamePlaylist" in changes) add("重命名" to {
        ask("重命名歌单", initial = entry.title, confirm = "保存") { change("renamePlaylist", it) }
    })
    if ("deletePlaylist" in changes) add("删除歌单" to {
        ask("删除在线歌单？", onlinePlaylistWarning(source.name, entry.title), "删除歌单", destructive = true) { change("deletePlaylist") }
    })
    if ("subscribePlaylist" in changes) add("取消收藏" to {
        ask("取消收藏歌单？", entry.title, "取消收藏", destructive = true) { change("subscribePlaylist") }
    })
}

@Composable
internal fun Session.PlaylistCard(entry: Entry, badge: String?, size: Dp) {
    val count = remember(entry) { entry.raw.jsonObjectOrNull()?.optInt("trackCount", -1)?.takeIf { it >= 0 } }
    val interaction = remember(entry) { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    ContentMenu(entry, { playlistActions(entry) }) {
        Column(Modifier.width(size).clip(small).contentAction(interaction = interaction) { go(Page.Detail, entry.sourceId, entry = entry) }) {
            Box {
                Cover(entry.artwork(), Modifier.size(size).clip(round), thumbnail = size)
                val text = listOfNotNull(badge, count?.let { "$it 首" }).joinToString(" · ")
                if (text.isNotBlank()) Line(text, Modifier.align(Alignment.TopEnd).padding(8.dp)
                    .background(androidx.compose.ui.graphics.Color.Black.copy(.58f), small)
                    .padding(horizontal = 7.dp, vertical = 4.dp), 12, androidx.compose.ui.graphics.Color.White)
                if ((hovered || focused) && count != 0) {
                    Box(Modifier.align(Alignment.BottomEnd).padding(9.dp).size(38.dp)
                        .clip(CircleShape).background(Color.Black.copy(.62f)).contentAction { playEntry(entry) },
                        Alignment.Center) {
                        Icon(R.PlayArrow, "播放歌单", Modifier.size(24.dp), Color.White)
                    }
                }
            }
            Line(entry.title, Modifier.padding(top = 6.dp), 14)
            if (entry.subtitle.isNotBlank()) Caption(entry.subtitle)
        }
    }
}

@Composable
internal fun Session.PlaylistOrderSheet(entries: List<Entry>, names: Map<String, String>,
                                        close: () -> Unit, save: (List<String>) -> Unit) {
    val rows = remember { entries.toMutableStateList() }
    val list = rememberLazyListState()
    var origin by remember { mutableStateOf(-1) }
    var pointer by remember { mutableFloatStateOf(0f) }
    var failure by remember { mutableStateOf(false) }
    fun commit(order: List<String>) {
        try { save(order); close() }
        catch (_: Exception) { failure = true }
    }
    fun indexAt(y: Float): Int {
        val visible = list.layoutInfo.visibleItemsInfo
        return visible.firstOrNull { y >= it.offset && y < it.offset + it.size }?.index ?: -1
    }
    fun moveTo(index: Int) {
        if (origin in rows.indices && index in rows.indices && origin != index) {
            rows.add(index, rows.removeAt(origin))
            origin = index
        }
    }
    CodaSheet(close, 480.dp, 560.dp) {
        Column(Modifier.fillMaxSize().padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Bar {
                Title("调整歌单顺序", Modifier.weight(1f), 18)
                Pill("取消", onClick = close)
                Pill("完成", strong = true, enabled = origin < 0) { commit(rows.map { it.orderKey }) }
            }
            Caption("拖动歌单调整顺序，新歌单会排在最前。", size = 13)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // Resolve the target from the measured items on every frame, including edge scrolling.
                LaunchedEffect(origin >= 0) {
                    if (origin < 0) return@LaunchedEffect
                    while (origin >= 0) {
                        val end = list.layoutInfo.viewportEndOffset
                        val edge = (list.layoutInfo.visibleItemsInfo.firstOrNull()?.size ?: 0) * .55f
                        val amount = when {
                            pointer < edge -> -edge / 4
                            pointer > end - edge -> edge / 4
                            else -> 0f
                        }
                        if (amount != 0f) list.scrollBy(amount)
                        moveTo(indexAt(pointer.coerceIn(0f, (end - 1).coerceAtLeast(0).toFloat())))
                        delay(20)
                    }
                }
                LazyColumn(Modifier.fillMaxSize().pointerInput(list) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (down.position.x >= size.width - 86.dp.toPx()) return@awaitEachGesture
                        val start = indexAt(down.position.y)
                        if (start !in rows.indices) return@awaitEachGesture
                        try {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial).changes
                                    .firstOrNull { it.id == down.id } ?: break
                                if (!event.pressed) break
                                if (origin < 0) {
                                    if ((event.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
                                    origin = start
                                }
                                pointer = event.position.y
                                moveTo(indexAt(pointer))
                                event.consume()
                            }
                        } finally { origin = -1 }
                    }
                }, list, userScrollEnabled = origin < 0) {
                    itemsIndexed(rows, key = { _, row -> row.orderKey }) { index, entry ->
                        Row(Modifier.fillMaxWidth().height(56.dp).clip(small)
                            .background(if (origin == index) colors.primaryContainer else colors.surface)
                            .padding(horizontal = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                            Icon(R.DragHandle, "拖动排序", Modifier.size(18.dp), colors.onSurfaceVariant)
                            Cover(entry.artwork(), Modifier.size(40.dp), thumbnail = 40.dp)
                            Column(Modifier.weight(1f)) {
                                Line(entry.title, size = 14)
                                if (names.size > 1) Caption(names[entry.sourceId].orEmpty())
                            }
                            Glyph(R.KeyboardArrowUp, "上移", enabled = index > 0) {
                                rows.add(index - 1, rows.removeAt(index))
                            }
                            Glyph(R.KeyboardArrowDown, "下移", enabled = index < rows.lastIndex) {
                                rows.add(index + 1, rows.removeAt(index))
                            }
                        }
                    }
                }
                VerticalScrollbar(rememberScrollbarAdapter(list), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
            if (failure) Line("无法保存顺序，请重试", color = colors.error)
            Pill("恢复默认顺序") { commit(emptyList()) }
        }
    }
}

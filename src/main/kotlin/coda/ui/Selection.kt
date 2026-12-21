// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.background
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.unit.*
import coda.core.*

// Search rails have a logical identity even when their scroll state is evicted.
// Other pages can display the same songs on multiple independently scrolled rails.
internal data class SelectionScope(
    val revision: Int, val keyword: String, val platform: String, val combined: Boolean,
    val tab: Int, val localSearch: Boolean, val rail: LazyListState?
)

// A click after Ctrl+A must not copy the whole library. Keep a small, flat
// set of edits until the next range operation. No chains of prior snapshots.
private class SelectionEdits<T : Any>(
    val base: Map<String, T>,
    val removed: Set<String> = emptySet(),
    val added: Map<String, T> = emptyMap(),
) : AbstractMap<String, T>() {
    override val size get() = base.size - removed.size + added.size
    override fun get(key: String) = added[key] ?: if (key !in removed) base[key] else null
    override fun containsKey(key: String) = get(key) != null
    override val entries: Set<Map.Entry<String, T>> = object : AbstractSet<Map.Entry<String, T>>() {
        override val size get() = this@SelectionEdits.size
        override fun iterator() = (base.entries.asSequence().filterNot { it.key in removed } +
            added.entries.asSequence()).iterator()
    }
}

internal fun <T : Any> Map<String, T>.toggleSelection(key: String, value: T): Map<String, T> {
    val edits = this as? SelectionEdits<T>
    if (size < 256 || edits != null && edits.removed.size + edits.added.size >= 64) {
        return buildMap(size + 1) {
            putAll(this@toggleSelection)
            if (remove(key) == null) put(key, value)
        }
    }
    val base = edits?.base ?: this
    val removed = edits?.removed.orEmpty()
    val added = edits?.added.orEmpty()
    return when {
        key in added -> SelectionEdits(base, removed, added - key)
        key in this -> SelectionEdits(base, removed + key, added)
        else -> SelectionEdits(base, removed, added + (key to value))
    }
}

// Publish a complete, insertion-ordered snapshot once per gesture. A snapshot
// can also identify the exact selection a pending write was submitted for.
internal class SongSelection : AbstractMap<String, Song>() {
    private var songs by mutableStateOf<Map<String, Song>>(emptyMap(), referentialEqualityPolicy())
    override val entries get() = songs.entries
    override val keys get() = songs.keys
    override val values get() = songs.values
    override val size get() = songs.size
    override fun get(key: String) = songs[key]
    override fun containsKey(key: String) = key in songs

    private data class Anchor(val key: String, val scope: SelectionScope, val indexHint: Int)
    private var anchor: Anchor? = null
    val anchorKey get() = anchor?.key

    fun toMap() = songs
    fun resetAnchor() { anchor = null }

    // Read the current sort and grouping only when a batch action is invoked.
    // A track can occur twice or on another rail. Keep one explicit selection
    // per recording key, and preserve independent rails in selection order.
    fun ordered(displayed: List<Song>?): List<Song> {
        val snapshot = songs
        if (displayed == null || snapshot.size < 2) return snapshot.values.toList()
        // The common Ctrl+A case is already ordered. Compare references to
        // avoid a second 20k-entry map or a deep comparison of plugin payloads.
        if (snapshot.size == displayed.size) {
            val iterator = snapshot.values.iterator()
            if (displayed.all { it === iterator.next() }) return snapshot.values.toList()
        }
        return buildMap(snapshot.size) {
            for (row in displayed) {
                snapshot[row.key]?.let { put(row.key, it) }
                if (size == snapshot.size) break
            }
            if (size < snapshot.size) for ((key, song) in snapshot) put(key, song)
        }.values.toList()
    }

    fun moveAnchor(previous: LazyListState, next: LazyListState) {
        val old = anchor ?: return
        if (old.scope.rail === previous) anchor = old.copy(scope = old.scope.copy(rail = next))
    }

    fun clear() {
        resetAnchor()
        songs = emptyMap()
    }

    fun remove(key: String) {
        if (key == anchorKey) resetAnchor()
        songs[key]?.let { songs = songs.toggleSelection(key, it) }
    }

    operator fun set(key: String, song: Song) {
        resetAnchor()
        val before = songs
        songs = if (key !in before) before.toggleSelection(key, song)
        else buildMap(before.size) { putAll(before); put(key, song) }
    }

    fun complete(snapshot: Map<String, Song>, processed: Set<String>? = null) {
        if (songs !== snapshot) return
        if (processed == null) clear()
        else {
            if (processed.none(snapshot::containsKey)) return
            if (anchorKey in processed) resetAnchor()
            songs = buildMap((snapshot.size - processed.size).coerceAtLeast(0)) {
                for ((key, song) in snapshot) if (key !in processed) put(key, song)
            }
        }
    }

    fun replace(rows: List<Song>) {
        resetAnchor()
        songs = buildMap(rows.size) { rows.associateByTo(this) { it.key } }
    }

    fun include(rows: List<Song>) {
        if (songs.isEmpty()) replace(rows)
        else {
            resetAnchor()
            addRange(rows, rows.indices)
        }
    }

    private fun addRange(rows: List<Song>, range: IntRange) {
        val before = songs
        songs = buildMap(before.size + range.count()) {
            putAll(before)
            for (i in range) put(rows[i].key, rows[i])
        }
    }

    fun pick(rows: List<Song>, index: Int, shift: Boolean, scope: SelectionScope) {
        val start = anchor?.takeIf { shift && songs.isNotEmpty() && it.scope == scope }
        if (start != null) {
            // A playlist may repeat the same track. Prefer the clicked occurrence if still present.
            val from = if (rows.getOrNull(start.indexHint)?.key == start.key) start.indexHint
                else rows.indexOfFirst { it.key == start.key }
            if (from >= 0) {
                addRange(rows, minOf(index, from)..maxOf(index, from))
                return
            }
        }
        val song = rows[index]
        songs = songs.toggleSelection(song.key, song)
        anchor = if (songs.isEmpty()) null else Anchor(song.key, scope, index)
    }
}

internal fun Route.pick(songs: List<Song>, index: Int, shift: Boolean, rail: LazyListState? = null) {
    val scope = SelectionScope(searchVersion, keyword, platform, combined, sort,
        page == Page.Search && songs[index].sourceId == "local", rail.takeUnless { page == Page.Search })
    selected.pick(songs, index, shift, scope)
}

// A pending query has no selectable snapshot yet. Preserve the selection
// while consuming Ctrl+A so it cannot select a partial page or clear it.
internal fun Route.selectLoadedSongs(songs: List<Song>?) {
    if (songs != null) selected.replace(songs)
}

@Composable
internal fun Session.SelectKeys(songs: List<Song>?) {
    val r = route
    val available by rememberUpdatedState(songs)
    DisposableEffect(r) {
        selectionRows = { available }
        selectionKeys = { key ->
            if (key.isCtrlPressed && key.key == Key.A) {
                r.selectLoadedSongs(available)
                true
            } else false
        }
        onDispose { selectionKeys = null; selectionRows = null }
    }
}

@Composable
internal fun Session.SelectionBar() {
    val r = route
    if (r.selected.isEmpty() || !compactWindow && r.canFlow() && (r.flowOverride ?: flowDefault)) return
    val snapshot = r.selected.toMap()
    fun songs() = r.selected.ordered(selectionRows?.invoke())
    fun batch(items: List<Song>, operation: suspend (List<Song>) -> Unit) {
        work("已处理 ${items.size} 首歌曲") {
            operation(items)
            r.selected.complete(snapshot)
        }
    }
    fun submitted(rows: List<Song>) {
        if (rows.size == snapshot.size) r.selected.complete(snapshot)
        else if (rows.isNotEmpty()) r.selected.complete(snapshot, rows.mapTo(hashSetOf()) { it.key })
    }
    fun play() = submitted(playFromRoute(songs()))
    fun queue(next: Boolean) = submitted(enqueueFromRoute(songs(), next))
    BoxWithConstraints(Modifier.fillMaxWidth()
        .padding(horizontal = if (compactWindow) 16.dp else 24.dp, vertical = 3.dp)
        .background(colors.surface, small).padding(horizontal = 6.dp, vertical = 3.dp)) {
        val labels = maxWidth >= 560.dp
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Glyph(R.Close, "退出多选") { r.selected.clear() }
            Line("已选 ${snapshot.size} 首", Modifier.weight(1f))
            if (labels) {
                Pill("播放所选", R.PlayArrow, strong = true) { play() }
                Pill("下一首播放", R.SkipNext) { queue(true) }
                Pill("加入队列", R.AddToQueue) { queue(false) }
            } else {
                Glyph(R.PlayArrow, "播放所选") { play() }
                Glyph(R.AddToQueue, "加入队列") { queue(false) }
            }
            AddTracksMenu(::songs) { r.selected.complete(snapshot) }
            var more by remember { mutableStateOf(false) }
            Box {
                Pill("更多", R.ExpandMore) { more = true }
                CodaMenu(more, { more = false }, Modifier.heightIn(max = 320.dp)) {
                    if (!labels) Menu("下一首播放", R.SkipNext) { more = false; queue(true) }
                    Menu("加入本地喜欢", R.Star) {
                        more = false
                        batch(songs()) { library.favorite(it, true) }
                    }
                    Menu("从本地喜欢移除", R.StarBorder) {
                        more = false
                        batch(songs()) { library.favorite(it, false) }
                    }
                    if (snapshot.values.any { it.sourceId != "local" }) Menu("下载在线歌曲", R.Download) {
                        more = false
                        requestDownloads(songs().filter { it.sourceId != "local" })
                    }
                    if (r.page == Page.Playlist) Menu("从歌单移除", R.RemoveCircleOutline) {
                        more = false
                        val items = songs()
                        ask("从歌单移除 ${items.size} 首歌曲？", "只从当前歌单中移除。音乐库和电脑里的文件会保留。",
                            confirm = "移除", destructive = true) { batch(items) { library.remove(r.id, it) } }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Session.AddTracksMenu(songs: () -> List<Song>, added: () -> Unit = {}) {
    var open by remember { mutableStateOf(false) }
    Box {
        Glyph(Mirror.PlaylistAdd, "加入歌单") { open = true }
        CodaMenu(open, { open = false }, Modifier.heightIn(max = 380.dp)) {
            val lists by library.state.collectAsState()
            Menu("新建歌单", R.Add) { open = false; create(songs(), added) }
            for (list in lists.playlists) Menu(list.name) {
                open = false
                val items = songs()
                work("已加入歌单") { library.add(list.id, items); added() }
            }
        }
    }
}

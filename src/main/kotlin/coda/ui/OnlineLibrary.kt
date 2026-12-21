// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 AggregateLibrarySections, adapted to the plugin catalog.
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.core.*
import coda.online.editablePlaylist
import coda.online.sections
import org.json.JSONObject
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

internal fun String?.jsonObjectOrNull(): JSONObject? =
    this?.let { runCatching { JSONObject(it) }.getOrNull() }

// Three stable buckets. Parsing both playlists for every comparison used to
// dominate the first render of a large account's grid.
internal fun libraryOrder(entries: List<Entry>, job: Job? = null): List<Entry> {
    if (entries.size < 2) return entries
    val liked = ArrayList<Entry>()
    val mine = ArrayList<Entry>()
    val rest = ArrayList<Entry>()
    for (entry in entries) {
        job?.ensureActive()
        when {
            entry.raw?.contains("\"isLiked\"") == true && entry.raw.jsonObjectOrNull()?.optBoolean("isLiked") == true -> liked.add(entry)
            entry.editablePlaylist() -> mine.add(entry)
            else -> rest.add(entry)
        }
    }
    return liked + mine + rest
}

// The grid, platform browser and Cover Flow share each account's paged route request.
@Composable
internal fun Session.libraryRequests(accounts: List<Source>, members: List<String>): Map<String, List<Pair<Source, Request>>> {
    val owner = route
    return members.associateWith { member ->
        accounts.filter { member in it.members }.map { source ->
            val id = listOf(source, member, refresh)
            source to key(id) { request(owner, id) { online.browse(source.id, member, it) } }
        }
    }
}

// Match CollectionsView. A single source always keeps its own cover, IDs and metadata.
// The album shelf, collection grid and Cover Flow share the same conservative grouping.
@Composable
internal fun rememberCollectionEntries(requests: List<Pair<Source, Request>>): SearchCatalog? {
    val sources = requests.associate { it.first.id to it.first }
    val pages = requests.map { it.second.entryPages }
    return rememberLibraryContent(requests.sumOf { it.second.page.entries.size }, sources, pages) { job ->
        searchCatalog(pages, sources, job)
    }
}

@Composable
internal fun Session.onlineLibrarySections(): LazyListScope.() -> Unit {
    val registry by online.state.collectAsState()
    val accounts = aggregate(registry.sources).filter { !it.account.isNullOrBlank() }
    val names = accounts.associate { it.id to it.name }
    val owner = route
    val columns = rememberCatalogColumns(owner.scroll).coerceAtLeast(if (compactWindow) 2 else 1)
    var grouped by remember { mutableStateOf(prefs.get("libraryPlaylistLayout", "merged") == "byPlatform") }
    var order by remember { mutableStateOf(readPlaylistOrder(prefs)) }
    var editing by remember(accounts) { mutableStateOf<List<Entry>?>(null) }
    editing?.let { rows ->
        PlaylistOrderSheet(rows, names, { editing = null }) { keys ->
            savePlaylistOrder(prefs, keys)
            order = keys
        }
    }
    val catalog = libraryRequests(accounts, listOf("getUserPlaylists", "getUserAlbums"))
    val albums = rememberCollectionEntries(catalog.getValue("getUserAlbums"))
    val playlists = catalog.getValue("getUserPlaylists").map { it.second.page.entries }
    val snapshot = rememberLibraryContent(playlists.sumOf { it.size }, playlists, order) { job ->
        val ordered = applyPlaylistOrder(libraryOrder(playlists.flatten(), job), order, job)
        ordered to ordered.groupBy { it.sourceId }
    }
    val ordered = snapshot?.first.orEmpty()
    return {
        for ((member, requests) in catalog) {
            if (requests.isEmpty()) continue
            val lists = member == "getUserPlaylists"
            val sources = requests.map { it.first }
            item("header:$member") {
                Bar {
                    if (!lists) Title(sections.getValue(member), Modifier.weight(1f), 19)
                    else {
                        Box {
                            var open by remember { mutableStateOf(false) }
                            Pill("排序", R.SwapVert) { open = true }
                            CodaMenu(open, { open = false }) {
                                fun layout(byPlatform: Boolean) {
                                    open = false
                                    grouped = byPlatform
                                    prefs.put("libraryPlaylistLayout", if (byPlatform) "byPlatform" else "merged")
                                }
                                Menu("合并显示", if (!grouped) R.Check else null) { layout(false) }
                                Menu("按平台分组", if (grouped) R.Check else null) { layout(true) }
                                androidx.compose.material3.HorizontalDivider()
                                Menu("调整歌单顺序…", R.SwapVert, enabled = ordered.size > 1) {
                                    open = false
                                    editing = ordered
                                }
                            }
                        }
                        Caption(if (snapshot == null) "正在整理歌单…" else "${ordered.size} 个歌单", Modifier.weight(1f))
                        val creators = sources.filter { "createPlaylist" in it.members }
                        if (creators.isNotEmpty()) Choices("新建歌单", creators.map { src -> src.name to {
                            ask("在「${src.name}」新建私人歌单", initial = "") { name ->
                                work("已创建歌单") {
                                    check(src in online.state.value.sources) { "账户已变化" }
                                    online.createFavoriteTarget(src.id, name, true, src.account.orEmpty())
                                    refresh++
                                }
                            }
                        } }, R.Add)
                    }
                }
            }
            val rows = if (grouped && lists) requests.map { listOf(it) } else listOf(requests)
            for (row in rows) {
                val id = member to row.map { it.first.id }
                val entries = when {
                    !lists -> albums?.cards.orEmpty()
                    grouped -> snapshot?.second?.get(row.single().first.id).orEmpty()
                    else -> ordered
                }
                val rail = !lists || grouped
                val state = owner.scrolls.getOrPut(id) { LazyListState() }
                item("shelf" to id) {
                    Bar {
                        if (row.size == 1) {
                            val source = row.single().first
                            Line(source.name, Modifier.weight(1f))
                            Glyph(R.ChevronRight, "查看全部") { go(Page.Detail, source.id, member = member) }
                        } else {
                            Choices("查看全部", row.map { (source, _) ->
                                source.name to { go(Page.Detail, source.id, member = member) }
                            })
                            Spacer(Modifier.weight(1f))
                        }
                        if (rail && (state.canScrollForward || state.canScrollBackward)) Arrows(state)
                    }
                    if (!lists) PreviewEntries(entries, state, badges = names, versions = albums?.versions.orEmpty())
                    else if (grouped) {
                        LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(16.dp),
                            contentPadding = PaddingValues(vertical = 10.dp)) {
                            items(entries, key = { it.orderKey }) { PlaylistCard(it, null, 178.dp) }
                        }
                        if (state.canScrollForward || state.canScrollBackward)
                            androidx.compose.foundation.HorizontalScrollbar(
                                androidx.compose.foundation.rememberScrollbarAdapter(state), Modifier.fillMaxWidth())
                    }
                }
                if (!rail) {
                    val count = columns
                    items((entries.size + count - 1) / count, key = { "grid" to entries[it * count].orderKey }) { rowIndex ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), Arrangement.spacedBy(16.dp)) {
                            repeat(count) { col ->
                                val entry = entries.getOrNull(rowIndex * count + col)
                                if (compactWindow) BoxWithConstraints(Modifier.weight(1f)) {
                                    if (entry != null) PlaylistCard(entry, names[entry.sourceId].takeIf { sources.size > 1 }, maxWidth)
                                } else if (entry != null) {
                                    PlaylistCard(entry, names[entry.sourceId].takeIf { sources.size > 1 }, 178.dp)
                                }
                            }
                        }
                    }
                }
                item("status" to id) {
                    row.forEach { (source, response) ->
                        when {
                            response.loading -> Caption(source.name + " · 正在载入…")
                            response.error != null -> Bar {
                                Caption(source.name + " · " + response.error, Modifier.weight(1f))
                                Pill("重试", R.Refresh) { response.more() }
                            }
                            response.page.more -> Pill("加载更多 · " + source.name) { response.more() }
                            response.page.entries.isEmpty() -> Caption(source.name + if (lists) " · 暂无歌单" else " · 暂无专辑")
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                }
            }
        }
    }
}

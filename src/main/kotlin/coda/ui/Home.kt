// SPDX-License-Identifier: AGPL-3.0-or-later
// Desktop layout follows Coda 0.1.7 AggregateHomeView and FeaturedCard.
package coda.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.online.sections
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private class Module(val source: Source, val member: String, val result: Request) {
    val title get() = sections.getValue(member)
}

// Dynamic recommendations can change on every request. Preserve the exact item list
// behind a header or featured card, including the provider's next offset and retries.
internal fun recommendationDetail(source: Source, member: String, revision: Int, result: Request) =
    Route(Page.Detail, source.id, member = member).also {
        it.cached[listOf(revision, source, member, "")] = result
    }

private class Feature(val module: Module, val entry: Entry? = null) {
    val song = entry?.let {
        Song(it.sourceId, it.id, it.title, cover = it.cover, raw = it.raw, kind = it.category.name,
            accountId = it.accountId, installation = it.installation)
    } ?: module.result.page.songs.firstOrNull { !it.cover.isNullOrBlank() } ?: module.result.page.songs.first()
}

// AggregateProviderHome.songSlots suppresses a redundant module as a whole. Partial
// overlap must not change the playback order or remove tracks from a different list.
internal class HomeSongShelves {
    private val shown = mutableListOf<Set<String>>()

    fun include(songs: List<Song>): List<Song> {
        val tracks = songs.distinctBy { it.key }
        if (tracks.isEmpty()) return emptyList()
        val keys = tracks.mapTo(hashSetOf()) { it.key }
        if (shown.any { earlier -> keys.count { it in earlier } * 2 >= keys.size }) return emptyList()
        shown.add(keys)
        return tracks
    }
}

internal fun featuredArtists(songs: List<Song>): String {
    val names = songs.asSequence().flatMap { it.artist.split(" / ") }.map(String::trim)
        .filter(String::isNotEmpty).distinct().take(7).toList()
    return names.take(6).joinToString("、") + if (names.size > 6) "以及其他" else ""
}

private enum class HomeGroup { Scenes, Songs, Playlists, Albums, Artists }

private val homeGroups = linkedMapOf(
    "getListeningScenes" to HomeGroup.Scenes,
    "getDailySongs" to HomeGroup.Songs,
    "getPersonalFm" to HomeGroup.Songs,
    "getHomeFeed" to HomeGroup.Songs,
    "getRecommendedSongs" to HomeGroup.Songs,
    "getHomeSongs" to HomeGroup.Songs,
    "getRecommendedCollections" to HomeGroup.Playlists,
    "getDailyCollections" to HomeGroup.Playlists,
    "getRadarPlaylists" to HomeGroup.Playlists,
    "getHighQualityPlaylists" to HomeGroup.Playlists,
    "getCategoryPlaylists" to HomeGroup.Playlists,
    "getToplists" to HomeGroup.Playlists,
    "getShelves" to HomeGroup.Playlists,
    "getNewAlbums" to HomeGroup.Albums,
    "getTopArtists" to HomeGroup.Artists,
)

private class Slot(val source: Source, val member: String, val featured: Boolean) {
    val group = homeGroups.getValue(member)
}

internal val personalRecommendations = setOf("getPersonalFm", "getDailySongs", "getRadarPlaylists")

private fun Source.slots(): List<Slot> {
    val names = homeGroups.keys.filter {
        if (it == "getShelves") canBrowseShelves && ("getShelves" in members || "getRecommendedCollections" !in members)
        else it in members && (it !in personalRecommendations || !account.isNullOrBlank()) &&
            (it != "getListeningScenes" || "getSceneFeed" in members)
    }
    val firstSongs = names.firstOrNull { homeGroups[it] == HomeGroup.Songs }
    val firstLists = names.firstOrNull { homeGroups[it] == HomeGroup.Playlists }
    return names.map { Slot(this, it, it == firstSongs || it == firstLists || it in setOf("getPersonalFm", "getHomeFeed", "getRadarPlaylists")) }
}

internal enum class HomeAction { Plugins, Search, Participate, None }

// Search, private library and match-only sources cannot supply a recommendation feed.
internal fun homeAction(sources: List<Source>, participating: List<Source>): HomeAction {
    val usable = sources.filterNot { it.matchOnly }
    return when {
        participating.any { !it.matchOnly && it.slots().isNotEmpty() } -> HomeAction.None
        usable.any { it.problem == null && it.slots().isNotEmpty() } -> HomeAction.Participate
        usable.any { it.problem == null && it.canSearch() } -> HomeAction.Search
        usable.isEmpty() -> HomeAction.Plugins
        else -> HomeAction.None
    }
}

internal fun <T> interleave(groups: List<List<T>>): List<T> = buildList {
    repeat(groups.maxOfOrNull { it.size } ?: 0) { i ->
        groups.forEach { if (i in it.indices) add(it[i]) }
    }
}

// Preserve pending positions while the user's platforms answer independently.
private fun features(modules: List<Module>): List<Feature?> = interleave(modules.groupBy { it.source.id }.values.map { group ->
    val mixes = group.filter { it.member in setOf("getDailySongs", "getPersonalFm") }
    val songs = mixes.ifEmpty { group.filter { it.member != "getHomeFeed" && homeGroups[it.member] == HomeGroup.Songs }.take(1) }
    val mix = buildList<Feature?> {
        for (module in songs) {
            if (module.result.page.songs.isNotEmpty()) add(Feature(module))
            else if (module.result.loading) add(null)
        }
    }
    val radar = group.find { it.member == "getRadarPlaylists" }
    val lists = group.filter { it.member == "getHomeFeed" || homeGroups[it.member] == HomeGroup.Playlists }
    val covers = buildList<Feature?> {
        if (radar?.result?.loading != true) {
            lists.sortedBy { it !== radar }.flatMap { module ->
                module.result.page.entries.filter { it.category == Category.PLAYLIST }
                    .take(if (module === radar) 3 else 4).map { Feature(module, it) }
            }.distinctBy { it.entry!!.id }.take(4).forEach { add(it) }
        }
        if (lists.any { it.result.loading }) while (size < 4) add(null)
    }
    interleave(listOf(mix, covers))
})

@Composable
internal fun Session.Home(data: CollectionState) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        HomeFeed(data, short = maxHeight <= 350.dp)
    }
}

@Composable
private fun Session.HomeFeed(data: CollectionState, short: Boolean) {
    val services by online.state.collectAsState()
    val available = aggregate(services.sources).filter { source -> source.canBrowseShelves || source.members.any { it in sections } }
    val gate = remember { Semaphore(4) }
    val slots = remember(available, refresh) {
        available.filter { it.problem == null }.flatMap { it.slots() }
    }
    // Restore loaded sections before measuring the list. Replacing them with placeholders
    // on Back would shift the scroll anchor and change duplicate filtering across sections.
    val started = remember(route, slots) {
        mutableStateMapOf<Slot, Boolean>().apply {
            for (slot in slots) if (listOf(slot.source, slot.member, refresh) in route.cached) put(slot, true)
        }
    }
    val modules = slots.filter { it.featured || started[it] == true }.associateWith { slot ->
        val id = listOf(slot.source, slot.member, refresh)
        val result = key(id) {
            request(route, id) { gate.withPermit { online.browse(slot.source.id, slot.member, it) } }
        }
        Module(slot.source, slot.member, result)
    }
    val featured = features(modules.filterKeys { it.featured }.values.toList())
    val loading = modules.values.any { it.result.loading }
    val none = modules.size == slots.size && !loading && modules.values.none {
        it.result.page.entries.isNotEmpty() || it.result.page.songs.isNotEmpty()
    }
    val recent = remember(none, data.history) {
        if (none) data.history.asSequence().distinctBy { it.key }.take(8).toList() else emptyList()
    }
    val fresh = remember(none, data.local, recent) {
        if (!none) emptyList() else {
            val played = recent.mapTo(hashSetOf()) { it.key }
            data.local.asReversed().asSequence().filterNot { it.key in played }.take(8).toList()
        }
    }
    Feed(route.scroll) {
        if (!compactWindow || nav.canPop || modules.isNotEmpty()) item {
            Bar {
                if (!compactWindow || nav.canPop) Title("推荐", Modifier.weight(1f), if (short) 23 else 28)
                else Spacer(Modifier.weight(1f))
                if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                if (modules.isNotEmpty()) Glyph(R.Refresh, "刷新推荐", enabled = !loading) { refresh++ }
            }
        }
        if (featured.isNotEmpty()) item("featured") { FeaturedRow(featured) }
        val seenEntries = featured.filterNotNull().mapNotNullTo(hashSetOf()) { card ->
            card.entry?.let { Triple(it.sourceId, it.category, it.id) }
        }
        val seenSongs = HomeSongShelves()
        modules.values.filter { it.member == "getDailySongs" }.forEach { seenSongs.include(it.result.page.songs) }
        for (group in HomeGroup.entries) for (slot in slots) {
            // A single feed response can contain both tracks and collections.
            val mixed = slot.member == "getHomeFeed" && group == HomeGroup.Playlists
            if (!mixed && group != slot.group) continue
            val module = modules[slot]
            val result = module?.result
            val key = Triple(slot.source.id, slot.member, group)
            if (result == null || result.loading && result.page.songs.isEmpty() && result.page.entries.isEmpty()) {
                if (!mixed) item(key) {
                    LaunchedEffect(slot) { started[slot] = true }
                    Caption(slot.source.name + " · 正在加载" + sections.getValue(slot.member),
                        Modifier.padding(top = 24.dp, bottom = 8.dp), 13)
                    LoadingRail(when (group) {
                        HomeGroup.Songs -> 0
                        HomeGroup.Scenes -> 104
                        else -> 178
                    })
                }
                continue
            }
            if (slot.member == "getHomeFeed" && result.error == null) {
                if (!mixed && result.page.description.isNotBlank()) item(key) {
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Icon(R.Info, null, Modifier.size(15.dp), colors.onSurfaceVariant)
                        Caption(result.page.description, Modifier.weight(1f), 12)
                        if (slot.source.account.isNullOrBlank()) Pill("管理账户", R.AccountCircle) { go(Page.Account, slot.source.id) }
                        Glyph(R.Refresh, "重试未加载的推荐", size = 17, hit = 30, enabled = !loading) { refresh++ }
                    }
                }
                for (block in result.page.homeBlocks) {
                    val songs = if (!mixed) seenSongs.include(block.songs) else emptyList()
                    val entries = if (mixed) block.entries.filter { seenEntries.add(Triple(it.sourceId, it.category, it.id)) }
                        else emptyList()
                    if (songs.isEmpty() && entries.isEmpty()) continue
                    val blockKey = key to block.slot
                    item(blockKey) {
                        val rail = route.scrolls.getOrPut(blockKey) { LazyListState() }
                        Spacer(Modifier.height(26.dp))
                        Bar {
                            val provider = slot.source
                            PlatformMark(provider,22)
                            ShelfHeading(block.title,Modifier.weight(1f)) {
                                val target = Route(Page.Detail, slot.source.id, member = slot.member)
                                target.filter = block.slot
                                // The atomic feed may change between calls. Open the exact slice the user clicked.
                                target.cached[listOf(refresh, slot.source, slot.member, block.slot)] = Request().apply {
                                    page = coda.core.Page(block.title, songs = block.songs, entries = block.entries)
                                    this.loading = false
                                }
                                nav.push(target)
                            }
                            if (rail.canScrollForward || rail.canScrollBackward) Arrows(rail)
                        }
                        if (entries.isNotEmpty()) PreviewEntries(entries, rail)
                        else SongRail(songs, state = rail)
                    }
                }
                continue
            }
            val error = result.error.takeUnless { mixed }
            val songs = if (group == HomeGroup.Songs && slot.member !in setOf("getDailySongs", "getPersonalFm"))
                seenSongs.include(result.page.songs)
                else emptyList()
            val entries = if (group == HomeGroup.Songs) emptyList() else
                result.page.entries.asSequence().filter { seenEntries.add(Triple(it.sourceId, it.category, it.id)) }
                    .toList()
            if (error == null && entries.isEmpty() && songs.isEmpty()) continue
            item(key) {
                Spacer(Modifier.height(26.dp))
                val rail = route.scrolls.getOrPut(key) { LazyListState() }
                Bar {
                    val provider = module.source
                    val title = if (mixed) "推荐歌单" else module.title
                    PlatformMark(provider,22)
                    if (error != null) Title(title,Modifier.weight(1f),22)
                    else ShelfHeading(title,Modifier.weight(1f)) {
                        nav.push(recommendationDetail(provider, module.member, refresh, result))
                    }
                    if (rail.canScrollForward || rail.canScrollBackward) Arrows(rail)
                    if (result.loading) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    else if (result.page.more && error == null) Glyph(R.AddCircleOutline, "加载下一页") { result.more() }
                    if (error != null) {
                        RecoveryAction(result, provider)
                        Pill("重试", R.Refresh) { result.more() }
                    }
                }
                if (error != null) Caption(error)
                else if (slot.member == "getRecommendedCollections" && result.page.description.isNotBlank())
                    Caption(result.page.description)
                if (result.canAutoPage && !mixed) {
                    ShelfPaging(rail, result.round) { result.more() }
                }
                if (entries.isNotEmpty()) {
                    if (group == HomeGroup.Scenes) SceneShelf(entries, rail)
                    else PreviewEntries(entries, rail)
                }
                SongRail(songs, state = rail)
            }
        }
        if (none) item {
            val action = homeAction(services.sources, available)
            if (action == HomeAction.Participate) {
                Bar {
                    Caption("选择参与推荐的平台", Modifier.weight(1f), size = 13)
                    AccountSwitcher()
                }
            }
            LocalGuide(data, action, services.platformStep(), short)
        }
        available.filter { it.problem != null || it.slots().isEmpty() }.forEach { source -> item { Shelf(source) } }
        if (recent.isNotEmpty()) {
            item {
                Spacer(Modifier.height(20.dp))
                Bar {
                    ShelfHeading("继续聆听",size = 19) { go(Page.History) }
                }
            }
            item { SongRail(recent, state = route.scrolls.getOrPut("recent") { LazyListState() }) }
        }
        if (fresh.isNotEmpty()) {
            item {
                Spacer(Modifier.height(20.dp))
                Bar {
                    ShelfHeading("新加入的音乐",size = 19) { go(Page.Library) }
                }
            }
            item { SongRail(fresh, state = route.scrolls.getOrPut("fresh") { LazyListState() }) }
        }
    }
}

@Composable
private fun Session.LocalGuide(data: CollectionState, action: HomeAction, step: PlatformStep, short: Boolean) {
    val local = data.local
    val search = action == HomeAction.Search
    val showOnline = search || action == HomeAction.Plugins
    val title = if (search) "在线搜索" else "在线音乐"
    val detail = when {
        search -> "在探索中查找音乐，或选择来源。"
        step.page == Page.PluginIndexes -> "先选常用平台，安装插件后就能搜歌。"
        else -> "打开已安装的插件，启用音乐平台。"
    }
    val icon = if (search) R.Search else R.Extension
    val openOnline: () -> Unit = {
        if (search) runCommand(Command.Search) else go(step.page)
    }
    val button = if (search) "前往探索" else step.label
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = if (short) 8.dp else 14.dp)) {
        if (short && maxWidth in 438.dp..729.dp) {
            ContentGroup {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    ContentMark(R.LibraryMusic, 34)
                    Column(Modifier.weight(1f)) {
                        Title("本地音乐", size = 15)
                        Caption(when {
                            data.scanning -> "正在扫描音乐文件…"
                            local.isEmpty() -> "也可直接拖入音乐文件"
                            else -> "${local.size} 首歌曲"
                        })
                    }
                    if (local.isEmpty()) ImportButtons(data.scanning)
                    else {
                        Pill("随机播放", R.Shuffle, strong = true) { playFromRoute(local.shuffled(), radio = false) }
                        Pill("音乐库") { go(Page.Library) }
                    }
                }
                if (showOnline) {
                    HorizontalDivider(color = colors.outlineVariant)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        ContentMark(icon, 34)
                        Column(Modifier.weight(1f)) {
                            Title(title, size = 15)
                            Caption(detail)
                        }
                        Pill(button) { openOnline() }
                    }
                }
            }
            return@BoxWithConstraints
        }
        val wide = maxWidth >= 730.dp && showOnline
        val localPanel: @Composable () -> Unit = {
            ContentGroup {
                Column(Modifier.padding(if (wide) 20.dp else 14.dp), Arrangement.spacedBy(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (local.isEmpty()) ContentMark(R.LibraryMusic, 44)
                        else Cover(local.last(), Modifier.size(44.dp), thumbnail = 44.dp)
                        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                            Title("本地音乐", size = 17)
                            Caption(when {
                                data.scanning -> "正在扫描音乐文件…"
                                local.isEmpty() -> "拖入音乐文件或文件夹，即可离线聆听。"
                                else -> "音乐库中有 ${local.size} 首歌曲"
                            })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (local.isEmpty()) ImportButtons(data.scanning)
                        else {
                            Pill("随机播放", R.Shuffle, strong = true) { playFromRoute(local.shuffled(), radio = false) }
                            Pill("打开音乐库", R.LibraryMusic) { go(Page.Library) }
                        }
                    }
                    if (data.scanning) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        val remotePanel: @Composable () -> Unit = {
            ContentGroup {
                Column(Modifier.padding(if (wide) 20.dp else 14.dp), Arrangement.spacedBy(14.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        ContentMark(icon, 44)
                        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                            Title(title, size = 17)
                            Caption(detail)
                        }
                        if (!wide) Pill(button) { openOnline() }
                    }
                    if (wide) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill(button, icon) { openOnline() }
                        if (!search && step.page == Page.PluginIndexes) Pill("已有插件包", R.FileOpen) { go(Page.Plugins) }
                        else Pill("平台账户", R.AccountCircle) { go(Page.Account) }
                    }
                }
            }
        }
        if (wide) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.weight(1f)) { localPanel() }
            Box(Modifier.weight(1f)) { remotePanel() }
        } else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            localPanel()
            if (showOnline) remotePanel()
        }
    }
}

@Composable
internal fun LoadingRail(side: Int = 178, searchResults: Boolean = false) {
    // Reserve the same space as SongRail / PreviewEntries. A late song response
    // should not push an artist card away from the pointer.
    val rows = when (side) { 0 -> if (searchResults) 5 else 3; 104 -> 4; 250 -> 1; else -> if (searchResults) 1 else 2 }
    if (side == 0) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(24.dp), userScrollEnabled = false,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "正在加载歌曲" }) {
            items(5) {
                Column(Modifier.width(357.dp)) {
                    repeat(rows) { i ->
                        val tint = colors.onSurface.copy(.065f)
                        Row(Modifier.height(56.dp).padding(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(44.dp).background(tint, small))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.fillMaxWidth(if (i % 2 == 0) .7f else .56f).height(12.dp).background(tint, small))
                                Box(Modifier.fillMaxWidth(.42f).height(9.dp).background(tint, small))
                            }
                        }
                    }
                }
            }
        }
        return
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(if (searchResults) 16.dp else 12.dp), userScrollEnabled = false,
        modifier = Modifier.semantics { contentDescription = "正在加载" },
        contentPadding = PaddingValues(vertical = if (searchResults) 10.dp else 0.dp)) {
        items(6) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                repeat(rows) {
                    val tint = colors.onSurface.copy(.055f)
                    Box(Modifier.size(side.dp, if (side == 250) 334.dp else side.dp)
                        .background(tint, if (side >= 178) featuredShape else panelShape))
                    if (searchResults) {
                        Box(Modifier.width((side * .62f).dp).height(13.dp).align(Alignment.CenterHorizontally).background(tint, small))
                        if (side >= 178) Spacer(Modifier.height(7.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.SceneShelf(entries: List<Entry>, state: LazyListState) {
    LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(vertical = 10.dp)) {
        items(entries.chunked(4)) { column ->
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                column.forEach { scene ->
                    val color = Color.hsl((scene.id.hashCode() and 0xffff) % 360f, .50f, .39f)
                    ContentMenu(scene, { listOf("打开场景" to { go(Page.Detail, scene.sourceId, entry = scene) },
                        "播放" to { playEntry(scene) }) }) {
                        Column(Modifier.size(104.dp).clip(panelShape).background(Brush.linearGradient(
                            listOf(color, Color.Black.copy(.32f).compositeOver(color))))
                            .contentAction { playEntry(scene) }.padding(11.dp), Arrangement.SpaceBetween) {
                            if (scene.cover != null) Cover(scene.artwork(), Modifier.size(34.dp), thumbnail = 34.dp)
                            else Icon(R.GraphicEq, null, Modifier.size(30.dp), Color.White)
                            Text(scene.title, color = Color.White, fontSize = 14.sp, lineHeight = 18.sp,
                                fontWeight = FontWeight.SemiBold, maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

/** Offset counts provider rows, including overlap. A complete playlist preserves every slot. */
internal class EntryPages(private val entry: Entry) {
    var offset = 0
        private set
    var more = true
        private set
    private var rounds = 0
    private val seen = hashSetOf<String>()
    suspend fun next(read: suspend (Int) -> coda.core.Page): List<Song> {
        currentCoroutineContext().ensureActive()
        check(more && ++rounds <= 250 && offset < 12_500) { "已达连续载入上限，请重新打开详情" }
        val page = read(offset)
        currentCoroutineContext().ensureActive()
        check(page.songs.all { it.sourceId == entry.sourceId && it.accountId == entry.accountId }) { "来源或账户已变化" }
        val fresh = if (entry.category == Category.PLAYLIST && offset == 0 && !page.more) page.songs
            else page.songs.filter { seen.add(it.key) }
        check(fresh.isNotEmpty() || !page.more && page.songs.isEmpty()) { "来源重复返回同一页或未提供后续歌曲" }
        offset += page.songs.size
        more = page.more
        return fresh
    }
}

internal fun Session.playEntry(entry: Entry) {
    val owner = route
    val flowRevision = refresh.takeIf { !compactWindow && owner.canFlow() && (owner.flowOverride ?: flowDefault) }
    val previous = player.state.value.currentId
    loadForPlayback(entry) {
        val account = app.transferIdentity(entry.sourceId)
        check(account.third == entry.accountId) { "账户已变化，请刷新" }
        val pages = EntryPages(entry)
        val scene = if (entry.category == Category.SCENE) coda.online.SceneContinuation() else null
        suspend fun read(offset: Int): coda.core.Page {
            check(account == app.transferIdentity(entry.sourceId)) { "来源已变化，请刷新" }
            val page = if (scene == null) online.detail(entry, offset)
                else withContext(scene) { online.detail(entry, offset) }
            check(account == app.transferIdentity(entry.sourceId)) { "来源已变化，请刷新" }
            return page
        }
        val tracks = mutableListOf<Song>()
        do {
            tracks += pages.next(::read)
            currentCoroutineContext().ensureActive()
            if (route !== owner || player.state.value.currentId != previous) return@loadForPlayback
        } while (pages.more && scene == null)
        if (tracks.isEmpty()) {
            notify("此栏目暂时没有可播放的歌曲")
            return@loadForPlayback
        }
        val controller = player
        if (flowRevision != null && flowRevision == refresh && !pages.more && account == app.transferIdentity(entry.sourceId))
            owner.cacheFlowPlayback(entry, flowRevision, tracks)
        controller.play(tracks)
        if (!pages.more || scene == null) return@loadForPlayback
        // Scene feeds may never end. Refill close to the tail and never attach pages to a replacement queue.
        accountScope.launch {
            try {
                val initial = withTimeoutOrNull(10_000) { controller.state.first { it.currentId != previous } }
                    ?: return@launch
                if (initial.song?.key != tracks.first().key || initial.queue.size != tracks.size) return@launch
                var tail = initial.queue.lastOrNull()?.id ?: return@launch
                while (pages.more) {
                    val ready = controller.state.first { state ->
                        state.queue.lastOrNull()?.id != tail || state.radioSource != null ||
                            state.queue.takeLast(3).any { it.id == state.currentId }
                    }
                    if (ready.queue.lastOrNull()?.id != tail || ready.radioSource != null) return@launch
                    val songs = pages.next(::read)
                    if (songs.isEmpty() || controller.state.value.queue.lastOrNull()?.id != tail) return@launch
                    controller.appendScene(tail, songs)
                    val after = withTimeoutOrNull(10_000) { controller.state.first { it.queue.lastOrNull()?.id != tail } }
                        ?: return@launch
                    val previousSize = after.queue.size - songs.size
                    if (previousSize < 1 || after.queue[previousSize - 1].id != tail ||
                        after.queue.last().song.key != songs.last().key) return@launch
                    tail = after.queue.last().id
                }
            } catch (failure: Exception) {
                ensureActive()
                notify("场景续播已停止 · " + safeError(failure))
            }
        }
    }
}

private val featuredShape = RoundedCornerShape(22.dp)

@Composable
private fun Session.FeaturedRow(cards: List<Feature?>) {
    val state = route.scrolls.getOrPut("featured") { LazyListState() }
    Spacer(Modifier.height(16.dp))
    Bar {
        Title("专属精选推荐", Modifier.weight(1f), 22)
        if (state.canScrollForward || state.canScrollBackward) Arrows(state)
    }
    LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 6.dp)) {
        items(cards) { card ->
            if (card == null) Box(Modifier.size(featuredSize).background(colors.onSurface.copy(.06f), featuredShape)
                .semantics { contentDescription = "正在加载推荐卡片" })
            else key(card.module.source.id, card.module.member, card.entry?.id) { FeaturedCard(card) }
        }
    }
}

@Composable
private fun Session.FeaturedCard(card: Feature) {
    val module = card.module
    val entry = card.entry
    val radio = module.member == "getPersonalFm"
    val title = entry?.title ?: module.title
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val keyboard by interaction.collectIsFocusedAsState()
    val provider = module.source
    val mark = platformMarks.declaration(provider)
    val tint = mark.paletteColor(2, colors.primary)
    val loading = entry != null && pendingEntry == entry
    val reveal by detailProgress(if (hover || keyboard || loading) 1f else 0f, 145)
    val scale by if (!detailMotion) rememberUpdatedState(1f) else animateFloatAsState(if (pressed) .97f else if (hover) 1.012f else 1f,
        spring(dampingRatio = .86f, stiffness = 520f))
    fun play() {
        val controller = player
        when {
            entry != null -> playEntry(entry)
            radio -> {
                cancelEntryPlayback()
                controller.radio(module.result.page.songs, 0)
            }
            else -> playFromRoute(module.result.page.songs)
        }
    }
    fun open() {
        if (entry != null) go(Page.Detail, entry.sourceId, entry = entry)
        else nav.push(recommendationDetail(module.source, module.member, refresh, module.result))
    }
    ContentMenu(card.song.key, { listOf("播放" to ::play, "打开详情" to ::open) }) {
        Box(Modifier.size(featuredSize).graphicsLayer { scaleX = scale; scaleY = scale }
            .shadow(6.dp, featuredShape, ambientColor = Color.Black.copy(.14f), spotColor = Color.Black.copy(.14f))
            .clip(featuredShape).background(tint).contentAction(interaction = interaction) {
                if (radio) play() else open()
            }) {
            FeaturedArtwork(card.song)
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                0f to Color.Black.copy(.22f), .24f to Color.Transparent,
                .55f to Color.Transparent, 1f to Color.Black.copy(.42f))))
            Row(Modifier.align(Alignment.TopEnd).padding(top = 17.dp, end = 16.dp)
                .graphicsLayer { alpha = 1f - reveal }, Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                PlatformMark(provider,20,Color.White)
                Text(provider.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium.copy(shadow = Shadow(Color.Black.copy(.45f), Offset.Zero, 4f)))
            }
            if (reveal > .001f) Box(Modifier.align(Alignment.TopEnd).padding(9.dp)
                .graphicsLayer { alpha = reveal; scaleX = .7f + .3f * reveal; scaleY = scaleX }
                .shadow(4.dp, CircleShape).background(Color.White, CircleShape).size(36.dp), Alignment.Center) {
                CompositionLocalProvider(LocalContentColor provides tint) {
                    if (loading) CircularProgressIndicator(Modifier.size(16.dp), color = tint, strokeWidth = 2.dp)
                    else Glyph(R.PlayArrow, "播放$title", size = 21, hit = 36, onClick = ::play)
                }
            }
            Column(Modifier.fillMaxWidth().align(Alignment.BottomStart).padding(16.dp),
                Arrangement.spacedBy(2.dp)) {
                val radar = module.member == "getRadarPlaylists"
                Line(when {
                    radio -> "连续推荐"
                    radar -> "专属雷达"
                    entry == null -> "专属推荐"
                    else -> "推荐歌单"
                }, size = 13, color = Color.White.copy(.9f))
                Line(title, size = 17, weight = FontWeight.SemiBold, color = Color.White)
                val detail = when {
                    radio -> "根据你的口味，一首接一首"
                    entry == null -> featuredArtists(module.result.page.songs)
                    radar && entry.subtitle.isBlank() -> "为你推荐的专属雷达"
                    else -> entry.subtitle
                }
                Line(detail.ifBlank { module.source.name }, size = 14, color = Color.White.copy(.95f))
            }
        }
    }
}

// FeaturedCard.swift keeps the full square artwork above a soft mirrored continuation.
@Composable
private fun Session.FeaturedArtwork(song: Song) {
    val art = rememberArtwork(song, FEATURED_EDGE)
    val picture = art.picture
    if (picture == null) {
        val glyph = if (art.failure == null) R.LibraryMusic else R.ErrorOutline
        Box(Modifier.size(250.dp).background(Color.White.copy(.06f)), Alignment.Center) {
            Icon(glyph, art.failure ?: "暂无封面", Modifier.size(54.dp), Color.White.copy(.55f))
        }
        return
    }
    FeaturedCover(picture)
}

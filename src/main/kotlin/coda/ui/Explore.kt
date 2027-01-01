// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.accessHelp
import coda.core.Page as ResultPage
import coda.online.CatalogCursors
import coda.online.sections
import coda.online.groupRecordings
import coda.online.RecordingGroup
import kotlinx.coroutines.*
import androidx.compose.foundation.interaction.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape

@Composable
internal fun Session.SigningServiceLink(source: Source) {
    if (source.signingIssue != null) {
        Pill("签名授权", R.VerifiedUser) { accessGuide = AccessHelp(source.signingIssue,source.id) }
    } else if (source.serviceRevision != null) {
        Pill("服务配置") { go(Page.PluginDetail, source.pluginId) }
    }
}

@Composable
internal fun Session.Shelf(source: Source) {
    val menu = remember(source.members) { sections.filterKeys { it in source.members } }
    val menuKeys = remember(menu) { menu.keys.toList() }
    Column(Modifier.padding(top = 14.dp)) {
        val state = rememberLazyListState()
        Bar {
            Title(source.name, Modifier.weight(1f), 17)
            SigningServiceLink(source)
            if (state.canScrollBackward || state.canScrollForward) Arrows(state)
        }
        source.problem?.let { Caption(it) }
        if (menu.isEmpty()) Caption("此来源未提供可浏览的栏目")
        else LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            items(menuKeys, key = { it }, contentType = { "shelf-pill" }) { id ->
                val icon = when (id) {
                    "getToplists", "getPlayRanking" -> R.Leaderboard
                    "getListeningScenes", "getPersonalFm" -> R.Radio
                    "getUserPlaylists", "getRecommendedCollections" -> Mirror.QueueMusic
                    "getCloudTracks" -> R.Cloud
                    "getUserAlbums", "getNewAlbums" -> R.Album
                    "getLikedSongs" -> R.Favorite
                    "getDailySongs" -> R.CalendarToday
                    else -> R.GraphicEq
                }
                val signIn = id in personalRecommendations && source.account.isNullOrBlank()
                Pill(menu.getValue(id) + if (signIn) " · 登录" else "", icon, enabled = source.problem == null) {
                    if (signIn) go(Page.Account, source.id)
                    else go(Page.Detail, source.id, member = id)
                }
            }
        }
    }
}

// Same order as ExploreShelves.swift. Providers can expose named shelves or just catalog methods.
private val exploreMembers = listOf("getToplists", "getCategoryPlaylists", "getRecommendedCollections",
    "getHighQualityPlaylists", "getDailyCollections", "getRadarPlaylists")

// Coda 0.1.7 AggregateExplore.ExploreCategory: different names for a shared category.
private val exploreAliases = mapOf("国语" to "华语", "电音" to "电子", "嘻哈" to "说唱",
    "动漫" to "ACG", "老歌" to "怀旧", "官方歌单" to "官方")

// Each source owns its cursor. Mixing within each round keeps earlier columns stable.
internal fun mixedShelves(pages: List<List<List<Entry>>>, job: Job? = null): List<Entry> = buildList {
    val seen = hashSetOf<Triple<String, Category, String>>()
    repeat(pages.maxOfOrNull { it.size } ?: 0) { round ->
        val groups = pages.map { it.getOrNull(round).orEmpty() }
        repeat(groups.maxOfOrNull { it.size } ?: 0) { index ->
            job?.ensureActive()
            groups.forEach { entries ->
                val item = entries.getOrNull(index)
                if (item != null && seen.add(Triple(item.sourceId, item.category, item.id))) add(item)
            }
        }
    }
}

private data class BrowseTarget(val source: Source, val member: String, val shelf: Entry? = null)

@Composable
private fun Session.discoveryRequests(targets: List<BrowseTarget>, gate: Semaphore): List<Request> =
    targets.map { target ->
        val id = listOf(target, refresh)
        key(id) {
            request(route, id) { offset ->
                gate.withPermit {
                    if (target.shelf == null) online.browse(target.source.id, target.member, offset)
                    else online.detail(target.shelf, offset)
                }
            }
        }
    }

@Composable
private fun Session.DiscoveryRow(title: String, targets: List<BrowseTarget>, gate: Semaphore) {
    val responses = discoveryRequests(targets, gate)
    val pages = responses.map { it.entryPages }
    val entries = remember(pages) { mixedShelves(pages) }
    val loading = responses.any { it.loading }
    val more = responses.filter { it.page.more && it.error == null }
    val failed = responses.filter { it.error != null }
    val state = route.scrolls.getOrPut(targets) { LazyListState() }
    fun open(target: BrowseTarget) {
        go(Page.Detail, target.source.id, entry = target.shelf,
            member = if (target.shelf == null) target.member else "")
    }
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ShelfHeading(title,Modifier.weight(2f,fill = false)) {
                val next = route.exploreCategory(title)
                // Reuse the same provider cursors. The parent is off screen while the grid is active.
                for (target in targets) {
                    val id = listOf(target, refresh)
                    route.cached[id]?.let { next.cached[id] = it }
                }
                route.cached.forEach { (id, result) ->
                    if (id is List<*> && id.getOrNull(1) == "getShelves") next.cached[id] = result
                }
                nav.push(next)
            }
            if (targets.size > 1) Choices("按来源查看", targets.map { target -> target.source.name to { open(target) } })
            else Glyph(Mirror.OpenInNew, "打开来源栏目") { open(targets.first()) }
            if (!loading && more.isNotEmpty()) Glyph(R.AddCircleOutline, "加载下一页") {
                more.forEach { it.more() }
            }
            if (loading) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
            Spacer(Modifier.weight(1f))
            if (state.canScrollBackward || state.canScrollForward) Arrows(state)
        }
        if (entries.isNotEmpty()) {
            PreviewEntries(entries, state, badges = targets.associate { it.source.id to it.source.name })
            val automatic = more.filter { it.canAutoPage }
            if (!loading && automatic.isNotEmpty()) ShelfPaging(state, pages) {
                automatic.forEach { it.more() }
            }
        } else if (loading) LoadingRail()
        else if (failed.isEmpty() && responses.none { it.loading }) Caption("暂无内容")
        if (failed.isNotEmpty()) Bar {
            Caption(failed.first().error.orEmpty(), Modifier.weight(1f))
            RecoveryAction(failed.first(), targets[responses.indexOf(failed.first())].source)
            Pill("重试", R.Refresh) { failed.forEach { it.more() } }
        }
    }
}

internal fun Route.exploreCategory(title: String) = Route(Page.Search, member = "exploreCategory").also {
    it.filter = title
    it.platform = platform
}

private data class DiscoverySections(
    val browsing: List<Source>,
    val shelves: List<Pair<Source, Request>>,
    val groups: Map<String, List<BrowseTarget>>
)

@Composable
private fun Session.discoverySections(sources: List<Source>, discoveryGate: Semaphore): DiscoverySections {
    val r = route
    val platform = r.platform
    val browsing = if (platform.isBlank()) aggregate(sources)
        else sources.filter { it.id == platform && !it.matchOnly }
    val available = browsing.filter { it.problem == null }
    val shelves = available.filter { it.canBrowseShelves }.map { s ->
        val id = listOf(s, "getShelves", refresh)
        s to key(id) { request(r, id) { discoveryGate.withPermit { online.browse(s.id, "getShelves") } } }
    }
    val named = shelves.flatMap { (s, result) ->
        result.page.entries.map { BrowseTarget(s, "getSectionItems", it) }
    }.groupBy { target ->
        val name = target.shelf!!.title.ifBlank { "探索" }
        exploreAliases[name] ?: name
    }.mapValues { (_, targets) -> targets.distinctBy { it.source.id } }
    val groups = linkedMapOf<String, List<BrowseTarget>>()
    exploreMembers.forEach { member ->
        val title = if (member == "getCategoryPlaylists") "全部" else sections.getValue(member)
        val targets = available.filter {
            member in it.members && (member !in personalRecommendations || !it.account.isNullOrBlank())
        }.map { BrowseTarget(it, member) }
        if (targets.isNotEmpty()) groups[title] = targets
    }
    named.forEach { (title, targets) ->
        groups[title] = (targets + groups[title].orEmpty()).distinctBy { it.source.id }
    }
    return DiscoverySections(browsing, shelves, groups)
}

@Composable
private fun Session.DiscoveryGrid(sources: List<Source>, gate: Semaphore) {
    val r = route
    val (_, shelves, groups) = discoverySections(sources, gate)
    val targets = groups[r.filter].orEmpty()
    val responses = discoveryRequests(targets, gate)
    val pages = responses.map { it.entryPages }
    val entries = remember(pages) { mixedShelves(pages) }
    val badges = targets.associate { it.source.id to it.source.name }
    val loading = shelves.any { it.second.loading } || responses.any { it.loading }
    val more = responses.filter { it.page.more && it.error == null }
    val errors = (shelves + targets.map { it.source }.zip(responses)).filter { it.second.error != null }
    val columns = rememberCatalogColumns(r.scroll)
    Feed(r.scroll) {
        item {
            Bar {
                Title(r.filter, Modifier.weight(1f), 24)
                Glyph(R.Refresh, "刷新分类", enabled = !loading) { refresh++ }
            }
        }
        catalogGrid(this@DiscoveryGrid, entries, columns, badges)
        errors.forEach { (source, request) ->
            item {
                Bar {
                    Caption(source.name + " · " + request.error.orEmpty(), Modifier.weight(1f))
                    RecoveryAction(request, source)
                    Pill("重试", R.Refresh) { request.more() }
                }
            }
        }
        item {
            Box(Modifier.fillMaxWidth().padding(vertical = 14.dp), Alignment.Center) {
                when {
                    loading -> CircularProgressIndicator(Modifier.size(23.dp), strokeWidth = 2.dp)
                    more.isNotEmpty() -> {
                        val automatic = more.filter { it.canAutoPage }
                        if (automatic.isNotEmpty()) LaunchedEffect(pages) { automatic.forEach { it.more() } }
                        Pill("加载更多", R.ExpandMore) { more.forEach { it.more() } }
                    }
                    entries.isEmpty() && errors.isEmpty() -> Caption("暂无内容")
                }
            }
        }
    }
}

private val categories = listOf(
    Triple(Category.SONG, "单曲", "searchSongs"), Triple(Category.ARTIST, "歌手", "searchArtists"),
    Triple(Category.ALBUM, "专辑", "searchAlbums"), Triple(Category.PLAYLIST, "歌单", "searchPlaylists")
)

internal fun Source.canSearch() = categories.any { it.third in members }

private fun String.limitSearchText() = when {
    length <= 256 -> this
    this[255].isHighSurrogate() -> take(255)
    else -> take(256)
}

internal fun Session.rememberSearch(text: String) {
    if (text.isBlank()) return
    searches.remove(text)
    searches.add(0, text)
    if (searches.size > 12) searches.removeLast()
}

@Composable
internal fun Session.Search(data: CollectionState, short: Boolean, inlineActions: Boolean) {
    val services by online.state.collectAsState()
    val r = route
    val discoveryGate = remember { Semaphore(4) }
    if (r.member == "exploreCategory") return DiscoveryGrid(services.sources, discoveryGate)
    var query by r::query
    var keyword by r::keyword
    // Navigation retains the search route, but the system IME belongs to
    // the current editor. Do not restore unfinished pinyin as a real query.
    var beforeComposition by remember(r) { mutableStateOf<String?>(null) }
    DisposableEffect(r) {
        onDispose { beforeComposition?.let { r.query = it } }
    }
    var platform by r::platform
    val sources = ordered(services.sources.filterNot { it.matchOnly }).filter { s ->
        s.canSearch() || s.canBrowseShelves || s.members.any { it in exploreMembers }
    }
    val selected = sources.filter { platform.isBlank() || it.id == platform }
    val local = platform.isBlank() || platform == "local"
    val tabs = categories.filter { row ->
        row.first == Category.SONG && local || selected.any { row.third in it.members }
    }
    val tab = tabs.getOrNull(r.sort) ?: tabs.firstOrNull()
    val combined = r.combined && tabs.size > 1
    fun submit(text: String, explicit: Boolean = true) {
        val term = text.trim()
        if (explicit) {
            query = term
            rememberSearch(term)
        }
        if (keyword == term && term.isNotEmpty()) {
            val current = r.cached.filterKeys { key -> key is SearchRequestKey && key.keyword == term &&
                key.source in selected && key.version == r.searchVersion && (combined || key.category == tab?.first) }
            if (current.values.all { it.error == null && !it.olderThan(300_000) }) return
        }
        keyword = term
        r.resetSearchResults()
    }
    // Keep uncommitted IME text in the editor and out of both plugin requests.
    val committed = query.takeIf { beforeComposition == null }
    // Only source IDs cross this boundary. A typing burst may start one
    // empty worker, never a script or a request ahead of the debounce.
    val preparing = !committed.isNullOrBlank() && committed.trim() != keyword
    LaunchedEffect(r,platform,preparing) {
        if (preparing && !background && !full)
            app.prepareSearch(selected.filter { it.problem == null && it.canSearch() }.map { it.id })
    }
    LaunchedEffect(committed,platform) {
        if (committed.isNullOrBlank() || committed.trim() == keyword) return@LaunchedEffect
        delay(400)
        if (beforeComposition == null && committed == query && committed.trim() != keyword) submit(committed,false)
    }
    // The keyword task in SearchView runs independently of the 400 ms results debounce.
    val hintSources = if (query.isBlank() && platform.isBlank()) aggregate(selected) else selected
    val suggestions by key(committed, hintSources) { produceState(emptyList<String>()) {
        val term = committed?.trim() ?: return@produceState
        delay(250)
        if (beforeComposition != null || committed != query) return@produceState
        val hints = hintSources.filter { "suggestions" in it.members }.take(3).map { source ->
            async {
                try { withTimeoutOrNull(2000) { online.browse(source.id,"suggestions",query = term).description.lines() }.orEmpty() }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { emptyList() }
            }
        }.awaitAll()
        ensureActive()
        if (beforeComposition == null && committed == query) value = hints.flatten().map(String::trim)
            .filter { it.length in 1..256 && it != term }.distinct().take(8)
    } }
    val pad = if (compactWindow) 16.dp else 24.dp
    Column(Modifier.fillMaxSize().padding(top = if (short) 2.dp else 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = feedMaxWidth).fillMaxWidth().padding(horizontal = pad),
            Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
            Field(query, "搜索歌曲、歌手、专辑、歌单", Modifier.weight(1f).height(if (short) 35.dp else 48.dp),
                auto = true, search = true, prominent = true,
                submit = { if (route === r && beforeComposition == null) submit(query) },
                // Compose can send a final edit on focus loss after navigation.
                onCompositionChange = { edit ->
                    if (route === r) when (edit) {
                        ImeEdit.Start -> beforeComposition = query
                        ImeEdit.Cancel -> {
                            beforeComposition?.let { query = it }
                            beforeComposition = null
                        }
                        ImeEdit.Commit -> {
                            beforeComposition = null
                            query = query.limitSearchText()
                        }
                    }
                }) {
                if (route !== r) return@Field
                // Truncating a candidate makes BasicTextField end composition.
                // Apply the service limit only after confirmation, at a UTF-16 boundary.
                query = if (beforeComposition != null) it else it.limitSearchText()
                if (query.trim() != keyword) {
                    if (keyword.isNotEmpty()) r.resetSearchResults()
                    keyword = ""
                    r.selected.clear()
                }
            }
            if (sources.isNotEmpty() || platform.isNotBlank()) {
                SourceChoices(sources, platform, local = true) { id ->
                    platform = id
                    r.sort = 0
                    r.tab = ""
                    r.selected.clear()
                }
            }
        }
        val terms = if (query.isBlank()) searches.toList() else emptyList()
        val hints = suggestions.filterNot { it in terms }
        val hintsState = key(query, platform) { rememberLazyListState() }
        val scrollHints = rememberCoroutineScope()
        if (terms.isNotEmpty() || hints.isNotEmpty()) Row(Modifier.widthIn(max = feedMaxWidth).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically) {
            if (hintsState.canScrollBackward) Glyph(R.ChevronLeft, "上一组搜索词") {
                scrollHints.launch { hintsState.animateScrollToItem((hintsState.firstVisibleItemIndex - 3).coerceAtLeast(0)) }
            }
            LazyRow(
            Modifier.weight(1f).height(if (short) 36.dp else 48.dp),
            state = hintsState,
            contentPadding = PaddingValues(horizontal = pad), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (terms.isNotEmpty()) item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Caption("最近搜索", size = 13)
                    Glyph(R.DeleteSweep, "清除搜索记录") {
                        ask("清除全部搜索记录？", "将清除这台电脑上的 ${searches.size} 条搜索记录，无法撤销。收藏和播放记录不受影响。",
                            confirm = "清除", destructive = true) { searches.clear() }
                    }
                }
            }
            items(terms) { term ->
                Row(Modifier.clip(CircleShape).background(colors.surfaceVariant),
                    verticalAlignment = Alignment.CenterVertically) {
                    Pill(term.take(30)) { submit(term) }
                    Glyph(R.Close, "删除搜索记录", hit = 28, size = 15) { searches.remove(term) }
                }
            }
            if (hints.isNotEmpty()) item {
                Box(Modifier.height(32.dp), contentAlignment = Alignment.Center) {
                    Caption(if (query.isBlank()) "热搜" else "搜索建议", size = 13)
                }
            }
            items(hints) { term -> Pill(term.take(30)) { submit(term) } }
            }
            if (hintsState.canScrollForward) Glyph(R.ChevronRight, "下一组搜索词") {
                scrollHints.launch { hintsState.animateScrollToItem((hintsState.firstVisibleItemIndex + 3)
                    .coerceAtMost((hintsState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0))) }
            }
        }
        if (keyword.isBlank() && query.isNotBlank()) {
            Box(Modifier.fillMaxWidth().padding(horizontal = pad, vertical = 12.dp)) { LoadingRail(0) }
        } else if (keyword.isBlank()) {
            val (browsing, shelves, groups) = discoverySections(services.sources, discoveryGate)
            Feed(r.scrolls.getOrPut("explore" to (platform to r.tab)) { LazyListState() }) {
                if (browsing.isEmpty()) item {
                    val remote = selected.any { it.canSearch() && it.problem == null }
                    ContentGroup(Modifier.padding(vertical = 8.dp)) {
                        Row(Modifier.fillMaxWidth().padding(14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                            ContentMark(R.Search)
                            Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                                Title(if (remote) "搜索音乐" else "搜索本地音乐", size = 16)
                                Caption(when {
                                    remote -> "输入关键词搜索，或从上方选择来源。"
                                    data.local.isEmpty() -> "先在音乐库导入文件或文件夹。"
                                    else -> "在本地音乐中查找歌曲、歌手与专辑。"
                                })
                            }
                            Pill("音乐库") { go(Page.Library) }
                            if (sources.isEmpty()) {
                                val step = services.platformStep()
                                Pill(step.label) { go(step.page) }
                            }
                        }
                    }
                }
                shelves.forEach { (s, result) ->
                    if (result.error != null || result.loading) item {
                        Bar {
                            Caption(s.name + " · " + (result.error ?: "正在载入分类…"), Modifier.weight(1f))
                            if (result.error != null) {
                                RecoveryAction(result, s)
                                Pill("重试") { result.more() }
                            }
                        }
                    }
                }
                if (groups.isNotEmpty()) item {
                    Bar {
                        if (!compactWindow) Title("探索", Modifier.weight(1f), 22)
                        Choices(r.tab.takeIf { it in groups } ?: "所有分类",
                            listOf("所有分类" to { r.tab = "" }) + groups.keys.map { title -> title to { r.tab = title } })
                        Glyph(R.Refresh, "刷新探索") { refresh++ }
                    }
                }
                groups.filterKeys { r.tab !in groups || it == r.tab }.forEach { (title, targets) ->
                    item("named:$title") { DiscoveryRow(title, targets, discoveryGate) }
                }
                items(browsing, key = { "provider:" + it.id }) { Shelf(it) }
            }
        } else if (tab == null) {
            Feed { item { Blank(R.SearchOff, "当前来源不可用", "请选择其他来源") } }
        } else {
            if (tabs.size > 1) Segments(listOf("综合") + tabs.map { it.second },
                if (combined) 0 else tabs.indexOf(tab) + 1,
                Modifier.widthIn(max = feedMaxWidth).fillMaxWidth().padding(horizontal = pad)
                    .padding(top = if (hints.isEmpty() && !short) 16.dp else 4.dp), equalWidths = true) { index ->
                r.combined = index == 0
                if (index != 0) r.sort = index - 1
                r.selected.clear()
            }
            val matches = if (local && (combined || tab.first == Category.SONG))
                r.rememberLibraryRows(data.local, keyword, 0) { it } else emptyList()
            val localSongs = matches.orEmpty()
            val localRows = rememberTrackRows(localSongs)
            val term = keyword
            val gate = remember { Semaphore(4) }
            key(term, tab, platform, r.searchVersion, combined, selected) {
                val categories = if (combined) tabs else listOf(tab)
                val results = categories.flatMap { category ->
                    selected.filter { category.third in it.members }.map { src ->
                        val cacheKey = SearchRequestKey(src, term, category.first, r.searchVersion)
                        val response = key(cacheKey) {
                            request(r, cacheKey) { gate.withPermit { online.search(src.id, term, category.first, it) } }
                        }
                        Triple(src, category, response)
                    }
                }
                val scrollKey = SearchPosition(platform, tab.first.takeUnless { combined })
                val state = r.scrolls.getOrPut(scrollKey) { LazyListState() }
                val songResponses = results.filter { it.second.first == Category.SONG }.map { it.third }
                val pages = songResponses.map { it.page.songs }
                val playable = remember(selected) {
                    selected.filter { "getAudioSource" in it.members }.mapTo(hashSetOf()) { it.id }
                }
                val ranked = rememberSearchSnapshot(songResponses, pages, emptyList<RecordingGroup>()) {
                    groupRecordings(pages, playable)
                }
                val choices = if (pages.size > 1) r.selected.toMap() else emptyMap()
                val groups = remember(ranked.rows, choices) { ranked.rows.withSelectedVersions(choices) }
                val remote = remember(groups) { groups.map { it.primary } }
                val grouping = ranked.updating
                SelectKeys(if (matches == null || grouping) null else remember(localSongs, remote) {
                    when {
                        localSongs.isEmpty() -> remote
                        remote.isEmpty() -> localSongs
                        else -> remote + localSongs
                    }
                })
                val gridColumns = rememberCatalogColumns(state, if (tab.first == Category.ARTIST) 128 else 178)
                val providers = remember(selected) { selected.associateBy { it.id } }
                val names = remember(providers) { providers.mapValues { it.value.name } }
                val catalogs = categories.filter { it.first != Category.SONG }.associate { category ->
                    val requests = results.filter { it.second == category }.map { it.third }
                    val batches = requests.map { it.entryPages }
                    category.first to rememberSearchSnapshot(requests, batches, SearchCatalog(emptyList(), emptyMap())) {
                        searchCatalog(batches, providers, coroutineContext.job)
                    }
                }
                val empty = localSongs.isEmpty() && remote.isEmpty() && catalogs.values.all { it.rows.cards.isEmpty() }
                val pending = matches == null || grouping || results.any { it.third.loading } || catalogs.values.any { it.updating }
                val disconnected = results.filter { it.third.initialSearchNetworkError }
                if (!combined && empty && pending && results.none { it.third.error != null }) {
                    Box(Modifier.fillMaxWidth().padding(pad)) {
                        LoadingRail(if (combined || tab.first == Category.SONG) 0 else 178)
                    }
                } else Feed(state) {
                    if (disconnected.isNotEmpty()) item("search:network") {
                        val affected = disconnected.map { it.first }.distinctBy { it.id }
                        SearchConnectionNotice(affected, disconnected.map { it.third },
                            empty && !pending && disconnected.size == results.size)
                    }
                    if (empty && !pending && results.none { it.third.error != null }) {
                        item {
                            if (platform.isBlank() && sources.none { it.canSearch() }) {
                                val step = services.platformStep()
                                Blank(R.SearchOff, "本地没有找到这首歌", "当前只搜索电脑里的歌曲。安装并启用音乐平台后可以在线搜歌。") {
                                    Pill(step.label, R.Extension, true) { go(step.page) }
                                }
                            } else Blank(R.SearchOff, "没有搜索结果", "试试更短的歌名或歌手名")
                        }
                    }
                    for (category in categories) {
                        val kind = category.first
                        val songCategory = kind == Category.SONG
                        val sourcesForKind = results.filter { it.second == category }
                        val responses = sourcesForKind.map { it.third }
                        val catalog = catalogs[kind]?.rows
                        val hasHits = if (songCategory) remote.isNotEmpty() else !catalog?.cards.isNullOrEmpty()
                        val loading = responses.any { it.loading } || (songCategory && grouping) || catalogs[kind]?.updating == true
                        val more = responses.filter { it.page.more && it.error == null }
                        val automatic = more.filter { it.canAutoPage }
                        val rail = r.scrolls.getOrPut(scrollKey.copy(shelf = kind.name)) { LazyListState() }
                        if (hasHits || loading || responses.any { it.error != null && !it.initialSearchNetworkError }) {
                            item("header:$kind") {
                                val actions = songCategory && hasHits && !combined
                                Row(Modifier.fillMaxWidth().padding(vertical = if (short) 2.dp else 10.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    if (combined) ShelfHeading(category.second, Modifier.weight(1f), 22) {
                                        nav.push(r.searchSection(platform, kind, tabs.indexOf(category)))
                                    } else if (actions && inlineActions) {
                                        Title(category.second, Modifier.padding(end = 12.dp), 18)
                                        Actions(remote, Modifier.weight(1f).padding(end = 8.dp), inline = true)
                                    } else Title(category.second, Modifier.weight(1f), 22)
                                    if (loading) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                                    if (sourcesForKind.size > 1) Choices("按来源查看", sourcesForKind.map { (source, _, _) ->
                                        source.name to {
                                            val index = tabs.filter { it.third in source.members }.indexOf(category)
                                            nav.push(r.searchSection(source.id, kind, index))
                                        }
                                    })
                                    if (combined && (rail.canScrollBackward || rail.canScrollForward)) Arrows(rail)
                                }
                                if (actions && !inlineActions) Actions(remote)
                                if (combined && loading && !hasHits) LoadingRail(when (kind) {
                                    Category.SONG -> 0
                                    Category.ARTIST -> 128
                                    else -> 178
                                }, searchResults = true)
                            }
                        }
                        if (combined && hasHits) item("rail:$kind") {
                            if (songCategory) SongRail(remote, 5, rail, groups)
                            else if (catalog != null) PreviewEntries(catalog.cards, rail, names,
                                singleRow = true, versions = catalog.versions)
                            if (!loading && automatic.isNotEmpty()) ShelfPaging(rail, responses.map { it.round }) {
                                automatic.forEach { it.more() }
                            }
                        } else if (songCategory && !combined) {
                            itemsIndexed(remote, key = { _, song -> "search:${song.key}:${song.installation}" },
                                contentType = { _, _ -> "track" }) { index, _ ->
                                Track(remote, index, versions = groups[index].versions) { playFromRoute(remote, index) }
                            }
                        } else if (catalog != null && !combined) {
                            catalogGrid(this@Search, catalog.cards, gridColumns, names, catalog.versions)
                        }
                        sourcesForKind.forEach { (source, _, response) ->
                            if (response.initialSearchNetworkError) return@forEach
                            response.error?.let { message ->
                                item {
                                    Bar {
                                        Caption(source.name + " · " + message, Modifier.weight(1f))
                                        RecoveryAction(response, source)
                                        Pill("重试", R.Refresh) { response.more() }
                                    }
                                }
                            }
                        }
                        if (!loading && more.isNotEmpty() && (!combined || automatic.size < more.size)) item {
                            // Appending above local matches would repeatedly push them below the viewport.
                            if (!combined && (!songCategory || matches != null && localSongs.isEmpty()) && automatic.isNotEmpty()) {
                                LaunchedEffect(responses.map { it.round }) { automatic.forEach { it.more() } }
                            }
                            Pill("加载更多", R.ExpandMore) { more.forEach { it.more() } }
                        }
                        if (songCategory && matches == null) item("localLoading") { LoadingRail(0) }
                        if (songCategory && localSongs.isNotEmpty()) {
                            val localRail = r.scrolls.getOrPut(scrollKey.copy(shelf = "local")) { LazyListState() }
                            item("localHeader") {
                                Bar {
                                    if (combined) ShelfHeading("本地音乐", Modifier.weight(1f), 20) {
                                        nav.push(r.searchSection("local", Category.SONG, 0))
                                    } else if (inlineActions) {
                                        Title("本地音乐", size = 17)
                                        Actions(localSongs, Modifier.weight(1f), inline = true)
                                    } else Title("本地音乐", Modifier.weight(1f), 17)
                                    if (combined && (localRail.canScrollBackward || localRail.canScrollForward)) Arrows(localRail)
                                }
                                if (combined || !inlineActions) Actions(localSongs)
                            }
                            if (combined) item { SongRail(localSongs, 5, localRail) }
                            else tracks(this@Search, localSongs, localRows.identities)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.SearchConnectionNotice(sources: List<Source>, failed: List<Request>, allFailed: Boolean) {
    val names = sources.joinToString("、", limit = 2, truncated = "等平台") { reviewLabel(it.name) }
    val note = if (allFailed) "连接 $names 失败。请检查网络。如果使用代理，请到「网络设置」核对代理设置。"
        else "$names 的部分搜索未完成。重试只会加载因网络问题失败的内容。"
    val actions: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("重试", R.Refresh, true) { retryNetworkSearch(failed) }
            Pill("网络设置") { go(Page.Network) }
        }
    }
    if (allFailed && !compactWindow) Blank(R.WifiOff, "暂时无法完成搜索", note, actions)
    else Panel {
        PreferenceNote(note)
        actions()
    }
}

// Do not loop on short shelves when a provider ignores the cursor. Repeated songs
// are legal in playlists, so this affects automatic loading only, never the raw offset.
internal fun ResultPage.advancesShelf(next: ResultPage): Boolean {
    if (!next.more) return false
    // Only index the incoming batch. The preceding pages can contain many
    // thousands of entries, including unrelated categories with the same ID.
    if (next.entries.isNotEmpty()) for ((category, rows) in next.entries.groupBy { it.category }) {
        val ids = rows.mapTo(HashSet.newHashSet(rows.size)) { it.id }
        for (entry in entries) {
            if (entry.category == category && ids.remove(entry.id) && ids.isEmpty()) break
        }
        if (ids.isNotEmpty()) return true
    }
    if (next.songs.isNotEmpty()) {
        val ids = next.songs.mapTo(HashSet.newHashSet(next.songs.size)) { it.key }
        for (song in songs) if (ids.remove(song.key) && ids.isEmpty()) return false
        return ids.isNotEmpty()
    }
    return false
}

private fun <T> List<T>.containsBatch(batch: List<T>): Boolean {
    if (batch.isEmpty()) return true
    val remaining = batch.toHashSet()
    for (row in this) if (remaining.remove(row) && remaining.isEmpty()) return true
    return false
}

private fun <T> List<T>.appendPage(next: List<T>): List<T> = when {
    next.isEmpty() -> this
    isEmpty() -> next
    else -> this + next
}

internal enum class RequestRecovery { Login, Network, Permission }

// Only use structured failures. Never turn text from a plugin into a link or action.
internal fun requestRecovery(error: Throwable): RequestRecovery? = when (error) {
    is coda.plugins.PluginFailure -> when (error.code) {
        "auth-required", "login-session-expired", "session-lost", "verification-required", "captcha" -> RequestRecovery.Login
        "network", "connection", "dns", "tls", "timeout" -> RequestRecovery.Network
        "permission", "permission-denied" -> RequestRecovery.Permission
        else -> null
    }
    is java.net.SocketTimeoutException, is java.net.ConnectException, is java.net.UnknownHostException,
    is java.net.NoRouteToHostException, is javax.net.ssl.SSLException -> RequestRecovery.Network
    else -> null
}

@Composable
internal fun Session.RecoveryAction(request: Request, source: Source? = null) {
    val issue = request.accessIssue
    if (source != null && issue != null && issue != AccessIssue.SignIn) {
        AccessLink(AccessHelp(issue,source.id))
        return
    }
    when (request.recovery) {
        RequestRecovery.Login -> Pill(if (source?.canSignIn() == true) "登录账号" else "管理账号") {
            go(Page.Account, source?.id.orEmpty())
        }
        RequestRecovery.Network -> Pill("网络设置") { go(Page.Network) }
        RequestRecovery.Permission -> Pill("检查权限") {
            if (source == null || source.pluginId.isBlank()) go(Page.Plugins) else accessGuide = AccessHelp(AccessIssue.Plugin,source.id)
        }
        null -> if (source != null) SigningServiceLink(source)
    }
}

internal class Request {
    var page by mutableStateOf(ResultPage())
    var entryPages by mutableStateOf(emptyList<List<Entry>>())
    var loading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var recovery by mutableStateOf<RequestRecovery?>(null)
    var accessIssue by mutableStateOf<AccessIssue?>(null)
    var round by mutableIntStateOf(0)
    var contentRevision by mutableIntStateOf(0)
        private set
    var advanced by mutableStateOf(false)
    val canAutoPage get() = advanced && page.more && !loading && error == null
    fun more() { if (!loading) { loading = true; round++ } }

    private var cursors = emptyMap<String, String>()
    private var completedAt: Long? = null
    private var replacing = false
    fun olderThan(ageMs: Long, now: Long = System.nanoTime()) =
        !loading && completedAt?.let { now - it >= ageMs * 1_000_000L } == true

    fun reload(keepContent: Boolean = false) {
        if (loading) return
        cursors = emptyMap()
        entryPages = emptyList()
        replacing = true
        if (!keepContent) {
            if (page.songs.isNotEmpty() || page.entries.isNotEmpty()) contentRevision++
            page = ResultPage()
        }
        advanced = false
        error = null
        recovery = null
        accessIssue = null
        more()
    }

    suspend fun loadPage(fetch: suspend (Int) -> ResultPage) {
        val before = if (replacing) ResultPage() else page
        val skip = before.nextOffset ?: (before.songs.size + before.entries.size + before.comments.size + before.files.size)
        val pending = CatalogCursors(cursors)
        val next = withContext(pending) { fetch(skip) }
        currentCoroutineContext().ensureActive()
        if (next.entries.isNotEmpty() && next.entries in entryPages)
            error("来源重复返回同一页，请刷新后重试")
        if (before.nextOffset != null && (next.songs.isNotEmpty() || next.files.isNotEmpty()) &&
            before.songs.containsBatch(next.songs) && before.files.containsBatch(next.files))
            error("云盘重复返回已加载的内容，请刷新后重试")
        this.advanced = before.advancesShelf(next)
        if (next.entries.isNotEmpty()) this.entryPages = this.entryPages + listOf(next.entries)
        this.page = next.copy(
            files = before.files.appendPage(next.files),
            title = next.title.ifBlank { before.title }, description = next.description.ifBlank { before.description },
            detail = next.detail ?: before.detail, songs = before.songs.appendPage(next.songs),
            entries = before.entries.appendPage(next.entries), comments = before.comments.appendPage(next.comments), more = next.more &&
                (next.songs.isNotEmpty() || next.entries.isNotEmpty() || next.comments.isNotEmpty() || next.files.isNotEmpty()))
        cursors = pending.values
        replacing = false
        completedAt = System.nanoTime()
    }
}

@Composable
internal fun request(route: Route? = null, identity: Any = Unit, fetch: suspend (Int) -> ResultPage): Request {
    val result = remember(route, identity, LocalInputSession.current?.selection) {
        route?.cached?.getOrPut(identity) { Request() } ?: Request()
    }
    LaunchedEffect(result, result.round) {
        if (!result.loading) return@LaunchedEffect
        result.error = null
        result.recovery = null
        result.accessIssue = null
        try {
            result.loadPage(fetch)
        } catch (e: Exception) {
            ensureActive()
            result.recovery = requestRecovery(e)
            result.accessIssue = e.accessHelp("")?.issue
            result.error = safeError(e)
        } finally { if (isActive) result.loading = false }
    }
    return result
}

internal fun LazyListScope.render(ui: Session, request: Request, song: Song? = null, preview: Boolean = false,
                                  showTracks: Boolean = true, showEntries: Boolean = true, gridColumns: Int = 0,
                                  visibleEntries: List<Entry>? = null, showDescription: Boolean = true,
                                  onReply: ((Comment) -> Unit)? = null) {
    val p = if (preview) request.page.copy(songs = request.page.songs.take(5), entries = request.page.entries.take(4),
        more = false) else if (visibleEntries == null) request.page else request.page.copy(entries = visibleEntries)
    if (showDescription && p.description.isNotBlank()) item {
        var expanded by remember { mutableStateOf(false) }
        Text(p.description, Modifier.clip(small).contentAction { expanded = !expanded }.padding(vertical = 8.dp),
            fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurfaceVariant,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, maxLines = if (expanded) Int.MAX_VALUE else 3)
    }
    unmatchedFiles(ui,p.files)
    if (showTracks && p.songs.isNotEmpty()) {
        item { ui.Actions(p.songs) }
        tracks(ui, p.songs)
    }
    if (showEntries && gridColumns > 0) {
        catalogGrid(ui, p.entries, gridColumns)
    } else if (showEntries) items(p.entries) { entry ->
        Row(Modifier.fillMaxWidth().height(52.dp).clip(small).contentAction {
            ui.go(Page.Detail, entry.sourceId, entry = entry)
        }.padding(horizontal = 8.dp), Arrangement.spacedBy(13.dp), Alignment.CenterVertically) {
            ui.Cover(entry.artwork(), Modifier.size(40.dp).then(if (entry.category == Category.ARTIST)
                Modifier.clip(androidx.compose.foundation.shape.CircleShape) else Modifier), thumbnail = 40.dp)
            Column(Modifier.weight(1f)) {
                Line(entry.title, size = 14)
                if (entry.subtitle.isNotBlank()) Caption(entry.subtitle)
            }
            Icon(R.ChevronRight, "打开", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
    if (song != null) items(p.comments) { ui.CommentRow(song, it, onReply) }
    item {
        Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            when {
                request.loading -> CircularProgressIndicator(Modifier.size(23.dp), strokeWidth = 2.dp)
                request.error != null -> Blank(R.ErrorOutline, "加载失败", request.error.orEmpty()) {
                    ui.RecoveryAction(request)
                    Pill("重试", R.Refresh) { request.more() }
                }
                p.more -> Pill("加载更多", R.ExpandMore) { request.more() }
                p.songs.isEmpty() && p.entries.isEmpty() && p.comments.isEmpty() && p.files.isEmpty() && p.description.isBlank() -> Caption("暂无内容")
            }
        }
    }
}

private fun LazyListScope.catalogGrid(ui: Session, entries: List<Entry>, columns: Int,
    badges: Map<String, String> = emptyMap(), versions: Map<Entry, List<Entry>> = emptyMap()) {
    items((entries.size + columns - 1) / columns, contentType = { "catalogGrid" }) { row ->
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), Arrangement.spacedBy(16.dp)) {
            for (index in row * columns until minOf(entries.size, (row + 1) * columns)) {
                val entry = entries[index]
                val side = if (entry.category == Category.ARTIST && ui.route.page == Page.Search)
                    128.dp else 178.dp
                ui.CatalogCard(entry, side, badges, versions[entry].orEmpty())
            }
        }
    }
}

@Composable
internal fun Session.Arrows(state: LazyListState) {
    val scrolling = rememberCoroutineScope()
    fun page(direction: Int) {
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull() ?: return
        val step = ((info.viewportEndOffset - info.viewportStartOffset + info.mainAxisItemSpacing) /
            (item.size + info.mainAxisItemSpacing).coerceAtLeast(1)).coerceAtLeast(1)
        val start = state.firstVisibleItemIndex + if (state.firstVisibleItemScrollOffset > 0 && direction < 0) 1 else 0
        scrolling.launch { state.animateScrollToItem((start + direction * step).coerceIn(0, info.totalItemsCount - 1)) }
    }
    Glyph(R.ChevronLeft, "向左滚动", enabled = state.canScrollBackward) {
        page(-1)
    }
    Glyph(R.ChevronRight, "向右滚动", enabled = state.canScrollForward) {
        page(1)
    }
}

@Composable
internal fun Session.PreviewEntries(entries: List<Entry>, state: LazyListState = rememberLazyListState(),
    badges: Map<String, String> = emptyMap(), singleRow: Boolean = false,
    versions: Map<Entry, List<Entry>> = emptyMap()) {
    if (entries.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val artistShelf = entries.first().category == Category.ARTIST
        val side = minOf(maxWidth, when {
            !artistShelf -> 178.dp
            route.page == Page.Search -> 128.dp
            compactWindow -> 80.dp
            else -> 100.dp
        })
        val rows = if (singleRow || artistShelf || route.entry?.category == Category.ARTIST) 1 else 2
        LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 10.dp)) {
            items((entries.size + rows - 1) / rows) { column ->
                Column(Modifier.width(side), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    for (i in column * rows until minOf(column * rows + rows, entries.size)) {
                        CatalogCard(entries[i], side, badges, versions[entries[i]].orEmpty())
                    }
                }
            }
        }
    }
    if (state.canScrollForward || state.canScrollBackward)
        HorizontalScrollbar(rememberScrollbarAdapter(state), Modifier.fillMaxWidth())
}

@Composable
private fun Session.CatalogCard(entry: Entry, side: Dp, badges: Map<String, String>, versions: List<Entry>) {
    val sources = online.state.value.sources
    fun access(hit: Entry) = hit.catalogAccess(sources.find { it.id == hit.sourceId })
    val permission = access(entry)
    val enabled = permission != CatalogAccess.Unavailable
    val content: @Composable () -> Unit = {
        val artist = entry.category == Category.ARTIST
        val profile = artist && (route.page == Page.Search || side <= 100.dp)
        val shape = when {
            profile -> RoundedCornerShape(12.dp)
            artist -> CircleShape
            else -> RoundedCornerShape(22.dp)
        }
        val interaction = remember(entry) { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        Column(Modifier.width(side).clip(small).contentAction(enabled = enabled, interaction = interaction) {
            go(Page.Detail, entry.sourceId, entry = entry)
        },
            horizontalAlignment = if (artist) Alignment.CenterHorizontally else Alignment.Start) {
            Box {
                Cover(entry.artwork(), Modifier.size(side).clip(shape), thumbnail = side)
                val count = remember(entry) { playlistCount(entry) }
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.Top) {
                    Box(Modifier.weight(1f).padding(end = 4.dp)) {
                        badges[entry.sourceId]?.takeIf { entry.category == Category.PLAYLIST }?.let { provider ->
                            Line(provider, Modifier.clip(CircleShape)
                                .background(Color.Black.copy(.58f)).padding(horizontal = 7.dp, vertical = 3.dp),
                                size = 11, color = Color.White)
                        }
                    }
                    if (count != null) Row(Modifier.clip(CircleShape).background(Color.Black.copy(.5f))
                        .padding(horizontal = 7.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(R.PlayArrow, null, Modifier.size(12.dp), Color.White)
                        Line(count, size = 11, color = Color.White)
                    }
                }
                if ((hovered || pendingEntry == entry) && permission == CatalogAccess.Tracks)
                    Box(Modifier.align(Alignment.BottomStart).padding(8.dp).shadow(4.dp, CircleShape)
                        .background(Color.White, CircleShape).size(36.dp), Alignment.Center) {
                        CompositionLocalProvider(LocalContentColor provides Color.Black) {
                            if (pendingEntry == entry) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            else Glyph(R.PlayArrow, "播放${entry.title}", size = 22, hit = 36) { playEntry(entry) }
                        }
                    }
            }
            Text(entry.title, Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
                fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium,
                maxLines = if (profile) 1 else 2,
                minLines = if (profile || entry.subtitle.isNotBlank()) 1 else 2,
                overflow = TextOverflow.Ellipsis)
            if (!enabled) Caption("来源未提供详情", Modifier.padding(horizontal = 2.dp))
            else if (!profile && entry.subtitle.isNotBlank()) Caption(entry.subtitle, Modifier.padding(horizontal = 2.dp))
            if (route.page == Page.Collections && badges.size > 1) {
                val platforms = versions.ifEmpty { listOf(entry) }.mapNotNull { badges[it.sourceId] }.distinct()
                if (platforms.isNotEmpty()) Caption(platforms.joinToString(" · "), Modifier.padding(horizontal = 2.dp))
            }
        }
    }
    if (!enabled) content()
    else ContentMenu(entry, {
        buildList {
            add("打开详情" to { go(Page.Detail, entry.sourceId, entry = entry) })
            if (permission == CatalogAccess.Tracks) add("播放" to { playEntry(entry) })
            versions.filter { access(it) != CatalogAccess.Unavailable }.forEach { hit ->
                add("打开 · ${badges[hit.sourceId] ?: hit.sourceId}" to {
                    go(Page.Detail, hit.sourceId, entry = hit)
                })
            }
        }
    }, content)
}

internal fun playlistCount(entry: Entry): String? {
    if (entry.category != Category.PLAYLIST) return null
    val n = runCatching { org.json.JSONObject(entry.raw).optLong("playCount", 0) }.getOrNull() ?: return null
    return when {
        n >= 100_000_000 -> "%.1f亿".format(n / 100_000_000.0)
        n >= 10_000 -> "%.1f万".format(n / 10_000.0)
        n > 0 -> n.toString()
        else -> null
    }
}

// Use the same selection as CoverFlow. Keep the additional plugin-backed categories available.
internal val collectionKinds = linkedMapOf("getUserAlbums" to 1, "getFollowedArtists" to 4,
    "getUserPlaylists" to 2, "getLikedSongs" to 3)
internal val collectionMembers = collectionKinds.keys.toSet()

// Resolve the tab from the advertised capabilities. Opening "albums" must not
// also fetch every playlist, followed artist and liked track on every account.
internal fun selectedCollectionMember(page: Page, requested: Int, sources: List<Source>): String? {
    if (page == Page.Cloud) return "getCloudTracks"
    val kind = preferredFlowKind(page, requested, collectionFlowCategories(sources).keys)
    return collectionKinds.entries.firstOrNull { it.value == kind }?.key
}

@Composable
internal fun Session.Platforms() {
    val r = route
    val available by online.state.collectAsState()
    val members = if (r.page == Page.Cloud) setOf("getCloudTracks") else collectionMembers
    val sources = aggregate(available.sources).filter { s -> !s.account.isNullOrBlank() && s.members.any { it in members } }
    val sourceId = r.filter.takeIf { id -> sources.any { it.id == id } }.orEmpty()
    val active = sources.filter { sourceId.isBlank() || it.id == sourceId }
    LaunchedEffect(sources, r.filter) {
        if (r.filter != sourceId) {
            r.filter = sourceId
            r.selected.clear()
            r.scroll.requestScrollToItem(0)
        }
    }
    val member = selectedCollectionMember(r.page, r.flowKind, active)
    val visible = member?.let { libraryRequests(active, listOf(it)).getValue(it) }.orEmpty()
    val step = available.platformStep(members)
    if (r.page == Page.Cloud) return CloudList(sources, visible, step)
    val kinds = collectionFlowCategories(active)
    val kind = collectionKinds[member] ?: 0
    val columns = rememberCatalogColumns(r.scroll)
    val merging = visible.size > 1 && member in setOf("getUserAlbums", "getFollowedArtists")
    val merged = if (merging) rememberCollectionEntries(visible) else null
    val names = active.associate { it.id to it.name }
    val pages = visible.map { it.second.page.songs }
    SelectKeys(remember(pages) { pages.flatten() })
    fun change(source: String, category: Int) {
        if (r.filter == source && kind == category) return
        r.filter = source
        r.flowKind = category
        r.flowIndex = 0
        r.flowBack = false
        r.selected.clear()
        r.scroll.requestScrollToItem(0)
    }
    Feed(r.scroll) {
        item {
            Bar {
                Title(r.page.label, Modifier.weight(1f),26)
                SourceChoices(sources, sourceId) { change(it, kind) }
                Pill("歌单迁移", R.SyncAlt) { go(Page.Transfer) }
                Glyph(R.Refresh, "刷新", enabled = visible.none { it.second.loading }) { refresh++ }
            }
            if (kinds.size > 1) Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)
                .horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                kinds.forEach { (category, title) ->
                    Pill(title, strong = kind == category) { change(r.filter, category) }
                }
            }
            if (visible.isEmpty()) Blank(R.Bookmarks, "暂无在线收藏",
                "启用提供此功能的音乐插件，并登录相应账户。") {
                Pill(step.label) { go(step.page, step.id) }
            }
            if (merging) Bar {
                Caption(if (merged == null) "正在整理收藏…" else "共 ${merged.cards.size} 项", Modifier.weight(1f))
                Choices("按平台管理", visible.map { (src, _) ->
                    src.name to { go(Page.Detail, src.id, member = member.orEmpty()) }
                })
            }
        }
        if (merged != null) catalogGrid(this@Platforms, merged.cards, columns, names, merged.versions)
        visible.forEach { (source, response) ->
            if (merging && !response.loading && response.error == null &&
                !response.page.more && response.page.description.isBlank()) return@forEach
            item {
                Bar {
                    Title(source.name + " · " + kinds[kind].orEmpty(), Modifier.weight(1f).padding(vertical = 15.dp), 17)
                    if (!merging) Pill("管理", R.ChevronRight) { go(Page.Detail, source.id, member = member.orEmpty()) }
                }
            }
            render(this@Platforms, response, showEntries = !merging, gridColumns = columns)
        }
    }
}

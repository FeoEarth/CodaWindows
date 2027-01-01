// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda v0.1.7 CoverFlowView, CoverFlowPlayback and PhoneCoverFlow.
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package coda.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import coda.core.*
import java.text.Normalizer
import kotlin.math.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

internal fun Route.canFlow() = when (page) {
    Page.Library, Page.History, Page.Likes, Page.Playlist, Page.Downloads, Page.Cloud -> true
    Page.Collections -> flowKind == 0 || flowKind == albums
    Page.Detail -> song == null && when (entry?.category) {
        Category.ALBUM, Category.PLAYLIST -> true
        null -> when (member) {
            "getDailySongs", "getLikedSongs", "getRecentSongs", "getCloudTracks",
            "getRecommendedSongs", "getHomeSongs" -> true
            "getHomeFeed" -> filter.isNotBlank() && cached.values.lastOrNull()?.page?.let {
                it.songs.isNotEmpty() && it.entries.isEmpty()
            } == true
            else -> false
        }
        else -> false
    }
    else -> false
}

internal data class Sleeve(val title: String, val subtitle: String, val cover: Song?,
                          val tracks: List<Song>, val index: Int = -1,
                          val entry: Entry? = null, val playlist: String? = null,
                          val occurrence: Int = 0, val download: Download? = null,
                          val albumIdentity: String? = null, val versions: List<Entry> = emptyList())

internal val Sleeve.identity get() = when {
    playlist != null -> "local-list:$playlist"
    entry != null -> entry.orderKey + ":" + entry.installation
    albumIdentity != null -> albumIdentity
    download != null -> "download:${download.id}"
    else -> "song:${cover?.key}:${cover?.installation}:$occurrence"
}

internal fun sleeves(songs: List<Song>, fallbackCover: String? = null, job: Job? = null): List<Sleeve> {
    val seen = mutableMapOf<String, Int>()
    return songs.mapIndexed { index, song ->
        job?.ensureActive()
        val key = song.key
        val occurrence = seen.getOrDefault(key, 0)
        seen[key] = occurrence + 1
        val art = if (song.cover.isNullOrBlank() && !fallbackCover.isNullOrBlank()) song.copy(cover = fallbackCover) else song
        Sleeve(song.title, song.artist, art, songs, index, occurrence = occurrence)
    }
}

// A download starts a queue at the chosen file, so its position need not match the library.
internal fun Download.isPlayingFile(playback: Playback): Boolean {
    val pin = playback.resolvedPin.ifBlank { if (playback.loading) playback.selection.pin else "" }
    if (pin != downloadChoice(id).pin) return false
    val current = playback.song ?: return false
    return song.key == current.key && song.installation == current.installation
}

// Ordinary queues have no route identifier. Restore the playing slot only for a matching queue.
internal fun playingSleeve(cards: List<Sleeve>, playback: Playback): String? {
    val current = playback.currentId ?: return null
    if (cards.firstOrNull()?.download != null) {
        return cards.firstOrNull { it.download?.isPlayingFile(playback) == true }?.identity
    }
    if (cards.size != playback.queue.size || cards.indices.any { i ->
        val song = playback.queue[i].song
        val card = cards[i]
        card.index != i || card.cover !== song &&
            (card.cover?.key != song.key || card.cover.installation != song.installation)
    }) return null
    return cards.getOrNull(playback.queue.indexOfFirst { it.id == current })?.identity
}

private fun flowRequestKey(entry: Entry, revision: Int) = listOf("flow", entry, revision)

// Keep the original songs submitted to DesktopPlayer. QueueItem retains those instances, even
// when shuffled. Matching track IDs alone would also match a different playlist or a download.
internal fun Route.cacheFlowPlayback(entry: Entry, revision: Int, tracks: List<Song>) {
    if (entry.category !in setOf(Category.PLAYLIST, Category.ALBUM) || tracks.isEmpty() ||
        tracks.any { it.sourceId != entry.sourceId || it.accountId != entry.accountId ||
            it.installation != entry.installation }) return
    val key = flowRequestKey(entry, revision)
    if (cached[key]?.loading == true) return
    if (key !in cached && cached.size >= 64) {
        val oldest = cached.entries.firstOrNull { (id, request) ->
            id is List<*> && id.firstOrNull() == "flow" && !request.loading
        }?.key ?: return
        cached.remove(oldest)
    }
    cached[key] = Request().apply {
        page = coda.core.Page(songs = tracks)
        loading = false
    }
}

internal fun Route.playingFlowEntry(entry: Entry, revision: Int, playback: Playback): Boolean {
    val current = playback.song ?: return false
    val key = flowRequestKey(entry, revision)
    val result = cached[key] ?: return false
    val tracks = result.page.songs
    if (result.loading || result.error != null || result.page.more || tracks.size != playback.queue.size ||
        tracks.none { it === current }) return false
    if (cached.any { (other, request) -> other != key && other is List<*> && other.firstOrNull() == "flow" &&
        other.lastOrNull() == revision && request.page.songs.any { it === current } }) return false
    val originals = java.util.IdentityHashMap<Song, Int>()
    for (song in tracks) originals[song] = (originals[song] ?: 0) + 1
    for (slot in playback.queue) {
        val count = originals[slot.song] ?: return false
        if (count == 1) originals.remove(slot.song) else originals[slot.song] = count - 1
    }
    return originals.isEmpty()
}

internal fun sleeveIndex(cards: List<Sleeve>, requested: Int, focus: String?): Int {
    val target = requested.coerceIn(cards.indices)
    if (focus == null || cards[target].identity == focus) return target
    return cards.indexOfFirst { it.identity == focus }.takeIf { it >= 0 } ?: target
}

private const val albums = 1
private const val playlists = 2
private const val songs = 3
private const val artists = 4

internal fun preferredFlowKind(page: Page, requested: Int, available: Set<Int>): Int {
    if (requested in available) return requested
    val order = if (page == Page.Collections) listOf(albums, artists, playlists, songs)
        else listOf(playlists, songs, albums, artists)
    return order.firstOrNull { it in available } ?: 0
}

internal fun Entry.flowSleeve(provider: String?, versions: List<Entry> = emptyList()): Sleeve {
    val count = runCatching { org.json.JSONObject(raw).optInt("trackCount", -1) }.getOrNull()
    val caption = if (count != null && count >= 0) "$count 首歌曲" else subtitle
    val info = listOfNotNull(provider, caption).filter(String::isNotBlank).distinct().joinToString(" · ")
    return Sleeve(title, info, artwork(), emptyList(), entry = this, versions = versions)
}

private val albumSpaces = Regex("""(?U)\s+""")

private fun String.albumKeyPart() =
    Normalizer.normalize(this, Normalizer.Form.NFKC).trim().replace(albumSpaces, " ").lowercase()

private val Song.albumCredit get() = albumArtist?.takeIf { it.isNotBlank() } ?: artist

// A folder only helps disambiguate incomplete tags. A fully credited compilation
// can span discs and directories. Length prefixes keep punctuation unambiguous.
private fun Song.albumIdentity(): String {
    val name = album.albumKeyPart()
    val credit = albumCredit.albumKeyPart()
    val fallback = if (name.isEmpty() || credit.isEmpty()) {
        val directory = path?.replace('\\', '/')?.substringBeforeLast('/', "").orEmpty()
        if (directory.isBlank()) "track:$key" else "dir:${directory.lowercase()}"
    } else ""
    return "album:${name.length}:$name${credit.length}:$credit$fallback"
}

internal fun libraryFlowRows(
    page: Page, data: CollectionState, filter: String, sort: Int, names: Map<String, String>,
    entries: List<Entry>, tracks: List<Song>, order: List<String>, job: Job? = null,
    versions: Map<Entry, List<Entry>> = emptyMap(),
): Map<Int, List<Sleeve>> {
    val local = page == Page.Library
    fun filterTracks(rows: List<Song>) = libraryRows(rows, filter, sort, job) { it }
    val selected = if (local) filterTracks(data.local) else emptyList()
    val songsInLibrary = if (local) {
        // Keep the first occurrence from each source without copying the whole
        // growing library for every category or flattening all playlists first.
        val unique = LinkedHashMap<String, Song>()
        fun add(track: Song) {
            job?.ensureActive()
            unique.putIfAbsent(track.key, track)
        }
        // Album cards already use the requested order. Merge songs in their
        // original order so "reverse" is applied exactly once to the whole row.
        (if (sort == 5) selected.asReversed() else selected).forEach(::add)
        val uniqueLocal = unique.size
        data.favorites.forEach(::add)
        data.downloads.forEach { if (it.status == DownloadStatus.COMPLETE) add(it.song) }
        tracks.forEach(::add)
        data.playlists.forEach { it.songs.forEach(::add) }
        if (uniqueLocal == selected.size && unique.size == uniqueLocal) selected
        else filterTracks(unique.values.toList())
    } else filterTracks(tracks)
    val term = filter.trim()
    val matchingEntries = if (!local || term.isEmpty()) entries else entries.filter {
        job?.ensureActive()
        it.title.contains(term, true) || it.subtitle.contains(term, true)
    }
    val byCategory = matchingEntries.distinctBy {
        job?.ensureActive()
        it.orderKey
    }.groupBy { it.category }
    val remoteLists = applyPlaylistOrder(libraryOrder(byCategory[Category.PLAYLIST].orEmpty(), job), order, job)
    fun cards(items: List<Entry>) = items.map {
        job?.ensureActive()
        val variants = versions[it].orEmpty()
        val label = if (variants.isEmpty()) names[it.sourceId]
            else variants.mapNotNull { variant -> names[variant.sourceId] }.distinct().joinToString(" · ")
        it.flowSleeve(label, variants)
    }
    val localLists = if (!local) emptyList() else data.playlists.mapNotNull {
        job?.ensureActive()
        if (!it.name.contains(term, true)) return@mapNotNull null
        Sleeve(it.name, "本地 · ${it.songs.size} 首歌曲", it.songs.firstOrNull(), it.songs, playlist = it.id)
    }
    val localAlbums = selected.groupBy {
        job?.ensureActive()
        it.albumIdentity()
    }.map { (identity, list) ->
        job?.ensureActive()
        val first = list.first()
        Sleeve(first.album.trim().ifBlank { "未知专辑" }, first.albumCredit.trim(), first, list, albumIdentity = identity)
    }
    return linkedMapOf(
        playlists to cards(remoteLists) + localLists,
        albums to cards(byCategory[Category.ALBUM].orEmpty()) + localAlbums,
        songs to sleeves(songsInLibrary, job = job),
        artists to cards(byCategory[Category.ARTIST].orEmpty()),
    ).filterValues { it.isNotEmpty() }
}

internal fun collectionFlowCategories(sources: List<Source>) = collectionKinds
    .filterKeys { member -> sources.any { member in it.members } }
    .map { (member, kind) -> kind to coda.online.sections.getValue(member) }.toMap()

// Keep the visit outside the temporary loading branch. Returning from a
// different row can follow playback, but a refresh must keep the card being read.
internal class CoverFlowVisit {
    var row: Pair<Int, String>? = null
    private var followed: String? = null

    // Remember a successful follow across asynchronous sorting and temporary loading.
    // Do not move a manually selected card until the playback slot changes again.
    fun follow(songs: List<Song>, playback: Playback): Int {
        if (playback.currentId == null) {
            followed = null
            return -1
        }
        if (followed == playback.currentId) return -1
        val index = playingTrackIndex(songs, playback)
        if (index >= 0) followed = playback.currentId
        return index
    }

    fun focus(route: Route, target: Pair<Int, String>, cards: List<Sleeve>, playback: Playback): String? {
        val saved = route.flowFocus[target]
        if (row == target || route.flowBack) return saved
        return playingSleeve(cards, playback) ?: saved
    }
}

// Cloud and detail routes reserve filter for the source or feed identifier.
private val Route.usesQuery get() = page == Page.Cloud || page == Page.Detail || page == Page.Collections
internal val Route.flowFilter get() = (if (usesQuery) query else filter).trim()

internal fun Route.clearFlowFilter() {
    if (usesQuery) query = "" else filter = ""
    selected.clear()
    flowBack = false
}

@Composable
private fun Route.FlowFilterBar() {
    if (flowFilter.isEmpty()) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
        Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        Line("筛选 · $flowFilter", Modifier.weight(1f, fill = false))
        Pill("清除筛选", R.Close) { clearFlowFilter() }
    }
}

// Precision touchpads emit many fractional deltas for one wheel notch.
internal class CoverWheel {
    private var remainder = 0f
    private var last = 0L
    fun step(delta: Float, now: Long): Int {
        if (!delta.isFinite() || delta == 0f) return 0
        if (now - last > 250 || remainder * delta < 0) remainder = 0f
        last = now
        remainder += delta.coerceIn(-1f, 1f)
        val step = remainder.toInt()
        remainder -= step
        return step
    }
}

@Composable
internal fun Session.LibraryFlow(data: CollectionState, recent: Recents? = null) {
    val r = route
    val visit = remember(r) { CoverFlowVisit() }
    if (r.page !in setOf(Page.Library, Page.Collections, Page.Cloud)) {
        val tracks = when (r.page) {
            Page.Downloads -> emptyList()
            Page.History -> requireNotNull(recent).tracks.orEmpty()
            Page.Likes -> data.favorites
            else -> data.playlists.find { it.id == r.id }?.songs.orEmpty()
        }
        val filter = r.flowFilter
        val sort = r.sort
        val downloads = data.downloads.takeIf { r.page == Page.Downloads }
        val cards = rememberLibraryContent(downloads?.size ?: tracks.size, tracks, downloads, filter, sort) { job ->
            if (downloads != null) {
                val files = libraryRows(downloads.filter { it.status == DownloadStatus.COMPLETE }, filter, sort, job) { it.song }
                sleeves(files.map { it.song }, job = job).mapIndexed { i, card -> card.copy(download = files[i]) }
            } else sleeves(libraryRows(tracks, filter, sort, job) { it }, job = job)
        }
        Column {
            if (r.page == Page.Downloads) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                Arrangement.spacedBy(8.dp)) {
                Pill("下载任务", R.Download) { go(Page.Pending) }
                Pill("管理已下载") { r.flowOverride = false }
            }
            if (recent != null) Box(Modifier.padding(horizontal = 24.dp)) { RecentsBar(recent, flow = true) }
            r.FlowFilterBar()
            when {
                cards == null || recent?.loading == true -> LoadingRail(250)
                recent?.error != null -> RecentFailure(recent)
                else -> CoverFlow(cards, visit, allSongs = tracks)
            }
        }
        return
    }
    val registry by online.state.collectAsState()
    val members = when (r.page) {
        Page.Cloud -> listOf("getCloudTracks")
        Page.Collections -> collectionMembers.toList()
        else -> listOf("getUserPlaylists", "getUserAlbums", "getLikedSongs")
    }
    val sources = aggregate(registry.sources).filter { src ->
        !src.account.isNullOrBlank() && members.any { it in src.members }
    }
    val sourceId = if (r.page == Page.Library) "" else r.filter.takeIf { id -> sources.any { it.id == id } }.orEmpty()
    val selectedSources = sources.filter { sourceId.isEmpty() || it.id == sourceId }
    val categories = if (r.page == Page.Collections) collectionFlowCategories(selectedSources) else emptyMap()
    val collectionKind = if (r.page == Page.Collections) preferredFlowKind(r.page, r.flowKind, categories.keys) else null
    if (collectionKind != null && collectionKind != 0 && collectionKind != albums) {
        LaunchedEffect(collectionKind) { r.flowKind = collectionKind; r.flowBack = false }
        return
    }
    val catalog = libraryRequests(selectedSources, if (r.page == Page.Collections) listOf("getUserAlbums") else members)
    val albumEntries = rememberCollectionEntries(catalog["getUserAlbums"].orEmpty())
    val providers = catalog.values.flatten()
    val requests = providers.map { it.second }
    val pages = requests.map { it.page }
    val order = remember(r) { readPlaylistOrder(prefs) }
    val filter = r.flowFilter
    val page = r.page
    val sort = r.sort
    val local = if (page == Page.Library) data else null
    val count = pages.sumOf { it.entries.size + it.songs.size } + if (local == null) 0 else
        local.local.size + local.favorites.size + local.downloads.size + local.playlists.sumOf { it.songs.size + 1 }
    val rows = if (albumEntries == null) null else rememberLibraryContent(count, page, local?.local, local?.favorites, local?.downloads,
        local?.playlists, pages, sources, order, filter, sort, albumEntries) { job ->
        val entries = pages.flatMap { it.entries }.filterNot { it.category == Category.ALBUM } + albumEntries.cards
        libraryFlowRows(page, data, filter, sort, sources.associate { it.id to it.name },
            entries, pages.flatMap { it.songs }, order, job, albumEntries.versions)
    }
    Column {
        r.FlowFilterBar()
        if (rows == null) {
            LoadingRail(250)
            return@Column
        }
        val kind = collectionKind ?: preferredFlowKind(r.page, r.flowKind, rows.keys)
        val pending = requests.any { it.loading }
        val failures = providers.filter { it.second.error != null }
        val more = requests.filter { it.page.more && !it.loading && it.error == null }
        val labels = mapOf(playlists to "歌单", albums to "专辑", songs to "歌曲", artists to "歌手")
        fun choose(target: Int) {
            if (target != kind) {
                r.flowIndex = 0
                r.flowBack = false
                r.selected.clear()
                r.scroll.requestScrollToItem(0)
            }
            r.flowKind = target
        }
        val picker = r.page != Page.Library && sources.isNotEmpty()
        val kinds = if (r.page == Page.Collections) categories else labels.filterKeys { it in rows }
        if (picker || r.page == Page.Library || kinds.size > 1 || pending || more.isNotEmpty()) Row(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp).horizontalScroll(rememberScrollState()),
            Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically
        ) {
            if (r.page == Page.Library) {
                Pill("导入音乐", R.Add) { importFiles() }
                Pill("管理音乐库") { r.flowOverride = false }
            }
            if (r.page == Page.Cloud) CloudUploads(selectedSources)
            if (picker)
                SourceChoices(sources, sourceId) { id ->
                    r.filter = id
                    r.selected.clear()
                    r.flowIndex = 0
                    r.flowBack = false
                }
            if (kinds.size > 1) Segments(kinds.values.toList(), kinds.keys.indexOf(kind)) {
                choose(kinds.keys.elementAt(it))
            }
            if (pending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            if (more.isNotEmpty()) Pill("加载更多") { more.forEach { it.more() } }
        }
        if (failures.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val (source, failure) = failures.first()
            Caption(failure.error.orEmpty(), Modifier.weight(1f))
            RecoveryAction(failure, source)
            Pill("重试", R.Refresh) { failures.forEach { it.second.more() } }
        }
        if (kind !in rows && pending) LoadingRail(250)
        else if (rows.isEmpty() && r.page != Page.Library && sources.isEmpty()) {
            val step = registry.platformStep(members.toSet())
            Blank(R.AccountCircle, "暂无可用账户", "请登录支持此功能的平台，并在左上角勾选参与显示的账号。") {
                AccountSwitcher()
                Pill(step.label) { go(step.page, step.id) }
            }
        } else if (kind in rows) key(kind, sourceId) {
            // Pin the focused row on interaction, even if a slower source supplies a higher-priority row.
            CoverFlow(rows.getValue(kind), visit, kind to sourceId) { r.flowKind = kind }
        } else CoverFlow(emptyList(), visit)
    }
}

@Composable
internal fun Session.RemoteFlow(result: Request) {
    val page = result.page
    val r = route
    val visit = remember(r) { CoverFlowVisit() }
    val filter = r.flowFilter
    val sort = r.sort
    val cover = page.detail?.cover ?: r.entry?.cover
    val cards = rememberLibraryContent(page.songs.size, page.songs, filter, sort, cover) { job ->
        sleeves(libraryRows(page.songs, filter, sort, job) { it }, cover, job)
    }
    Column {
        r.FlowFilterBar()
        SideEffect { r.flowTitle = page.title }
        if (result.loading || result.error != null || page.more) Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.Center) {
            if (result.loading) CircularProgressIndicator(Modifier.size(22.dp))
            else if (result.error != null) {
                RecoveryAction(result)
                Pill("重试") { result.more() }
            }
            else if (page.more) Pill("加载更多") { result.more() }
        }
        result.error?.let { Caption(it) }
        if (cards == null) LoadingRail(250)
        else if (cards.isNotEmpty() || !result.loading && result.error == null)
            CoverFlow(cards, visit, allSongs = page.songs, pageRequest = result)
        else if (r.hasTrackLocator) LocateTrack(emptyList(), page.songs, result) {}
    }
}

// Keep the last pointer sample on screen until the spring has picked it up.
// A complete drag can arrive between two frames, even without changing the target.
internal class CoverFlowMotion(initial: Int) {
    private val animation = Animatable(initial.toFloat())
    private var finger by mutableStateOf<Float?>(null)
    private var velocity = 0f
    var dragging by mutableStateOf(false)
        private set
    var release by mutableIntStateOf(0)
        private set
    val position get() = finger ?: animation.value

    fun drag(position: Float) {
        dragging = true
        finger = position
    }

    fun finish(speed: Float = 0f) {
        if (!dragging) return
        velocity = speed
        dragging = false
        release++
    }

    suspend fun settle(index: Int, animate: Boolean = true) {
        if (dragging) return
        if (!animate) {
            animation.snapTo(index.toFloat())
            finger = null
            velocity = 0f
            return
        }
        finger?.let { animation.snapTo(it) }
        finger = null
        val distance = index - animation.value
        val initialVelocity = CoverFlowPhysics.clampedInitialVelocity(velocity, distance)
        velocity = 0f
        animation.animateTo(index.toFloat(),
            spring(dampingRatio = 1f, stiffness = CoverFlowPhysics.springStiffness(distance)),
            initialVelocity = initialVelocity)
    }
}

@Composable
private fun Session.CoverFlow(cards: List<Sleeve>, visit: CoverFlowVisit, row: Pair<Int, String> = 0 to "",
                              allSongs: List<Song> = emptyList(), pageRequest: Request? = null, onFocus: () -> Unit = {}) {
    val r = route
    if (cards.isEmpty()) {
        if (r.hasTrackLocator) LocateTrack(emptyList(), allSongs, pageRequest) {}
        Feed {
            item {
                if (r.flowFilter.isNotEmpty()) {
                    Blank(R.SearchOff, "没有匹配的歌曲", "点上方「清除筛选」即可查看全部歌曲。")
                    return@item
                }
                val title = when (r.page) {
                    Page.Library -> "音乐库中暂无封面"
                    Page.Collections -> "暂无收藏的专辑"
                    else -> "暂无歌曲"
                }
                Blank(R.ViewCarousel, title, if (r.page == Page.Library) "导入本地音乐，或在列表中管理账户和歌单。"
                    else "可切换为一般样式查看列表。") {
                    if (r.page == Page.Library) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ImportButtons(library.state.collectAsState().value.scanning)
                    }
                    Pill("显示列表") { runCommand(Command.Flow) }
                }
            }
        }
        return
    }
    var focused by remember(r, row) {
        mutableStateOf(visit.focus(r, row, cards, player.state.value))
    }
    val index = remember(cards, r.flowIndex, focused) { sleeveIndex(cards, r.flowIndex, focused) }
    SideEffect {
        visit.row = row
        r.flowIndex = index
        if (focused != cards[index].identity) r.flowBack = false
        focused = cards[index].identity
        r.flowFocus[row] = cards[index].identity
    }
    val card = cards[index]
    val entry = card.entry
    val registry by online.state.collectAsState()
    val sourcesById = remember(registry.sources) { registry.sources.associateBy { it.id } }
    val details = entry?.let { item ->
        val cacheKey = flowRequestKey(item, refresh)
        // Keep the back populated during its exit animation without starting offscreen requests.
        if (r.flowBack) request(r, cacheKey) { online.detail(item, it) }
        else r.cached[cacheKey]
    }
    val motion = remember(row) { CoverFlowMotion(index) }
    val animated = detailMotion
    LaunchedEffect(motion, index, motion.dragging, motion.release, animated) { motion.settle(index, animated) }
    val count = cards.size
    val caption by remember(motion, count) {
        derivedStateOf { motion.position.roundToInt().coerceIn(0, count - 1) }
    }
    fun move(to: Int) {
        onFocus()
        r.flowBack = false
        r.flowIndex = to.coerceIn(cards.indices)
        focused = cards[r.flowIndex].identity
        r.flowFocus[row] = cards[r.flowIndex].identity
    }
    fun showDetail() {
        when {
            card.entry != null -> go(Page.Detail, card.entry.sourceId, entry = card.entry)
            card.playlist != null -> go(Page.Playlist, card.playlist)
            card.index >= 0 -> go(Page.Detail, song = card.cover)
        }
    }
    fun flipCard() {
        onFocus()
        r.flowBack = !r.flowBack
    }
    val playback by remember(player) {
        player.contentChanges.distinctUntilChanged { a, b ->
            a.currentId == b.currentId && a.queue === b.queue && a.resolvedPin == b.resolvedPin &&
                a.selection.pin == b.selection.pin && a.loading == b.loading
        }
    }.collectAsState(initial = player.state.value)
    if (r.hasTrackLocator) {
        val visible = cards.first().tracks
        LocateTrack(visible, allSongs, pageRequest) { move(it) }
        LaunchedEffect(playback.currentId, visible) {
            val target = visit.follow(visible, playback)
            if (target >= 0 && !motion.dragging) move(target)
        }
    }
    val tracks = details?.page?.songs ?: card.tracks
    val active = remember(playback, card.identity, tracks, refresh, details?.loading, details?.page?.more) {
        if (entry != null) return@remember r.playingFlowEntry(entry, refresh, playback)
        if (card.download != null) return@remember card.download.isPlayingFile(playback)
        val current = playback.song
        current != null && if (card.index < 0) tracks.isNotEmpty() && tracks.size == playback.queue.size &&
            tracks.indices.all {
                val queued = playback.queue[it].song
                tracks[it] === queued || tracks[it].key == queued.key && tracks[it].installation == queued.installation
            }
        else card.cover != null && card.cover.key == current.key && card.cover.installation == current.installation &&
            (playingSleeve(cards, playback) ?: card.identity) == card.identity
    }
    val playing by remember(player) {
        player.contentChanges.map { it.playing }.distinctUntilChanged()
    }.collectAsState(initial = false)
    fun play() {
        onFocus()
        if (entry == null || active || tracks.isNotEmpty() && details?.page?.more != true) cancelEntryPlayback()
        when {
            active -> player.toggle()
            card.download != null -> player.playDownloads(cards.drop(index).mapNotNull { it.download })
            entry?.category == Category.SHELF -> showDetail()
            entry != null && details?.page?.more == true -> playEntry(entry)
            tracks.isNotEmpty() -> playFromRoute(tracks, card.index.takeIf { it >= 0 })
            entry != null -> playEntry(entry)
            else -> notify("歌单中还没有歌曲")
        }
    }
    fun open() {
        onFocus()
        when {
            r.flowBack -> flipCard()
            entry != null || card.playlist != null -> showDetail()
            card.index < 0 -> flipCard()
            active -> runCommand(Command.Full)
            else -> play()
        }
    }
    val stage = remember { FocusRequester() }
    var stageFocused by remember { mutableStateOf(false) }
    LaunchedEffect(r, full, queue, lyricSide) {
        if (!ModalGate.active && !queue && !lyricSide && !full && prompt == null) stage.requestFocus()
    }
    val keys by rememberUpdatedState<(KeyEvent) -> Boolean> { event ->
        if (!stageFocused || event.isCtrlPressed || event.isAltPressed) false
        else when (event.key) {
            Key.DirectionLeft -> { move(r.flowIndex - 1); true }
            Key.DirectionRight -> { move(r.flowIndex + 1); true }
            Key.Enter, Key.NumPadEnter -> { open(); true }
            Key.Spacebar -> { play(); true }
            else -> false
        }
    }
    DisposableEffect(r) {
        flowKeys = { keys(it) }
        onDispose { flowKeys = null }
    }
    val dark = colors.background.luminance() < .5f
    val floor = CoverFlowReflection.floorColor(dark)
    val reflection = remember(floor) {
        Brush.verticalGradient(*CoverFlowReflection.stops.map { (stop, alpha) -> stop to floor.copy(alpha) }.toTypedArray())
    }
    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = LocalBottomClearance.current).background(floor)) {
        val viewport = CoverFlowGeometry(maxWidth.value, maxHeight.value)
        val captionTop = (viewport.centerY + viewport.side / 2 + 14f).dp
            .coerceAtMost((maxHeight - 56.dp).coerceAtLeast(0.dp))
        val d = LocalDensity.current
        val geom = CoverFlowGeometry(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat(), d.density)
        val side = with(d) { geom.side.toDp() }
        Box(Modifier.fillMaxSize().clipToBounds()) {
            val progress = key(index) {
                val target = if (r.flowBack) 1f else 0f
                if (animated) animateFloatAsState(target, tween(370, easing = LinearEasing)) else rememberUpdatedState(target)
            }
            val flip by remember(progress) { derivedStateOf { CoverFlowPhysics.flipEased(progress.value) * 2f } }
            val showingBack by remember(progress) { derivedStateOf { flip >= 1f } }
            val depth by remember(motion) { derivedStateOf { coverDepthAnchor(motion.position) } }
            val centered by remember(motion, index) { derivedStateOf { abs(index - motion.position) < .5f } }
            // A resize or a page swap cancels a pointer coroutine without an end event.
            DisposableEffect(geom, cards, row) { onDispose { motion.finish() } }
            val wheel = remember(row, cards) { CoverWheel() }
            val slide = Modifier.fillMaxSize().focusRequester(stage)
                .onFocusChanged { stageFocused = it.isFocused }
                .semantics { contentDescription = cards[caption].title }
                .focusable().onPointerEvent(PointerEventType.Scroll) {
                if (r.flowBack) return@onPointerEvent
                val delta = it.changes.first().scrollDelta
                val step = wheel.step(if (abs(delta.x) > abs(delta.y)) delta.x else delta.y, it.changes.first().uptimeMillis)
                if (step != 0) move(r.flowIndex + step)
                it.changes.forEach { c -> c.consume() }
            }.pointerInput(cards, row, geom, r.flowBack) {
                if (r.flowBack) return@pointerInput
                val velocity = VelocityTracker()
                var pos = 0f
                detectHorizontalDragGestures(
                    onDragStart = { stage.requestFocus(); velocity.resetTracking(); pos = motion.position },
                    onDragEnd = {
                        val v = -velocity.calculateVelocity().x / geom.dragStep
                        move(CoverFlowPhysics.settleTarget(CoverFlowPhysics.rubberBand(pos, cards.size), v, cards.size).toInt())
                        motion.finish(v)
                    },
                    onDragCancel = { motion.finish() },
                ) { change, dx ->
                    velocity.addPosition(change.uptimeMillis, change.position)
                    pos -= dx / geom.dragStep
                    motion.drag(CoverFlowPhysics.rubberBand(pos, cards.size))
                    move(pos.roundToInt())
                    change.consume()
                }
            }
            Box(slide, Alignment.TopCenter) {
                val floorColor = CoverFlowReflection.placeholderColor(dark)
                for (i in geom.visibleRange(caption.toFloat(), count)) {
                    val item = cards[i]
                    key(item.identity) {
                        val back = i == index && showingBack
                        val image = rememberArtwork(item.cover, if (d.density >= 1.5f) 800 else 400)
                        Column(Modifier.width(side).zIndex(-abs(i - depth))
                            .graphicsLayer {
                                val distance = i - motion.position
                                val pose = geom.pose(distance, flip)
                                translationX = geom.x(distance) + geom.spread(distance, min(1f, flip))
                                translationY = geom.centerY - geom.side / 2f
                                rotationY = pose.rotationY - if (back) 180f else 0f
                                cameraDistance = pose.cameraDistance
                                scaleX = pose.scale
                                scaleY = pose.scale
                                transformOrigin = TransformOrigin(.5f, geom.pivotY)
                            }) {
                            Box(Modifier.size(side).clip(if (back) round else RectangleShape).background(colors.surface)) {
                                if (back) {
                                    if (item.index < 0) LazyColumn(Modifier.fillMaxSize(),
                                        state = r.scrolls.getOrPut("flow" to item.identity) { LazyListState() },
                                        contentPadding = PaddingValues(7.dp)) {
                                        itemsIndexed(tracks, key = { n, song -> "${song.key}:${song.installation}:$n" },
                                            contentType = { _, _ -> "track" }) { n, song ->
                                            if (side >= 276.dp) Track(tracks, n) { playFromRoute(tracks, n) }
                                            else ContentMenu(song.key, { actions(song) }) {
                                                Row(Modifier.fillMaxWidth().clip(small).contentAction {
                                                    playFromRoute(tracks, n)
                                                }.padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
                                                    Column(Modifier.weight(1f)) {
                                                        Line(song.title)
                                                        Caption(song.artist)
                                                    }
                                                    if (side >= 160.dp) Heart(song)
                                                    if (side >= 108.dp) More(song)
                                                }
                                            }
                                        }
                                        item {
                                            when {
                                                details?.loading == true -> Caption("正在加载歌曲…")
                                                details?.error != null -> {
                                                    Caption(details.error.orEmpty())
                                                    Pill("重试") { details.more() }
                                                }
                                                details?.page?.more == true -> Pill("加载更多") { details.more() }
                                                tracks.isEmpty() -> Caption("暂无歌曲")
                                            }
                                        }
                                    } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
                                        Arrangement.spacedBy(8.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                                        if (side >= 240.dp) FlowFace(image, dark, Modifier.size((side * .37f).coerceAtMost(178.dp)).clip(small))
                                        Title(item.title, size = if (side >= 300.dp) 21 else 16)
                                        Caption(listOf(item.subtitle,item.cover?.album.orEmpty()).filter(String::isNotBlank)
                                            .distinct().joinToString(" · "))
                                        item.cover?.durationMs?.takeIf { it > 0 }?.let { Caption(time(it)) }
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Pill(if (active && playing) "暂停" else "播放",
                                                if (active && playing) R.Pause else R.PlayArrow, strong = true) { play() }
                                            Pill("歌曲详情") { go(Page.Detail, song = item.cover) }
                                        }
                                    }
                                } else {
                                    FlowFace(image, dark, Modifier.fillMaxSize())
                                    item.entry?.let { listing ->
                                        val provider = sourcesById[listing.sourceId]
                                        if (provider != null) {
                                            Box(Modifier.padding(side * .03565f).size(side * .1413f)
                                                .background(Color.Black.copy(.14f), CircleShape), Alignment.Center) {
                                                PlatformMark(provider, (side.value * .116f).roundToInt(), Color.White)
                                            }
                                        }
                                    }
                                    // Dimming follows the spring. Keep it on its own layer so the
                                    // cover bitmap is not resampled on every animation frame.
                                    Box(Modifier.fillMaxSize().graphicsLayer {
                                        alpha = geom.dimming(i - motion.position)
                                    }.background(floor)
                                        .semantics { contentDescription = item.title; selected = i == index }
                                        .focusProperties { canFocus = false }
                                        .contentAction {
                                            stage.requestFocus()
                                            if (i == index && centered) open() else move(i)
                                        })
                                    if (i == index && centered && item.entry?.category != Category.SHELF && side >= 95.dp) {
                                        val diameter = (side.value * .17f).roundToInt().coerceIn(36,48)
                                        val loading = item.entry != null && item.entry == pendingEntry || active && playback.loading
                                        Box(Modifier.align(Alignment.TopEnd).padding(8.dp)
                                            .graphicsLayer { alpha = (1f - abs(i - motion.position) * 2).coerceIn(0f, 1f) }
                                            .size(diameter.dp).background(Color.Black.copy(.45f), CircleShape)
                                            .border(.5.dp,Color.White.copy(.25f),CircleShape), Alignment.Center) {
                                            CompositionLocalProvider(LocalContentColor provides Color.White) {
                                                if (loading) CircularProgressIndicator(Modifier.size(17.dp),color = Color.White,strokeWidth = 2.dp)
                                                else Glyph(if (active && playing) R.Pause else R.PlayArrow,
                                                    if (active && playing) "暂停" else "播放", size = (diameter * .42f).roundToInt(),
                                                    hit = diameter) { stage.requestFocus(); play() }
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(1.dp))
                            Box(Modifier.width(side).height(side * CoverFlowGeometry.REFLECTION_RATIO).clearAndSetSemantics {}) {
                                Canvas(Modifier.fillMaxSize().graphicsLayer { clip = false }) {
                                    clipRect {
                                        drawRect(floorColor)
                                        val picture = image.picture
                                        if (picture != null) {
                                            val s = size.width
                                            val pw = picture.width
                                            val ph = picture.height
                                            val crop = minOf(pw, ph)
                                            withTransform({
                                                translate(0f, s)
                                                scale(1f, -1f, pivot = Offset.Zero)
                                            }) {
                                                drawImage(
                                                    picture,
                                                    IntOffset((pw - crop) / 2, (ph - crop) / 2),
                                                    IntSize(crop, crop),
                                                    dstSize = IntSize(s.roundToInt(), s.roundToInt()),
                                                    filterQuality = FilterQuality.Medium,
                                                )
                                            }
                                        }
                                        drawRect(reflection)
                                        // Seal the last transformed pixel of the mirrored bitmap.
                                        val seal = 1.dp.toPx()
                                        drawRect(floor, topLeft = Offset(0f, size.height - seal), size = Size(size.width, seal))
                                    }
                                }
                                Box(Modifier.fillMaxSize().padding(bottom = 1.dp).graphicsLayer {
                                    alpha = geom.dimming(i - motion.position)
                                }.background(floor))
                            }
                        }
                    }
                }
            }
        }
        Row(Modifier.padding(top = captionTop).widthIn(max = 680.dp).fillMaxWidth().align(Alignment.TopCenter)
            .padding(horizontal = 18.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Glyph(R.ChevronLeft, "上一张", enabled = index > 0) { stage.requestFocus(); move(index - 1) }
            Column(Modifier.weight(1f).clip(small).contentAction { stage.requestFocus(); open() }
                .semantics { stateDescription = "第 ${caption + 1} 张，共 ${cards.size} 张" },
                verticalArrangement = Arrangement.spacedBy(3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val ink = MaterialTheme.typography.bodyMedium.copy(
                    shadow = Shadow(floor.copy(.8f), blurRadius = with(LocalDensity.current) { 4.dp.toPx() }))
                Text(cards[caption].title, style = ink, fontSize = 17.sp, lineHeight = 21.sp,
                    color = CoverFlowReflection.titleColor(dark), fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(cards[caption].subtitle, style = ink, fontSize = 13.sp, lineHeight = 17.sp,
                    color = CoverFlowReflection.subtitleColor(dark),
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            Glyph(R.ChevronRight, "下一张", enabled = index < cards.lastIndex) { stage.requestFocus(); move(index + 1) }
        }
        Row(Modifier.align(Alignment.TopEnd).padding(horizontal = 20.dp, vertical = 4.dp), Arrangement.spacedBy(6.dp)) {
            if (card.versions.isNotEmpty()) {
                val choices = card.versions.filter { it.catalogAccess(sourcesById[it.sourceId]) != CatalogAccess.Unavailable }
                if (choices.size > 1) Choices("其他平台", choices.map { variant ->
                    (sourcesById[variant.sourceId]?.name ?: variant.sourceId) to {
                        go(Page.Detail, variant.sourceId, entry = variant)
                    }
                })
            }
            if (card.entry != null || card.playlist != null) Pill("详情") { showDetail() }
            if (entry?.category != Category.SHELF) Pill(if (r.flowBack) "翻回" else "翻面") { flipCard() }
        }
    }
}

@Composable
private fun FlowFace(image: ArtworkImage, dark: Boolean, modifier: Modifier) {
    Box(modifier.background(CoverFlowReflection.placeholderColor(dark)), Alignment.Center) {
        when {
            image.picture != null -> Image(image.picture, null, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium)
            image.failure != null -> Icon(R.ErrorOutline, image.failure, Modifier.fillMaxSize(.16f), colors.onSurfaceVariant)
            else -> Icon(R.MusicNote, null, Modifier.fillMaxSize(.2f), CoverFlowReflection.placeholderIconColor(dark))
        }
    }
}

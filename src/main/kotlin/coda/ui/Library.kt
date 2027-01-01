// SPDX-License-Identifier: AGPL-3.0-or-later
@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.semantics.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.*
import coda.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.foundation.shape.CircleShape

internal enum class ShortcutLayout { Full, Main, Icons, Menu }

internal fun shortcutLayout(width: Float, main: Float, full: Float): ShortcutLayout = when {
    width >= full -> ShortcutLayout.Full
    width >= main -> ShortcutLayout.Main
    width >= 168f -> ShortcutLayout.Icons
    else -> ShortcutLayout.Menu
}

@Composable
private fun Session.LibraryShortcuts(providers: List<Source>) {
    // LibraryAccountHeader always keeps three shortcuts; collections leads More.
    val main = libraryLinks.take(3)
    val extras = buildList {
        if (compactWindow || providers.any { src -> src.members.any { it in collectionMembers } })
            add(libraryLinks.last())
        add(Shortcut(Page.Reports, Page.Reports.label, R.BarChart))
        add(Shortcut(Page.Likes, "我喜欢", R.StarBorder))
        add(Shortcut(Page.Transfer, Page.Transfer.label, R.SyncAlt))
    }
    fun open(page: Page) = if (page == Page.Cloud) shortcut(page) else go(page)
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = androidx.compose.ui.platform.LocalDensity.current
        fun width(items: List<Shortcut>): Float = with(density) {
            items.sumOf { measurer.measure(it.label, style).size.width }.toDp().value + items.size * 62f - 8f
        }
        val mode = shortcutLayout(maxWidth.value, width(main) + 52,
            if (compactWindow) Float.POSITIVE_INFINITY else width(main + extras))
        val icons = mode == ShortcutLayout.Icons
        val side = if (icons) minOf(48.dp, (maxWidth - 8.dp * main.size) / (main.size + 1)) else 44.dp
        val visible = when (mode) {
            ShortcutLayout.Full -> main + extras
            ShortcutLayout.Menu -> emptyList()
            else -> main
        }
        Row(Modifier.fillMaxWidth(), if (icons) Arrangement.SpaceBetween else Arrangement.spacedBy(8.dp)) {
            visible.forEach { item ->
                Row(Modifier.height(side).clip(CircleShape).background(colors.surface)
                    .border(1.dp, colors.outlineVariant.copy(.6f), CircleShape)
                    .control(true, { open(item.page) })
                    .then(if (icons) Modifier.width(side) else Modifier.padding(horizontal = 16.dp)),
                    Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                    val ink = colors.onSurface
                    Icon(item.icon, if (icons) item.label else null, Modifier.size(if (icons) 20.dp else 16.dp), ink)
                    if (!icons) Line(item.label, size = 14, color = ink, weight = FontWeight.SemiBold)
                }
            }
            if (mode != ShortcutLayout.Full) {
                var expanded by remember { mutableStateOf(false) }
                Box(Modifier.background(colors.surface, CircleShape).border(1.dp, colors.outlineVariant, CircleShape)) {
                    Glyph(R.MoreHoriz, "更多操作", hit = side.value.toInt()) { expanded = true }
                    CodaMenu(expanded, { expanded = false }) {
                        for (item in (main + extras).drop(visible.size))
                            Menu(item.label, item.icon) {
                                expanded = false
                                open(item.page)
                            }
                        if (compactWindow) {
                            HorizontalDivider()
                            Menu("插件与音源", R.Extension) { expanded = false; go(Page.Plugins) }
                            Menu("刷新音乐库", R.Refresh, enabled = busy == 0) { expanded = false; refresh++ }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.LibraryHeader() {
    val services by online.state.collectAsState()
    val providers = aggregate(services.sources).filter { !it.account.isNullOrBlank() }
    val canLogin = services.sources.any { it.canSignIn() }
    val accounts = providers.mapNotNull { src ->
        services.accounts.find { it.sourceId == src.id && it.id == src.account }?.let { src to it }
    }
    val next = services.platformStep()
    val accountPage = if (accounts.isNotEmpty() || canLogin) Page.Account else next.page
    if (!compactWindow || nav.canPop) Bar {
        Title("音乐库", Modifier.weight(1f), 27)
        Glyph(R.Extension, "插件与音源") { go(Page.Plugins) }
        Glyph(R.Refresh, "刷新音乐库", enabled = busy == 0) { refresh++ }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = if (compactWindow) 18.dp else 26.dp)) {
        val side = if (maxWidth < 360.dp) 72 else 100
        val step = if (maxWidth >= 600.dp) 40 else 14
        val shown = accounts.take(3)
        Row(Modifier.fillMaxWidth().height(100.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Box(Modifier.width((side + step * (shown.size - 1).coerceAtLeast(0)).dp).height(side.dp)) {
                if (shown.isEmpty()) Box(Modifier.size(side.dp).clip(CircleShape)
                    .background(colors.onSurface.copy(.08f)).contentAction { go(accountPage) }, Alignment.Center) {
                    Icon(R.Person, "平台账户", Modifier.size((side * .4f).dp), colors.onSurfaceVariant)
                }
                shown.indices.reversed().forEach { i ->
                    val (source, account) = shown[i]
                    Box(Modifier.offset(x = (step * i).dp).clip(CircleShape)
                        .border(2.dp, colors.background, CircleShape).contentAction { go(Page.Account) }) {
                        AccountAvatar(source, account, side)
                    }
                }
            }
            Column(Modifier.weight(1f).fillMaxHeight(), Arrangement.SpaceBetween) {
                val platforms = accounts.joinToString(" · ") { it.first.name }.ifBlank { "Coda" }
                if (compactWindow && titleBar == null) AccountSwitcher(inlineLabel = platforms) else Caption(platforms, size = 13)
                Line(accounts.firstOrNull()?.second?.name ?: if (canLogin) "登录音乐平台" else next.label,
                    Modifier.clip(small).contentAction { go(accountPage) }, 21,
                    if (accounts.isEmpty()) colors.primary else colors.onSurface, FontWeight.Bold)
                LibraryShortcuts(providers)
            }
        }
    }
}

@Composable
private fun Session.LocalLibraryHeader(data: CollectionState) {
    val state = route.scrolls.getOrPut("local-playlists") { LazyListState() }
    Bar {
        Title("本地歌单", Modifier.weight(1f), 17)
        if (data.playlists.isNotEmpty() && (state.canScrollForward || state.canScrollBackward)) Arrows(state)
        if (data.playlists.isNotEmpty()) Choices("全部歌单", data.playlists.map { list ->
            list.name to { go(Page.Playlist, list.id) }
        })
        Pill("新建歌单", R.Add) { create() }
    }
    if (data.playlists.isNotEmpty()) BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = shelfWidth(maxWidth.value, data.playlists.size, 212f, 288f, 10f).dp
        LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            items(data.playlists, key = { it.id }) { list ->
                ContentMenu(list.id, {
                    buildList {
                        if (list.songs.isNotEmpty()) add("播放" to { playFromRoute(list.songs) })
                        add("打开歌单" to { go(Page.Playlist, list.id) })
                        add("重命名" to { renameLocal(list) })
                        add("删除歌单" to { deleteLocal(list) })
                    }
                }) {
                    Row(Modifier.width(width).clip(small).background(colors.surface)
                        .border(1.dp, colors.outlineVariant, small)
                        .contentAction { go(Page.Playlist, list.id) }.padding(9.dp),
                        Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        Cover(list.songs.firstOrNull(), Modifier.size(44.dp), thumbnail = 44.dp)
                        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                            Line(list.name, size = 14)
                            Caption("${list.songs.size} 首歌曲")
                        }
                        if (list.songs.isNotEmpty()) Glyph(R.PlayArrow, "播放歌单") { playFromRoute(list.songs) }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(15.dp))
    if (data.local.isEmpty()) ContentGroup {
        Row(Modifier.fillMaxWidth().padding(14.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            ContentMark(R.FolderOpen, 42)
            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                Title("本地音乐", size = 16)
                Caption(if (data.scanning) "正在扫描音乐文件…" else "可直接拖入音乐文件或文件夹。")
            }
            Glyph(R.Refresh, "重新扫描", enabled = !data.scanning) { scan() }
        }
        Row(Modifier.padding(start = 14.dp, bottom = 14.dp), Arrangement.spacedBy(8.dp)) {
            ImportButtons(data.scanning)
        }
    } else BoxWithConstraints(Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 370.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Bar {
                Title("本地音乐", Modifier.weight(1f), 17)
                if (!stacked) ImportButtons(data.scanning)
                Glyph(R.Refresh, "重新扫描", enabled = !data.scanning) { scan() }
            }
            if (stacked) Bar { ImportButtons(data.scanning) }
        }
    }
    if (data.scanning) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
}

@Composable
internal fun Session.ImportButtons(scanning: Boolean) {
    Pill("添加文件夹", R.CreateNewFolder, strong = library.state.value.local.isEmpty(), enabled = !scanning) { importFolder() }
    Pill("导入文件", R.Add, enabled = !scanning) { importFiles() }
}

internal fun Session.importFiles() = choose("导入音乐文件", multi = true, extensions = coda.library.audioExtensions.toList()) { scan(it) }

private fun Session.renameLocal(list: Playlist) {
    ask("歌单重命名", initial = list.name) { work { library.renamePlaylist(list.id, it) } }
}

private fun Session.deleteLocal(list: Playlist) {
    val r = route
    ask("删除本地歌单？", "将移除「${reviewLabel(list.name)}」及其中的 ${list.songs.size} 条歌曲记录。电脑里的音乐文件会保留。", "删除歌单", destructive = true) {
        work {
            library.deletePlaylist(list.id)
            if (route === r && r.page == Page.Playlist && r.id == list.id) {
                r.selected.clear()
                back()
            }
        }
    }
}

internal val trackSortLabels = listOf("默认顺序", "歌曲名", "歌手名", "专辑名", "时长", "默认倒序")

internal fun Route.changeTrackSort(index: Int) {
    if (sort == index) return
    sort = index
    selected.resetAnchor()
    if (page != Page.Library) scroll.requestScrollToItem(0)
    scrolls["artistSongs"]?.requestScrollToItem(0)
}

// Keep the lazy list extent while computing, without exposing stale rows to click or selection.
internal fun LazyListScope.filteringRows(count: Int, columns: Int, height: Int) {
    items((count + columns - 1) / columns, contentType = { "filtering" }) {
        Row(Modifier.fillMaxWidth().height(height.dp), Arrangement.spacedBy(24.dp), Alignment.CenterVertically) {
            repeat(columns) {
                Row(Modifier.weight(1f).padding(horizontal = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    val tint = colors.onSurface.copy(.065f)
                    Spacer(Modifier.size((height - 16).dp).background(tint, small))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Spacer(Modifier.fillMaxWidth(.55f).height(11.dp).background(tint, small))
                        Spacer(Modifier.fillMaxWidth(.35f).height(9.dp).background(tint, small))
                    }
                }
            }
        }
    }
}

@Composable
internal fun Session.LibraryView(data: CollectionState, recent: Recents? = null) {
    val r = route
    val list = if (r.page == Page.Playlist) data.playlists.find { it.id == r.id } else null
    val songs = when (r.page) {
        Page.Playlist -> list?.songs.orEmpty()
        Page.Likes -> data.favorites
        Page.History -> requireNotNull(recent).tracks.orEmpty()
        else -> data.local
    }
    val result = r.rememberLibraryRows(songs) { it }
    val sorted = result.orEmpty()
    val trackRows = rememberTrackRows(sorted)
    if (r.hasTrackLocator) LocateTrack(result, songs) { trackRows.locate(r, player.state.value.currentId, it) }
    SelectKeys(if (recent?.loading == true) null else result)
    val split = list != null || recent != null || r.page == Page.Likes
    val onlineSections = if (r.page == Page.Library) onlineLibrarySections() else null
    CollectionPage(split, tracks = trackRows, header = {
        if (split) {
            if (recent != null) RecentsBar(recent, flow = false)
            Field(r.filter, if (list != null) "在歌单中搜索" else "搜索歌曲、歌手或专辑",
                Modifier.fillMaxWidth().padding(bottom = 8.dp), search = true) {
                r.filter = it
                r.scroll.requestScrollToItem(0)
                r.selected.clear()
            }
            DetailHeader(list?.name ?: r.page.label, recent?.label ?: if (list != null) "本地歌单" else "本地音乐库",
                remember(songs) { detailMetadata(null, songs, false) }, songs.firstOrNull(),
                artist = false, tracks = sorted, loading = recent?.loading == true || result == null, leading = { hit ->
                    Box(Modifier.clip(androidx.compose.foundation.shape.CircleShape).background(colors.onSurface.copy(.055f))) {
                        when {
                            list != null -> Glyph(R.Edit, "歌单重命名", hit = hit, size = 20) { renameLocal(list) }
                            else -> Glyph(R.Shuffle, "随机播放", hit = hit, size = 20,
                                enabled = sorted.isNotEmpty()) { playFromRoute(sorted.shuffled(), radio = false) }
                        }
                    }
                }, extra = when {
                    recent != null -> recentActions(recent)
                    list != null -> listOf("删除歌单" to { deleteLocal(list) })
                    else -> emptyList()
                })
        } else {
            if (r.page == Page.Library) LibraryHeader()
            else Title(r.page.label, size = 26)
        }
    }) { columns ->
        if (onlineSections != null) {
            onlineSections()
            item("localLibrary") { LocalLibraryHeader(data) }
        }
        if (!split) item("localSearch") {
            Spacer(Modifier.height(12.dp))
            if (songs.isNotEmpty()) {
                Bar {
                    Field(r.filter, "筛选歌曲、歌手或专辑", Modifier.weight(1f), search = true) {
                        r.filter = it
                        r.selected.clear()
                    }
                    Choices(trackSortLabels[r.sort], trackSortLabels.mapIndexed { i, label -> label to { r.changeTrackSort(i) } }, Mirror.Sort)
                }
                Actions(sorted)
            }
        }
        if (recent?.loading == true) filteringRows(8, columns, if (compactWindow) 54 else 64)
        else if (recent?.error != null) item { RecentFailure(recent) }
        else if (result == null) filteringRows(songs.size, columns, if (compactWindow) 54 else 64)
        else if (sorted.isEmpty() && (r.page != Page.Library || songs.isNotEmpty())) item {
            when {
                songs.isNotEmpty() -> Blank(R.SearchOff, "没有匹配的歌曲", "试试更短的关键词")
                recent != null -> Blank(R.Schedule, "暂无播放记录", "这里会显示${recent.label}最近播放的歌曲。")
                r.page == Page.Playlist && list == null -> Blank(R.ErrorOutline, "歌单不存在", "可能已在其他设备删除")
                else -> Blank(R.MusicNote, "这里还没有歌曲", "从音乐库播放、收藏歌曲，或通过右键菜单加入歌单。") {
                    Pill("打开音乐库") { go(Page.Library) }
                }
            }
        }
        collectionTracks(this@LibraryView, trackRows, columns)
    }
}

@Composable
internal fun Session.Actions(songs: List<Song>, modifier: Modifier = Modifier.fillMaxWidth(), inline: Boolean = false) {
    if (songs.isEmpty()) return
    Row(modifier.padding(vertical = if (inline) 0.dp else 9.dp),
        Arrangement.spacedBy(if (inline) 4.dp else 6.dp), Alignment.CenterVertically) {
        Pill(if (route.member == "getPersonalFm") "播放电台" else "播放全部", R.PlayArrow, true) { playFromRoute(songs) }
        Glyph(R.SelectAll, "选择全部歌曲") { route.selected.include(songs) }
        Glyph(R.Shuffle, "打乱后播放") { playFromRoute(songs.shuffled(), radio = false) }
        Glyph(Mirror.QueueMusic, "全部加入队列") { enqueueFromRoute(songs, announce = true) }
        AddTracksMenu({ songs })
        Box(Modifier.weight(1f), Alignment.CenterEnd) { Caption("共 ${songs.size} 首") }
    }
}

internal fun LazyListScope.tracks(ui: Session, songs: List<Song>, identities: List<String> = stableTrackKeys(songs)) {
    items(songs.size, key = { identities[it] }, contentType = { "song" }) { i ->
        ui.Track(songs, i) { ui.playFromRoute(songs, i) }
    }
}

@Composable
internal fun Session.Track(songs: List<Song>, index: Int, versions: List<Song> = emptyList(),
                           divider: Boolean = false, rail: LazyListState? = null, play: () -> Unit) {
    val song = songs[index]
    val r = route
    val flow = !compactWindow && r.canFlow() && (r.flowOverride ?: flowDefault)
    val songKey = remember(song) { song.key }
    val chosen = !flow && songKey in r.selected
    var ctrl by remember(songKey) { mutableStateOf(false) }
    var shift by remember(songKey) { mutableStateOf(false) }
    val playing by remember(this, r, song, versions) {
        derivedStateOf(structuralEqualityPolicy()) { song.showsCurrentTrack(currentSong, versions, r.selected) }
    }
    var showVersions by remember(songKey) { mutableStateOf(false) }
    val versionMenu: (() -> Unit)? = if (versions.size > 1) ({ showVersions = true }) else null
    // A local-only search has no category tabs. The saved "combined" preference
    // may still be true, but a full list needs its duration and More button.
    val dense = r.page == Page.Home || r.page == Page.Search && rail != null
    val tight = dense || compactWindow
    val artSize = if (dense) 44.dp else if (compactWindow) 40.dp else 48.dp
    val interaction = remember(songKey) { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val source by remember(song.sourceId, flow) {
        derivedStateOf { if (flow || song.sourceId == "local") null else sourceIndex[song.sourceId] }
    }
    val currentSource = source
    val relations = remember(song, currentSource) {
        if (currentSource == null) emptyList() else runCatching { song.relations(currentSource) }.getOrDefault(emptyList())
    }
    val album = relations.firstOrNull { it.category == Category.ALBUM && !r.isCurrentEntry(it) }
    val artists = relations.filter { it.category == Category.ARTIST && !r.isCurrentEntry(it) }
    val pending = song.pendingLocal
    val open = if (pending) ({ matchLocalFile(song) }) else play
    fun activate(action: () -> Unit) {
        if (!flow && (ctrl || shift || r.selected.isNotEmpty())) r.pick(songs, index, shift, rail) else action()
        ctrl = false
        shift = false
    }
    val inset = if (compactWindow || flow) 6.dp else 12.dp
    val gap = if (compactWindow || flow) 7.dp else 12.dp
    val stroke = colors.onSurface.copy(.075f)
    val items = {
        val select = if (flow) emptyList()
            else listOf((if (chosen) "取消选择" else "选择") to { r.pick(songs, index, false, rail) })
        val playback = if (pending) emptyList() else listOf("播放" to play)
        val versionsAction = if (versionMenu == null) emptyList() else listOf("跨平台版本" to versionMenu)
        playback + versionsAction + select + actions(song)
    }
    ContentMenu(songKey, items) {
        Row(Modifier.fillMaxWidth().height(if (dense) 56.dp else if (compactWindow) 54.dp else 64.dp).clip(small)
            .drawBehind {
                if (divider && !chosen && !hovered) {
                    val y = size.height - .5f
                    drawLine(stroke, Offset((artSize + inset + gap).toPx(), y), Offset(size.width - inset.toPx(), y), 1f)
                }
            }
            .background(if (chosen) colors.primaryContainer else Color.Transparent)
            .semantics { selected = chosen }
            .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) {
                ctrl = it.keyboardModifiers.isCtrlPressed
                shift = it.keyboardModifiers.isShiftPressed
            }
            .contentAction(interaction = interaction) { activate(open) }.padding(horizontal = inset),
            Arrangement.spacedBy(gap), Alignment.CenterVertically) {
            val cover = Modifier.size(artSize).clip(small)
            Box(cover, Alignment.Center) {
                Cover(song, Modifier.fillMaxSize(), thumbnail = artSize)
                if (chosen || playing && !dense || hovered) {
                    Box(Modifier.matchParentSize().background(Color.Black.copy(.44f)))
                    when {
                        chosen -> Icon(R.CheckCircle, "已选中", tint = Color.White)
                        playing && !dense -> TrackIndicator(24, Color.White)
                        r.selected.isNotEmpty() -> Icon(R.Add, "选择", tint = Color.White)
                        else -> Icon(R.PlayArrow, "播放", tint = Color.White)
                    }
                }
            }
            Column(Modifier.weight(1f), Arrangement.spacedBy(if (dense) 2.dp else 3.dp)) {
                Line(song.title, size = 13, weight = FontWeight.Medium, color = if (playing) colors.primary else colors.onSurface)
                val artist = song.artist.ifBlank { "未知歌手" }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (versionMenu != null && tight) {
                        SearchVersions(versions, compact = true, expanded = showVersions) { showVersions = it }
                        Spacer(Modifier.width(4.dp))
                    } else if (!flow && currentSource != null &&
                        (r.page == Page.Search && versions.size == 1 && r.platform.isBlank() ||
                            r.page == Page.History && r.recentSource !is RecentSource.Platform ||
                            r.page == Page.Cloud && r.filter.isBlank()) &&
                        (song.installation.isBlank() || song.installation == currentSource.installation)) {
                        PlatformMark(currentSource,14,colors.onSurfaceVariant)
                        Spacer(Modifier.width(3.dp))
                    }
                    if (pending) Caption("待匹配 · $artist")
                    else if (artists.isEmpty() && album != null) {
                        Caption(artist)
                        Caption(" - " + song.album.ifBlank { album.title }, Modifier.clip(small).contentAction {
                            activate { go(Page.Detail, album.sourceId, entry = album) }
                        })
                    } else if (artists.isEmpty()) Caption(if (song.album.isBlank()) artist else "$artist - ${song.album}")
                    else Row(verticalAlignment = Alignment.CenterVertically) {
                        var choosing by remember(songKey) { mutableStateOf(false) }
                        Box {
                            Caption(artist, Modifier.clip(small).contentAction {
                                activate {
                                    val target = artists.singleOrNull()?.takeIf { it.title == artist }
                                    if (target == null) choosing = true else go(Page.Detail, target.sourceId, entry = target)
                                }
                            })
                            CodaMenu(choosing, { choosing = false }) {
                                artists.forEach { target ->
                                    Menu(target.title) { choosing = false; go(Page.Detail, target.sourceId, entry = target) }
                                }
                            }
                        }
                        if (album != null) Caption(" - " + song.album.ifBlank { album.title },
                            Modifier.clip(small).contentAction { activate { go(Page.Detail, album.sourceId, entry = album) } })
                        else if (song.album.isNotBlank()) Caption(" - ${song.album}")
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (versionMenu != null && !tight)
                    SearchVersions(versions, compact = false, expanded = showVersions) { showVersions = it }
                if (dense && song.sourceId != "local") Box(Modifier.size(22.dp), Alignment.Center) {
                    if (hovered) Glyph(R.ArrowDownward, "下载", size = 15, hit = 22) { requestDownloads(listOf(song)) }
                }
                Heart(song, inline = tight, reveal = !dense || hovered)
                // Reserve the same time column for short tracks, hours and unknown durations.
                Box(Modifier.width(48.dp), Alignment.CenterEnd) {
                    if (playing && dense) TrackIndicator(16, colors.primary)
                    else Line(remember(song.durationMs) { if (song.durationMs > 0) time(song.durationMs) else "–" }, size = 11,
                        color = colors.onSurfaceVariant.copy(.85f))
                }
                if (!dense || hovered && !compactWindow) More(song, versionMenu)
            }
        }
    }
    if (!dense && index < songs.lastIndex) HorizontalDivider(
        Modifier.padding(start = artSize + if (tight) 10.dp else 17.dp), thickness = .5.dp, color = colors.onSurface.copy(.06f))
}

@Composable
private fun Session.TrackIndicator(size: Int, tint: Color) {
    val player = playerDisplay
    val icon = Modifier.size(size.dp)
    when {
        player.loading -> Icon(R.HourglassEmpty, "正在载入", icon, tint)
        player.playing -> Icon(R.GraphicEq, "正在播放", icon, tint)
        else -> Icon(R.Pause, "已暂停", icon, tint)
    }
}

@Composable
internal fun Session.More(song: Song, versions: (() -> Unit)? = null) {
    var shown by remember(song.key) { mutableStateOf(false) }
    Box {
        Glyph(R.MoreHoriz, "更多操作") { shown = true }
        CodaMenu(shown, { shown = false }, Modifier.heightIn(max = 390.dp).widthIn(max = 330.dp)) {
            if (versions != null) Menu("跨平台版本", R.LibraryMusic) { shown = false; versions() }
            actions(song).forEach { (label, run) -> Menu(label) { shown = false; run() } }
        }
    }
}

internal fun Session.actions(song: Song, rowContext: Boolean = true): List<Pair<String, () -> Unit>> = buildList {
    val r = route
    if (song.pendingLocal) add("匹配本地文件" to { matchLocalFile(song) })
    add("收藏到歌单" to { openFavorite(song) })
    add((if (coda.online.SongLinks.forTrack(song) != null) "分享 · 复制链接" else "分享 · 复制歌曲信息") to { copyShare(song) })
    add("歌曲详情" to { go(Page.Detail, song = song) })
    add("下一首播放" to { enqueueFromRoute(listOf(song), next = true) })
    add("加入播放队列" to { enqueueFromRoute(listOf(song)) })
    add("版本与来源" to { go(Page.Matching, song = song) })
    if (song.sourceId == "local" && song.path != null) {
        add("打开所在目录" to {
            work {
                withContext(Dispatchers.IO) {
                    val folder = File(song.path).absoluteFile.parentFile
                    check(folder != null && folder.isDirectory) { "目录不存在或不可用" }
                    java.awt.Desktop.getDesktop().open(folder)
                }
            }
        })
        add("编辑资料" to { editLocal(song) })
        add("隐藏" to { hideLocal(song) })
    }
    if (song.sourceId != "local") {
        add("下载" to { requestDownloads(listOf(song)) })
        addAll(remoteActions(song,rowContext))
    }
    if (rowContext && r.page == Page.Playlist && !full) add("从歌单移除" to { work { library.remove(r.id, song) } })
}

private fun bytes(value: Long) = if (value < 1048576) "${value / 1024} KB" else "%.1f MB".format(value / 1048576.0)

@Composable
internal fun Session.Downloads(data: CollectionState) {
    val jobs = data.downloads
    val (downloads, pending) = remember(jobs) { jobs.partition { it.status == DownloadStatus.COMPLETE } }
    val r = route
    val isPending = route.page == Page.Pending
    val result = if (isPending) pending else r.rememberLibraryRows(downloads) { it.song }
    val items = result.orEmpty()
    val chosen = requireNotNull(r.downloadPicks)
    val active = remember(items, chosen) { derivedStateOf { chosen.ordered(items) } }.value
    if (result != null && active.size < chosen.size) SideEffect { chosen.retain(active) }
    fun changeStatus(list: List<Download>, apply: suspend (Set<String>) -> Int) {
        val snapshot = chosen.snapshot()
        val ids = list.mapTo(HashSet.newHashSet(list.size)) { it.id }
        work {
            val count = apply(ids)
            chosen.complete(snapshot, ids)
            val skipped = ids.size - count
            notify(if (skipped == 0) "已处理 $count 个下载任务" else "已处理 $count 项，跳过状态已变化的 $skipped 项")
        }
    }
    fun removeSelected(list: List<Download>) {
        val snapshot = chosen.snapshot()
        val ids = list.mapTo(HashSet.newHashSet(list.size)) { it.id }
        work {
            val failed = hashSetOf<String>()
            val processed = if (isPending) {
                val result = library.cancelDownloads(ids)
                failed.addAll(result.failed)
                result.removed
            } else {
                // Completed files require individual content checks before deletion.
                for (job in list) {
                    val id = job.id
                    try { library.deleteDownload(id, true) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (_: Exception) { failed.add(id) }
                }
                ids.size - failed.size
            }
            val skipped = ids.size - failed.size - processed
            ids.removeAll(failed)
            chosen.complete(snapshot, ids)
            val kept = if (skipped == 0) "" else "，跳过状态已变化的 $skipped 项"
            notify("已处理 $processed 项，失败 ${failed.size} 项$kept")
        }
    }
    val keys by rememberUpdatedState(result)
    DisposableEffect(r) {
        selectionKeys = { e ->
            if (e.isCtrlPressed && e.key == Key.A) { chosen.all(keys); true }
            else false
        }
        onDispose { selectionKeys = null; chosen.clear() }
    }
    CollectionPage(split = !isPending, header = {
        if (isPending) Bar {
            Title(route.page.label, Modifier.weight(1f), 27)
            Pill("已下载", R.ChevronLeft) { chosen.clear(); back() }
            Glyph(R.SelectAll, "全选下载项", enabled = items.isNotEmpty()) { chosen.all(result) }
        } else {
            Field(r.filter, "在已下载中搜索", Modifier.fillMaxWidth().padding(bottom = 8.dp), search = true) {
                r.filter = it
                r.scroll.requestScrollToItem(0)
                chosen.clear()
            }
            DetailHeader("已下载", "本地音乐库", "${downloads.size} 首歌曲", downloads.firstOrNull()?.song,
                false, remember(items) { items.map { it.song } }, false, leading = { hit ->
                    Box(Modifier.clip(androidx.compose.foundation.shape.CircleShape).background(colors.onSurface.copy(.055f))) {
                        Glyph(R.Download, "下载任务", hit = hit, size = 20) { go(Page.Pending) }
                    }
                }, extra = emptyList(), downloads = items, selectAll = { chosen.all(result) })
        }
    }) { columns ->
        if (!isPending) item {
            Bar {
                Title("下载文件", Modifier.weight(1f), 17)
                Pill("下载任务 · ${pending.size}", R.Download) { go(Page.Pending) }
                Glyph(R.SelectAll, "全选下载项", enabled = items.isNotEmpty()) { chosen.all(result) }
            }
        }
        item {
            ContentGroup(Modifier.padding(vertical = 10.dp)) {
                Row(Modifier.fillMaxWidth().padding(12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    ContentMark(R.FolderOpen, 36)
                    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                        Line(data.downloadDir.ifBlank { "默认下载目录" })
                        Caption("此目录仅用于允许导出的歌曲。")
                    }
                    Pill("更改位置", enabled = busy == 0) {
                        choose("下载位置", true) { work { library.downloadDir(it.first()) } }
                    }
                }
            }
        }
        if (active.isNotEmpty()) stickyHeader {
            Row(Modifier.fillMaxWidth().background(colors.background).padding(vertical = 5.dp),
                Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Glyph(R.Clear, "取消选择") { chosen.clear() }
                Line("已选 ${active.size} 项", Modifier.weight(1f))
                if (isPending) {
                    val waiting = active.filter { it.status in runningStatuses }
                    val retry = active.filter { it.status in retryStatuses }
                    Pill("暂停", R.Pause, enabled = busy == 0 && waiting.isNotEmpty()) {
                        changeStatus(waiting, library::pauseDownloads)
                    }
                    Pill("重试", R.Refresh, enabled = busy == 0 && retry.isNotEmpty()) {
                        retryDownloads(retry) { wait -> changeStatus(retry) { ids -> library.retryDownloads(ids, wait) } }
                    }
                } else Glyph(R.PlayArrow, "播放所选") { player.playDownloads(active) }
                Pill(if (isPending) "取消任务" else "删除文件", R.DeleteOutline, enabled = busy == 0) {
                    confirmRemovingDownloads(active, isPending) { removeSelected(active) }
                }
            }
        }
        if (result == null) filteringRows(downloads.size, columns, 52)
        else if (items.isEmpty()) item {
            if (!isPending && downloads.isNotEmpty()) Blank(R.SearchOff, "没有匹配的歌曲", "试试其他歌名、歌手或专辑")
            else Blank(R.Download, if (!isPending) "暂无已下载歌曲" else "暂无任务", "在在线歌曲的更多菜单中选择下载。")
        }
        val cells = if (isPending) 1 else columns
        items((items.size + cells - 1) / cells, key = { items[it * cells].id }) { row ->
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp)) {
                repeat(cells) { column ->
                    Box(Modifier.weight(1f)) {
                        items.getOrNull(row * cells + column)?.let { d ->
                            key(d.id) { DownloadRow(items, row * cells + column, chosen) }
                        }
                    }
                }
            }
        }
    }
}

private val runningStatuses = setOf(DownloadStatus.QUEUED, DownloadStatus.WAITING, DownloadStatus.RUNNING)
private val retryStatuses = setOf(DownloadStatus.FAILED, DownloadStatus.PAUSED, DownloadStatus.WAITING)

internal fun downloadRemovalMessage(jobs: List<Download>, pending: Boolean): String = buildString {
    if (pending) append("将移除任务并丢弃未完成的进度。想保留进度请用「暂停」。已完成的文件会保留。")
    else {
        append("会永久删除这台电脑上的下载文件和记录，无法撤销。")
        if (jobs.all { it.file != null }) append("想保留文件，请在单首歌曲的菜单选「仅移除记录」。")
        else append("删除后将不能用这些副本离线播放。")
    }
    for (job in jobs.take(3)) append("\n· ").append(reviewLabel(job.song.title).take(48))
    if (jobs.size > 3) append("\n另有 ${jobs.size - 3} 项")
}

private fun Session.confirmRemovingDownloads(jobs: List<Download>, pending: Boolean, remove: () -> Unit) {
    if (jobs.isEmpty()) return
    val title = if (pending) "取消 ${jobs.size} 个下载任务？" else "删除 ${jobs.size} 个下载文件？"
    ask(title, downloadRemovalMessage(jobs, pending), if (pending) "移除任务" else "删除文件",
        destructive = true) { remove() }
}

@Composable
private fun Session.DownloadRow(items: List<Download>, index: Int, chosen: DownloadSelection) {
    val d = items[index]
    val finished = d.status == DownloadStatus.COMPLETE
    val running = d.status in runningStatuses
    val info = LocalWindowInfo.current
    val checked = d.id in chosen
    Row(Modifier.fillMaxWidth().height(52.dp).clip(small)
        .background(if (checked) colors.primaryContainer else Color.Transparent)
        .semantics { selected = checked }
        .contentAction {
            val keys = info.keyboardModifiers
            if (finished && chosen.size == 0 && !keys.isCtrlPressed && !keys.isShiftPressed)
                player.playDownloads(listOf(d))
            else chosen.pick(items, index, keys.isShiftPressed)
        }.padding(horizontal = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        CodaCheck(checked, { chosen.pick(items, index, info.keyboardModifiers.isShiftPressed) })
        Cover(d.song, Modifier.size(38.dp), thumbnail = 38.dp)
        Column(Modifier.weight(1f)) {
            Line(d.song.title)
            val label = when (d.status) {
                DownloadStatus.QUEUED -> "等待中"
                DownloadStatus.WAITING -> d.error ?: if (d.waitForUnmetered) "等待非计费网络" else "等待网络恢复"
                DownloadStatus.RUNNING -> "下载中"
                DownloadStatus.FAILED -> d.error ?: "下载失败"
                DownloadStatus.PAUSED -> "已暂停"
                DownloadStatus.COMPLETE -> if (d.file == null) "仅限本机离线播放" else "已下载"
            }
            // Only running jobs have samples. A completed library should not
            // wake a collector per visible row for every other file's progress.
            val live = if (d.status == DownloadStatus.RUNNING) remember(d.id) {
                library.transferProgress.map { it[d.id] }.distinctUntilChanged()
            }.collectAsState(library.transferProgress.value[d.id]).value else null
            val amount = live?.bytes ?: d.bytes
            val total = live?.total ?: d.total
            val tier = d.quality.takeIf(String::isNotBlank)?.let { qualityName(it) + " · " }.orEmpty()
            Line("$tier$label · ${bytes(amount)}" + if (!finished && total > 0) " / ${bytes(total)}" else "",
                size = 12, color = if (d.status == DownloadStatus.FAILED) colors.error else colors.onSurfaceVariant)
            if (running && total > 0) LinearProgressIndicator({ amount.toFloat() / total }, Modifier.fillMaxWidth())
        }
        if (d.status == DownloadStatus.FAILED && d.accessIssue != null) {
            Glyph(R.VerifiedUser, "权限引导") { accessGuide = AccessHelp(d.accessIssue,d.song.sourceId) }
        }
        if (finished) {
            Glyph(R.PlayArrow, "播放") { player.playDownloads(listOf(d)) }
            Glyph(R.FolderOpen, "打开所在目录", enabled = d.file != null) {
                work { withContext(Dispatchers.IO) { java.awt.Desktop.getDesktop().open(File(d.file!!).parentFile) } }
            }
        } else Glyph(if (running) R.Pause else R.Refresh, if (running) "暂停下载" else "继续下载", enabled = busy == 0) {
            if (running) work { library.pauseDownload(d.id) }
            else retryDownloads(listOf(d)) { wait -> work { library.retryDownload(d.id, wait) } }
        }
        var menu by remember { mutableStateOf(false) }
        Box {
            Glyph(R.MoreHoriz, "管理下载", enabled = busy == 0) { menu = true }
            CodaMenu(menu, { menu = false }) {
                if (d.status == DownloadStatus.WAITING) Menu("立即重试", R.Refresh) {
                    menu = false
                    retryDownloads(listOf(d)) { wait -> work { library.retryDownload(d.id, wait) } }
                }
                if (!finished) Menu("取消任务") {
                    menu = false
                    confirmRemovingDownloads(listOf(d), true) {
                        work { if (!library.cancelDownload(d.id)) notify("任务已结束，已下载的文件会保留") }
                    }
                }
                if (finished && d.file != null) Menu("仅移除记录") {
                    menu = false
                    ask("只移除下载记录？", "「${reviewLabel(d.song.title)}」将从已下载列表移除。音乐文件仍保存在原来的文件夹里。",
                        "移除记录", destructive = true) { work("已移除记录，文件已保留") { library.deleteDownload(d.id, false) } }
                }
                if (finished) Menu("同时删除文件") {
                    menu = false
                    confirmRemovingDownloads(listOf(d), false) { work { library.deleteDownload(d.id, true) } }
                }
            }
        }

    }
}

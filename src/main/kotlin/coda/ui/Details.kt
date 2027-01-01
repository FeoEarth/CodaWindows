// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.online.sections
import coda.online.editablePlaylist
import kotlinx.coroutines.*

private fun Session.mutate(source: String, action: String, entry: Entry? = null, song: Song? = null,
                           text: String = "", enabled: Boolean = true) {
    work("操作已完成") {
        online.mutate(source, action, entry, listOfNotNull(song), text, enabled)
        refresh++
    }
}

private fun Session.startHeartbeat(song: Song, playlist: Entry?) {
    val origin = route
    val previous = player.state.value.currentId
    work {
        val tracks = online.heartbeat(song, playlist)
        if (route === origin && player.state.value.currentId == previous) {
            if (tracks.isEmpty()) notify("当前来源未返回心动推荐") else player.play(tracks)
        }
    }
}

internal fun Session.remoteActions(song: Song,rowContext: Boolean): List<Pair<String, () -> Unit>> = buildList {
    val src = online.state.value.sources.find { it.id == song.sourceId } ?: return@buildList
    val members = src.members
    val r = route
    val context = rowContext && !full && r.id == src.id && src.account.orEmpty() == song.accountId
    val playlistEntry = (r.resolvedEntry ?: r.entry)?.takeIf { context && it.sourceId == src.id && it.accountId == song.accountId }
    if ("getIntelligenceList" in members) {
        val playlist = playlistEntry?.takeIf { it.category == Category.PLAYLIST }
        add("心动模式" to { startHeartbeat(song, playlist) })
    }
    if ("likeSong" in members && src.account != null && src.account == song.accountId) {
        // The collection sheet handles unconfirmed status and cross-platform
        // writes. Never expose mutually exclusive commands for the same song.
        favoriteIndex.includes(src,song)?.let { liked ->
            val label = if (liked) "从「${src.name}」的我喜欢移除" else "加入「${src.name}」的我喜欢"
            add(label to { toggleLike(song) })
        }
    }
    song.relations(src).filterNot(r::isCurrentEntry).forEach { entry ->
        add("前往" + entry.relationName() to { go(Page.Detail, src.id, entry = entry) })
    }
    if ("getComments" in members) add("评论" to { go(Page.Detail, song = song, member = "getComments") })
    if ("updatePlaylistTracks" in members) {
        if (playlistEntry?.editablePlaylist() == true) {
            add("从在线歌单移除" to {
                ask("从「${playlistEntry.title}」移除？", song.title, "移除", destructive = true) { mutate(src.id, "updatePlaylistTracks", playlistEntry, song, enabled = false) }
            })
        }
    }
    if (rowContext && !full && busy == 0 && r.canDeleteCloudSong(src,song)) {
        add("删除云盘歌曲" to {
            ask("从云盘永久删除？", "${src.name} · 《${song.title}》\n此操作无法撤销。", "删除", destructive = true) {
                work("已从云盘删除") {
                    online.mutate(src.id,"deleteCloudTrack",songs = listOf(song))
                    r.selected.remove(song.key)
                    refresh++
                }
            }
        })
    }
    if (context && r.member in setOf("getDailySongs", "getPersonalFm") && "dislikeSong" in members &&
        favoriteIndex.includes(src,song) != true && song.key !in favoriteKeys && busy == 0) {
        add("减少此类推荐" to {
            if (busy == 0 && route === r) work {
                val daily = r.member == "getDailySongs"
                val next = online.rejectRecommendation(song,daily)
                for (request in r.cached.values) {
                    val old = request.page
                    if (old.songs.any { it.key == song.key }) request.page = old.copy(
                        songs = old.songs.mapNotNull { if (it.key == song.key) next else it })
                }
                if (!daily && player.state.value.radioSource == src.id && player.state.value.song?.key == song.key)
                    player.next()
                notify(if (daily) "已更换推荐歌曲" else "已反馈")
            }
        })
    }
}

internal fun Route.artistSection(section: String): Route {
    val next = Route(Page.Detail, id, entry = entry, member = if (member == section) "" else section)
    next.tab = section
    if (section == "getArtistTracks") {
        next.query = query
        next.sort = sort
    }
    next.flowOverride = flowOverride
    next.cached.putAll(cached)
    return next
}

@Composable
internal fun Session.Details() {
    val r = route
    val song = r.song
    val entry = r.entry
    val services by online.state.collectAsState()
    val src = services.sources.find { it.id == (song?.sourceId ?: r.id) }
    val members = src?.members.orEmpty()
    val tabs = when {
        song != null -> mapOf("getComments" to "热门评论", "latest" to "最新评论", "getSimilarSongs" to "相似歌曲")
            .filterKeys { (if (it == "latest") "getComments" else it) in members }
        entry?.category == Category.ARTIST -> mapOf("getArtistDetail" to "热门歌曲", "getArtistTracks" to "全部歌曲",
            albumsTab to "专辑", singlesTab to "EP 与单曲", "getSimilarArtists" to "相似歌手").filterKeys { it.catalogMember() in members }
        entry != null -> mapOf("" to entry.title)
        else -> mapOf(r.member to sections[r.member].orEmpty())
    }
    val tab = r.tab.takeIf { it in tabs } ?: tabs.keys.firstOrNull()
    val member = if (entry?.category == Category.ARTIST) tab?.catalogMember() else tab
    val response = key(refresh, src, member, r.filter) {
        if (src != null && member != null) request(r, listOf(refresh, src, member, r.filter)) { offset ->
            when {
                song != null && tab == "getSimilarSongs" -> online.related(song)
                song != null -> online.comments(song, offset, if (tab == "latest") "latest" else "hot")
                entry != null -> online.detail(entry, offset, member)
                else -> online.browse(src.id, member, offset, r.filter)
            }
        } else null
    }
    val resolved = response?.page?.detail ?: entry
    SideEffect { r.resolvedEntry = resolved }
    if (response != null && !compactWindow && r.canFlow() && (r.flowOverride ?: flowDefault)) return RemoteFlow(response)
    val local by library.state.collectAsState()
    val related = remember(song, local.local) {
        if (song == null || song.sourceId != "local") emptyList() else local.local.filter {
            it.key != song.key && (song.album.isNotBlank() && it.album == song.album ||
                song.artist.isNotBlank() && it.artist == song.artist)
        }
    }
    val songSection = song == null && entry == null && r.member in setOf(
        "getDailySongs", "getRecommendedSongs", "getHomeSongs", "getLikedSongs", "getRecentSongs", "getCloudTracks")
    val collection = songSection || resolved?.category in setOf(Category.ALBUM, Category.PLAYLIST, Category.ARTIST)
    val artist = resolved?.category == Category.ARTIST
    val all = response?.page?.songs ?: related
    val filtered = if (collection) r.rememberLibraryRows(all, r.query, r.sort) { it } else all
    val displayed = filtered.orEmpty()
    val trackRows = rememberTrackRows(displayed)
    if (r.hasTrackLocator) LocateTrack(filtered, all, response) {
        val prefix = (if (songSection && src != null) 1 else 0) + (if (tabs.size > 1) 1 else 0)
        trackRows.locate(r, player.state.value.currentId, it, prefix)
    }
    val albumArtist = remember(resolved, src, all, response?.page?.more) {
        if (src == null || resolved?.category != Category.ALBUM) null
        else resolved.creditedArtist(src, all, response?.page?.more == false)
    }
    val releases = remember(artist, tab, response?.page?.entries) {
        if (artist && member == albumsTab) response?.page?.entries?.filter { it.isSingleRelease() == (tab == singlesTab) }
        else null
    }
    SelectKeys(filtered)
    val gridColumns = rememberCatalogColumns(r.scroll)
    val artistSongs = r.scrolls.getOrPut("artistSongs") { LazyListState() }
    CollectionPage(collection, tracks = trackRows, limit = if (song == null) feedMaxWidth else 944.dp, header = {
            if (song != null) {
                ContentGroup {
                    Row(Modifier.fillMaxWidth().padding(12.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                        val thumb = if (compactWindow) 68.dp else 88.dp
                        Cover(song, Modifier.size(thumb), thumbnail = thumb)
                        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                            Title(song.title, size = if (compactWindow) 18 else 22)
                            val links = remember(song, src) { src?.let(song::relations).orEmpty() }
                            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                                for ((kind, label) in listOf(Category.ARTIST to song.artist, Category.ALBUM to song.album)) {
                                    val targets = links.filter { it.category == kind && !r.isCurrentEntry(it) }
                                    if (label.isBlank() && targets.isEmpty()) continue
                                    var expanded by remember(kind, links) { mutableStateOf(false) }
                                    Box(Modifier.weight(1f, fill = false)) {
                                        val open = if (targets.isEmpty()) Modifier else Modifier.clip(small).action {
                                            val item = targets.singleOrNull()
                                            if (item == null) expanded = true
                                            else go(Page.Detail, item.sourceId, entry = item)
                                        }
                                        Line(label.ifBlank { targets.first().title }, open,
                                            color = if (targets.isEmpty()) colors.onSurfaceVariant else colors.primary)
                                        CodaMenu(expanded, { expanded = false }) {
                                            targets.forEach { item -> Menu(item.title) {
                                                expanded = false
                                                go(Page.Detail, item.sourceId, entry = item)
                                            } }
                                        }
                                    }
                                }
                                Caption(time(song.durationMs))
                            }
                            Caption(if (song.pendingLocal) "待匹配本地文件" else song.path ?: src?.name ?: "来源不可用")
                        }
                        if (song.pendingLocal) Glyph(R.FolderOpen, "匹配本地文件", true, size = 28) { matchLocalFile(song) }
                        else Glyph(R.PlayCircle, "播放", true, size = 28) { playFromRoute(listOf(song)) }
                        Heart(song)
                        More(song)
                    }
                }
            } else if (songSection) {
                val title = sections[r.member] ?: response?.page?.title.orEmpty()
                Field(r.query, "搜索歌曲、歌手或专辑", Modifier.fillMaxWidth().padding(bottom = 8.dp), search = true) {
                    r.query = it
                    r.scroll.requestScrollToItem(0)
                    r.selected.clear()
                }
                DetailHeader(title, src?.name ?: "来源不可用",
                    remember(all, response?.page?.more) { detailMetadata(null, all, response?.page?.more == true) },
                    all.firstOrNull(), false, displayed, response?.loading == true || filtered == null, leading = { hit ->
                        Box(Modifier.clip(CircleShape).background(colors.onSurface.copy(.055f))) {
                            Glyph(R.Refresh, "刷新", enabled = src != null && response?.loading != true,
                                hit = hit, size = 21) { refresh++ }
                        }
                    }, extra = emptyList())
            } else if (collection && resolved != null) {
                val hasSearch = !artist || tab in setOf("getArtistDetail", "getArtistTracks")
                if (hasSearch) {
                    Field(r.query, if (artist) "筛选歌手的歌曲" else if (resolved.category == Category.ALBUM) "在专辑中搜索" else "在歌单中搜索",
                        Modifier.fillMaxWidth().padding(bottom = 8.dp), search = true) {
                        r.query = it
                        r.scroll.requestScrollToItem(0)
                        if (artist) artistSongs.requestScrollToItem(0)
                        r.selected.clear()
                    }
                }
                val artistTracks = if (artist && tab !in setOf("getArtistTracks", "getArtistDetail")) {
                    val member = listOf("getArtistDetail", "getArtistTracks").firstOrNull { it in members }
                    if (member != null && src != null && entry != null)
                        request(r, listOf(refresh, src, member, "")) { online.detail(entry, it, member) }.page.songs
                    else emptyList()
                } else all
                CollectionHeader(resolved, src, response, if (artistTracks === all) displayed else artistTracks, artistTracks, albumArtist, hasSearch)
            } else {
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    val edge = if (compactWindow) 64.dp else 86.dp
                    if (resolved != null) Cover(resolved.artwork(), Modifier.size(edge)
                        .then(if (resolved.category == Category.ARTIST) Modifier.clip(CircleShape) else Modifier), thumbnail = edge)
                    Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                        Title(response?.page?.title?.takeIf { it.isNotEmpty() } ?: resolved?.title ?: sections[r.member].orEmpty(),
                            size = if (compactWindow && resolved != null) 21 else 26)
                        Caption(listOfNotNull(src?.name ?: "来源不可用", resolved?.subtitle?.takeIf { it.isNotBlank() })
                            .joinToString(" · "))
                    }
                    Glyph(R.Refresh, "刷新", enabled = src != null && response?.loading != true) { refresh++ }
                }
                if (src != null) SectionActions(src)
            }
    }) { columns ->
        if (songSection && src != null) item { SectionActions(src) }
        if (artist || tabs.size > 1 || song != null && tabs.isNotEmpty()) item {
            if (artist && tabs.isNotEmpty()) {
                Bar {
                    if (tab == "getArtistDetail" && "getArtistTracks" in tabs)
                        ShelfHeading("热门歌曲", Modifier.weight(1f), if (compactWindow) 19 else 22) { nav.push(r.artistSection("getArtistTracks")) }
                    else Title(tabs[tab] ?: "热门单曲", Modifier.weight(1f), if (compactWindow) 19 else 22)
                    if (tab == "getArtistDetail" && (artistSongs.canScrollForward || artistSongs.canScrollBackward))
                        Arrows(artistSongs)
                    fun show(id: String) {
                        if (tab != id) {
                            r.tab = id
                            r.query = ""
                            r.selected.clear()
                            r.scroll.requestScrollToItem(0)
                        }
                    }
                    if (tabs.size > 1) {
                        val selected = tabs.keys.indexOf(tab)
                        if (LocalPageLayout.current.wide) Segments(tabs.values.toList(), selected) { show(tabs.keys.elementAt(it)) }
                        else Choices("切换栏目", tabs.map { (id, label) -> label to { show(id) } }, selectedIndex = selected)
                    }
                }
            } else if (tabs.size > 1 || song != null && tabs.isNotEmpty())
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), Arrangement.spacedBy(6.dp)) {
                    tabs.forEach { (id, title) -> Pill(title, strong = tab == id) {
                        r.tab = id
                        r.selected.clear()
                    } }
                    if (song != null && tab in setOf("getComments", "latest") && "postComment" in members) {
                        Spacer(Modifier.weight(1f))
                        Glyph(R.Edit, "写评论", enabled = busy == 0) {
                            if (song.accountId.isBlank() || src?.account != song.accountId) go(Page.Account)
                            else post(song)
                        }
                    }
                }
        }
        if (response != null) {
            if (collection) {
                if (filtered == null) filteringRows(all.size, columns, if (compactWindow) 54 else 64)
                else if (displayed.isEmpty() && all.isNotEmpty()) item {
                    Blank(R.SearchOff, "没有匹配的歌曲", "只在已载入的歌曲中搜索。") {
                        Pill("清除搜索") { r.query = "" }
                    }
                }
                if (artist && tab == "getArtistDetail") {
                    item {
                        SongRail(displayed, rows = 7, state = artistSongs)
                    }
                } else collectionTracks(this@Details, trackRows, columns)
            }
            render(this@Details, response, song, showTracks = !collection,
                showEntries = !artist || member in setOf(albumsTab, "getSimilarArtists"),
                visibleEntries = releases, showDescription = resolved?.category !in setOf(Category.ALBUM, Category.PLAYLIST, Category.ARTIST),
                gridColumns = if (song == null) gridColumns else 0)
            if (artist && tab == "getArtistDetail" && entry != null && src != null) {
                for (shelf in listOf(albumsTab, "getSimilarArtists").filter { it in members }) {
                    item("artist:$shelf") { DiscographyShelf(r, src, entry, shelf) }
                }
            } else if (albumArtist != null && src != null && albumsTab in members && resolved != null) {
                item("album:other") { DiscographyShelf(r, src, albumArtist, albumsTab, resolved) }
            }
        } else if (song != null && song.sourceId == "local") {
            if (related.isNotEmpty()) {
                item { Title("同专辑或同歌手", Modifier.padding(vertical = 16.dp), 17) }
                tracks(this@Details, related)
            } else item {
                Row(Modifier.padding(vertical = 15.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Caption("本地暂无同专辑或同歌手的其他歌曲", Modifier.weight(1f))
                    Pill("版本与来源", R.Search) { go(Page.Matching, song = song) }
                }
            }
        } else item { Blank(R.CloudOff, "暂无更多详情", "来源不可用或未提供对应功能") }
    }
}

@Composable
internal fun Session.SectionActions(source: Source, member: String = route.member) {
    val r = route
    val sid = source.id
    when (member) {
        "getUserPlaylists" -> if ("createPlaylist" in source.members) Pill("新建私人歌单", R.Add) {
            ask("创建在线私人歌单", initial = "") { mutate(sid, "createPlaylist", text = it) }
        }
        "getPersonalFm" -> {
            val playing = playbackLayout()
            if (playing.radioSource == source.id) Pill("停止自动续播") { player.endRadio() }
        }
        "getCloudTracks" -> CloudUploads(listOf(source))
        "getPlayRanking" -> Pill(if (r.filter == "all") "切换到本周" else "查看全部") {
            r.filter = if (r.filter == "all") "" else "all"
        }
        "getCategoryPlaylists", "getHighQualityPlaylists", "getHomeSongs", "getListeningRank" -> {
            val caption = when (r.member) {
                "getHomeSongs" -> "地区编号"
                "getListeningRank" -> "周期编号"
                else -> "分类"
            }
            Pill("$caption · " + r.filter.ifEmpty { "默认" }, R.FilterList) {
                if (member == "getHomeSongs" || member == "getListeningRank") {
                    ask(caption, "使用当前插件提供的编号。留空恢复默认值。", initial = r.filter, hint = "输入数字编号") {
                        val value = it.trim()
                        if (value.isEmpty() || value.toIntOrNull() != null) r.filter = value
                        else notify("请使用数字编号，已保留原有选择")
                    }
                } else ask(caption, initial = r.filter) { r.filter = it.trim() }
            }
            if (r.filter.isNotBlank()) Pill("重置") { r.filter = "" }
        }
    }
}

@Composable
private fun Session.CollectionHeader(entry: Entry, source: Source?, request: Request?, tracks: List<Song>, all: List<Song>, albumArtist: Entry?, hasSearch: Boolean) {
    val members = source?.members.orEmpty()
    val artist = entry.category == Category.ARTIST
    val check = when (entry.category) {
        Category.ALBUM -> "isAlbumSubscribed"
        Category.ARTIST -> "isArtistFollowed"
        else -> ""
    }
    val playlist = remember(entry) {
        if (entry.category == Category.PLAYLIST) entry.raw.jsonObjectOrNull() else null
    }
    val liked = playlist?.optBoolean("isLiked") == true
    val owned = entry.editablePlaylist() || liked || playlist?.optBoolean("isOwned") == true
    val status by produceState<Boolean?>(null, entry, members, refresh) {
        value = null
        if (check in members) {
            try {
                val result = online.status(entry)
                ensureActive()
                value = result
            } catch (_: Exception) { ensureActive() }
        }
    }
    val saved = if (playlist == null) status else if (owned) true else playlist.opt("isSubscribed") as? Boolean
    val pair = when (entry.category) {
            Category.PLAYLIST -> "subscribePlaylist" to "收藏歌单"
            Category.ALBUM -> "subscribeAlbum" to "收藏专辑"
            Category.ARTIST -> "followArtist" to "关注歌手"
            else -> null
        }
    val description = request?.page?.description.orEmpty().trim().ifBlank {
        playlist?.opt("description") as? String ?: ""
    }
    val introduction = when (entry.category) {
        Category.ALBUM -> "专辑简介"
        Category.ARTIST -> "歌手简介"
        else -> "歌单简介"
    }
    var showDescription by remember(entry, description) { mutableStateOf(false) }
    if (showDescription) CollectionIntroduction(introduction, description) { showDescription = false }
    val choices = buildList<Pair<String, () -> Unit>> {
        if (description.isNotEmpty()) add(introduction to { showDescription = true })
        if (albumArtist != null) add("查看歌手 · " + albumArtist.title to {
            go(Page.Detail, albumArtist.sourceId, entry = albumArtist)
        })
        if (liked && "getIntelligenceList" in members && tracks.isNotEmpty())
            add("心动模式" to { startHeartbeat(tracks.first(), entry) })
        if (request?.loading == false) add("刷新" to { refresh++ })
        if (entry.editablePlaylist()) {
            if ("renamePlaylist" in members) add("重命名" to {
                ask("重命名在线歌单", initial = entry.title) { mutate(entry.sourceId, "renamePlaylist", entry, text = it) }
            })
            if ("deletePlaylist" in members) add("删除在线歌单" to {
                ask("删除在线歌单？", onlinePlaylistWarning(source?.name ?: entry.sourceId, entry.title), "删除歌单", destructive = true) {
                    work { online.mutate(entry.sourceId, "deletePlaylist", entry); refresh++; if (route.entry?.id == entry.id && route.id == entry.sourceId) back() }
                }
            })
        }
    }
    val fallbackTitle = if (artist) "歌手" else if (entry.category == Category.ALBUM) "专辑" else "歌单"
    val label = playlist?.optString("creatorName")?.takeIf { it.isNotBlank() && it != "null" }
        ?: entry.subtitle.ifBlank {
        if (artist) fallbackTitle else albumArtist?.title
            ?: source?.name ?: fallbackTitle
    }
    val metadata = remember(entry, all, request?.page?.more) {
        detailMetadata(entry, all, request?.page?.more == true)
    }
    DetailHeader(request?.page?.title?.ifBlank { entry.title } ?: entry.title, label, metadata,
        entry.artwork(), artist, tracks, request?.loading == true, leading = { hit ->
            var open by remember(entry) { mutableStateOf(false) }
            val available = pair != null && pair.first in members && !owned && playlist?.optBoolean("isDaily") != true && request?.loading == false
            Box(Modifier.clip(CircleShape).background(colors.onSurface.copy(.055f))) {
                Glyph(if (saved == true) R.Star else R.StarBorder,
                    if (available) (if (saved == true) "取消" else "") + pair.second else "当前不可收藏",
                    active = saved == true, enabled = available && busy == 0, hit = hit, size = 22) {
                    when {
                        entry.accountId.isBlank() || source?.account != entry.accountId -> go(Page.Account)
                        saved == null -> open = true
                        else -> mutate(entry.sourceId, pair!!.first, entry, enabled = saved != true)
                    }
                }
                if (pair != null) CodaMenu(open, { open = false }) {
                    Menu(pair.second) { open = false; mutate(entry.sourceId, pair.first, entry) }
                    Menu("取消" + pair.second) { open = false; mutate(entry.sourceId, pair.first, entry, enabled = false) }
                }
            }
        }, extra = choices,
        hasSearch = hasSearch)
}

private fun Session.post(song: Song, reply: Comment? = null) {
    if (song.accountId.isBlank() || online.state.value.sources.none { it.id == song.sourceId && it.account == song.accountId }) {
        go(Page.Account)
        notify("请登录相应账户后重新打开歌曲")
        return
    }
    ask(reply?.let { "回复 ${it.author}" } ?: "发表评论", song.title, "发表", "") { text ->
        work("已发表") { online.comment(song, "postComment", reply?.id, text); refresh++ }
    }
}

@Composable
internal fun Session.CommentRow(song: Song, row: Comment, onReply: ((Comment) -> Unit)? = null,
                                onLiked: ((Boolean) -> Unit)? = null, onDeleted: (() -> Unit)? = null,
                                onLogin: () -> Unit = { go(Page.Account) }) {
    val services by online.state.collectAsState()
    val src = services.sources.find { it.id == song.sourceId }
    val members = src?.members.orEmpty()
    val canWrite = song.accountId.isNotBlank() && src != null && song.belongsTo(src)
    val inline = onLiked != null
    val date = remember(row.timestamp) {
        if (row.timestamp <= 0) null else runCatching {
            java.time.Instant.ofEpochMilli(row.timestamp).atZone(java.time.ZoneId.systemDefault())
                .format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM))
        }.getOrNull()
    }
    fun reply() {
        if (!canWrite) onLogin()
        else if (onReply != null) onReply(row) else post(song, row)
    }
    fun like() {
        if (!canWrite) return onLogin()
        val liked = !row.liked
        work {
            online.comment(song, "likeComment", row.id, like = liked)
            currentCoroutineContext().ensureActive()
            if (onLiked == null) refresh++ else onLiked(liked)
        }
    }
    Row(Modifier.fillMaxWidth().padding(vertical = if (inline) 10.dp else 8.dp), Arrangement.spacedBy(12.dp)) {
        val avatar = row.avatar
        if (avatar != null) {
            // Use the same account-scoped artwork cache and HTTPS policy as album art.
            Cover(Song(song.sourceId,row.authorId ?: row.id,row.author,cover=avatar,
                kind="COMMENT_AUTHOR",accountId=song.accountId,installation=song.installation),Modifier.size(34.dp).clip(CircleShape),
                thumbnail = 34.dp)
        } else {
            Box(Modifier.size(34.dp).background(colors.onSurface.copy(.09f), CircleShape), Alignment.Center) {
                val name = row.author.trim()
                if (name.isBlank()) Icon(R.Person, null, Modifier.size(18.dp), colors.onSurfaceVariant)
                else Line(name.substring(0, name.offsetByCodePoints(0, 1)), size = 14)
            }
        }
        Column(Modifier.weight(1f), Arrangement.spacedBy(if (inline) 8.dp else 3.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
                if (inline) Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                    Line(row.author.ifBlank { "用户" }, size = 12, color = Color.White.copy(.7f),
                        weight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    if (date != null) Line(date, size = 11, color = Color.White.copy(.4f))
                } else Title(row.author.ifBlank { "用户" }, Modifier.weight(1f), 14)
                val available = "likeComment" in members
                val tint = when {
                    inline -> Color.White.copy(if (row.liked) 1f else .5f)
                    row.liked -> colors.primary
                    else -> colors.onSurfaceVariant
                }
                val label = when {
                    !canWrite -> "登录后点赞"
                    row.liked -> "取消点赞"
                    else -> "点赞评论"
                }
                val likeAction = if (available && busy == 0) Modifier.action { like() } else Modifier
                Row(Modifier.clip(small).then(likeAction).heightIn(min = 34.dp).widthIn(min = 44.dp)
                    .padding(horizontal = 4.dp), Arrangement.spacedBy(4.dp, Alignment.End), Alignment.CenterVertically) {
                    Line(remember(row.likes) { java.text.NumberFormat.getIntegerInstance().format(row.likes) },
                        size = 11, color = tint)
                    if (available) Icon(if (row.liked) R.ThumbUp else R.ThumbUpOffAlt, label, Modifier.size(16.dp), tint)
                }
                if (canWrite) {
                    if (!inline && "postComment" in members)
                        Glyph(Mirror.Reply, "回复", enabled = busy == 0, size = 16, hit = 30) { reply() }
                    if ("deleteComment" in members && row.authorId == song.accountId)
                        Glyph(R.DeleteOutline, "删除评论", enabled = busy == 0, size = 16, hit = 30) {
                            ask("删除此评论？", row.text, "删除", destructive = true) {
                                work {
                                    online.comment(song, "deleteComment", row.id)
                                    currentCoroutineContext().ensureActive()
                                    if (onDeleted == null) refresh++ else onDeleted()
                                }
                            }
                        }
                } else if (!inline && "postComment" in members) {
                    Glyph(R.AccountCircle, "切换账户后重新打开歌曲", size = 16, hit = 30) { go(Page.Account) }
                }
            }
            SelectionContainer {
                Text(row.text, fontSize = if (inline) 13.sp else 14.sp, lineHeight = 20.sp,
                    color = if (inline) Color.White.copy(.9f) else colors.onSurface)
            }
            row.reply?.takeIf(String::isNotBlank)?.let {
                Text(it, Modifier.fillMaxWidth().clip(small).background(colors.onSurface.copy(.06f))
                    .padding(12.dp), color = if (inline) Color.White.copy(.55f) else colors.onSurfaceVariant,
                    fontSize = 12.sp, lineHeight = 18.sp)
            }
            if (inline && "postComment" in members) {
                Line("回复", Modifier.clip(small).then(if (busy == 0) Modifier.action { reply() } else Modifier)
                    .padding(vertical = 2.dp), size = 12, color = Color.White.copy(.5f),
                    weight = androidx.compose.ui.text.font.FontWeight.Medium)
            }
            if (!full && date != null) Caption(date)
            if (!full) HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant.copy(.75f))
        }
    }
}

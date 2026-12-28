// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 PlayerFavoriteButton and NowPlayingAddToPlaylistColumn.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.*
import androidx.compose.ui.unit.dp
import coda.core.*
import coda.online.editablePlaylist
import coda.library.publicRecording
import coda.transfer.rank
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Visible rows share one request per source, account and library revision. */
internal class FavoriteIndex {
    private class Likes(val source: Source, val revision: Int) {
        var keys by mutableStateOf(emptySet<String>())
        var complete by mutableStateOf(false)
        var pending by mutableStateOf(true)
    }
    private val likes = mutableStateMapOf<String,Likes>()
    val readers = Semaphore(3)
    fun pending(source: Source) = likes[source.id]?.pending == true
    fun includes(source: Source, song: Song): Boolean? {
        val value = likes[source.id]?.takeIf { it.source == source } ?: return null
        return when {
            song.key in value.keys -> true
            value.complete -> false
            else -> null
        }
    }
    fun load(ui: Session, source: Source, revision: Int) {
        if ("getLikedSongs" !in source.members || source.account.isNullOrBlank()) return
        val prev = likes[source.id]
        if (prev?.source == source && prev.revision == revision) return
        val state = Likes(source,revision)
        if (prev?.source == source) state.keys = prev.keys
        likes[source.id] = state
        ui.accountScope.launch {
            try {
                val keys = hashSetOf<String>()
                var offset = 0
                repeat(40) {
                    val page = readers.withPermit { withTimeout(15000) {
                        check(likes[source.id] === state && source in ui.online.state.value.sources)
                        ui.online.browse(source.id,"getLikedSongs",offset)
                    } }
                    if (likes[source.id] !== state || source !in ui.online.state.value.sources) return@launch
                    if (page.songs.any { !it.belongsTo(source) }) return@launch
                    offset += page.songs.size
                    val previous = keys.size
                    page.songs.mapTo(keys) { it.key }
                    state.keys = keys.toSet()
                    if (!page.more) {
                        state.complete = true
                        return@launch
                    }
                    if (keys.size == previous) return@launch
                }
            } catch (_: Exception) { ensureActive() }
            finally { state.pending = false }
        }
    }
    fun changed(source: Source, song: Song, enabled: Boolean) {
        val state = likes[source.id]?.takeIf { it.source == source } ?: Likes(source,-1).also {
            it.pending = false
            likes[source.id] = it
        }
        state.keys = if (enabled) state.keys + song.key else state.keys - song.key
    }
}

@Composable
internal fun Session.Liked(song: Song): Boolean {
    val key = song.key
    val local by remember(this, key) {
        derivedStateOf(structuralEqualityPolicy()) { key in favoriteKeys }
    }
    if (song.sourceId == "local") return local
    val source by remember(song.sourceId, song.accountId, song.installation) {
        derivedStateOf { sourceIndex[song.sourceId]?.takeIf { song.belongsTo(it) } }
    }
    val current = source
    if (current != null) LaunchedEffect(current, refresh) { favoriteIndex.load(this@Liked, current, refresh) }
    return local || current != null && favoriteIndex.includes(current, song) == true
}

/** Playback menu and keyboard command toggle the current account directly. */
internal fun Session.toggleLike(song: Song) {
    if (favoriteSaving) return
    val source = online.state.value.sources.find { song.belongsTo(it) &&
        song.accountId.isNotBlank() && "likeSong" in it.members }
    val local = library.state.value.favorites.any { it.key == song.key }
    saveFavorite {
        if (source == null) {
            library.favorite(song,!local)
            notify(if (local) "已从本地喜欢移除" else "已加入本地喜欢")
        } else {
            val owner = app.transferIdentity(source.id)
            favoriteIndex.load(this,source,refresh)
            withTimeout(18000) { while (favoriteIndex.pending(source)) delay(80) }
            val liked = favoriteIndex.includes(source,song)
            if (liked == null) {
                notify("未确认当前收藏状态，请从收藏面板选择添加或移除")
                return@saveFavorite
            }
            check(owner == app.transferIdentity(source.id) && owner.third == song.accountId &&
                owner.first == song.installation && owner.first == source.installation) { "来源或账号已变化" }
            online.mutate(source.id,"likeSong",songs = listOf(song),enabled = !liked)
            favoriteIndex.changed(source,song,!liked)
            refresh++
            notify(if (liked) "已从我喜欢移除" else "已加入我喜欢")
        }
    }
}

@Composable
internal fun Session.Heart(song: Song, inline: Boolean = false, reveal: Boolean = true, onOpen: (() -> Unit)? = null) = key(song.key) {
    val liked = Liked(song)
    val selected = if (onOpen != null) panel == PlayerPanel.Add else favoriteSong == song
    var focused by remember { mutableStateOf(false) }
    val visible = reveal || liked || selected || focused
    val fade = if (inline) {
        val opacity by detailProgress(if (visible) 1f else 0f, 115)
        Modifier.graphicsLayer { alpha = if (focused) 1f else opacity }
    } else Modifier
    Box(Modifier.onFocusChanged { focused = it.hasFocus }.focusGroup().then(fade)
        .then(if (selected) Modifier.clip(small).background(LocalContentColor.current.copy(.16f)) else Modifier)) {
        val tint = when {
            !inline -> LocalContentColor.current
            liked -> Color(0xFFF5BF24)
            else -> colors.onSurfaceVariant.copy(.7f)
        }
        CompositionLocalProvider(LocalContentColor provides tint) {
            Glyph(if (liked) R.Star else R.StarBorder, if (liked) "收藏 · 已收藏到「我喜欢」" else "收藏",
                size = if (inline) 14 else if (onOpen == null) 18 else 22,
                hit = if (inline) 18 else if (onOpen == null) 32 else 44) {
                if (onOpen != null) onOpen() else openFavorite(song)
            }
        }
    }
}

private class Destination(val source: Source?, initial: Song?) {
    var song by mutableStateOf(initial)
    var matches by mutableStateOf(emptyList<Song>())
    var search by mutableStateOf(false)
    var message by mutableStateOf("")
    val changes = mutableStateMapOf<Pair<String,String>, Boolean>()
    var catalog by mutableStateOf<Request?>(null)
    var playlists by mutableStateOf(emptyList<Entry>())
    var liked by mutableStateOf<Entry?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf("")
    var identity: Triple<String,Long,String>? = null
    val title get() = source?.name ?: "本地音乐库"
    val canCreate get() = source == null || source.members.containsAll(listOf("createPlaylist","updatePlaylistTracks"))
    fun checkAccount(ui: Session) {
        val src = source ?: return
        check(src in ui.online.state.value.sources && identity == ui.app.transferIdentity(src.id) &&
            identity?.third == src.account && identity?.first == src.installation &&
            song?.sourceId == src.id && song?.accountId == src.account && song?.installation == src.installation) {
            "来源或账号已变化，请重新打开收藏面板"
        }
    }
}

@Composable
private fun Session.LoadDestination(dest: Destination, original: Song) {
    val src = dest.source ?: return
    val direct = original.belongsTo(src)
    LaunchedEffect(src, dest.search) {
        try {
            val owner = app.transferIdentity(src.id)
            check(owner.third == src.account)
            dest.identity = owner
            if (direct) {
                dest.checkAccount(this@LoadDestination)
                return@LaunchedEffect
            }
            if (!dest.search && !app.canMatch(src.id)) {
                dest.message = "可用歌名和歌手查找此录音"
                return@LaunchedEffect
            }
            dest.message = "正在匹配这首歌…"
            val result = favoriteIndex.readers.withPermit { withTimeout(18000) {
                check(owner == app.transferIdentity(src.id))
                online.search(src.id,"${original.title} ${original.artist}".trim().take(180))
            } }
            val options = withContext(Dispatchers.Default) { rank(original,result.songs.filter {
                it.belongsTo(src)
            }) }
            ensureActive()
            check(owner == app.transferIdentity(src.id))
            dest.matches = options.map { it.song }
            dest.song = options.filter { it.score != null }.singleOrNull()?.song
            dest.message = if (dest.matches.isEmpty()) "未找到这首歌" else "请核对录音版本"
        } catch (e: Exception) { ensureActive(); dest.message = safeError(e) }
    }
    val song = dest.song ?: return
    LaunchedEffect(song,refresh) { favoriteIndex.load(this@LoadDestination,src,refresh) }
    if ("getUserPlaylists" !in src.members) return
    val catalog = request(identity = listOf(src,song,refresh)) { offset ->
        val result = favoriteIndex.readers.withPermit {
            withTimeout(15000) { online.browse(src.id,"getUserPlaylists",offset) }
        }
        dest.checkAccount(this@LoadDestination)
        result
    }
    LaunchedEffect(catalog, catalog.page, catalog.loading, catalog.error) {
        dest.catalog = catalog
        dest.loading = catalog.loading
        dest.error = catalog.error.orEmpty()
        if (!catalog.loading) {
            val lists = catalog.page.entries.filter {
                it.sourceId == src.id && it.accountId == src.account && it.installation == src.installation &&
                    it.category == Category.PLAYLIST
            }.distinctBy { it.orderKey }
            dest.liked = lists.firstOrNull { it.raw.jsonObjectOrNull()?.optBoolean("isLiked") == true }
            if ("updatePlaylistTracks" in src.members) dest.playlists = lists.filter { it.editablePlaylist() }
        }
    }
}

@Composable
private fun Session.CollectionRow(name: String, detail: String, picture: Song?, liked: Boolean,
                                  included: Boolean?, loading: Boolean = false, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(small).then(
        if (!loading && !favoriteSaving && included != null) Modifier.action { change(!included) } else Modifier
    ).padding(vertical = 8.dp), Arrangement.spacedBy(11.dp),Alignment.CenterVertically) {
        if (liked && picture?.cover == null) {
            Box(Modifier.size(48.dp).clip(small).background(colors.primary),Alignment.Center) {
                Icon(R.Favorite,null,Modifier.size(24.dp),colors.onPrimary)
            }
        } else Cover(picture,Modifier.size(48.dp), thumbnail = 48.dp)
        Column(Modifier.weight(1f)) {
            Title(name,size = 14)
            Caption(listOfNotNull(detail.takeIf { it.isNotBlank() },when {
                loading -> "正在核对…"
                included == null -> "未确认是否已收藏"
                included -> "已包含这首歌"
                else -> null
            }).joinToString(" · "))
        }
        when {
            loading -> CircularProgressIndicator(Modifier.size(18.dp),strokeWidth = 2.dp)
            included == true -> Icon(R.CheckCircle,"已包含这首歌，点击移除",Modifier.size(25.dp),colors.primary)
            included == false -> Icon(R.RadioButtonUnchecked,"添加",Modifier.size(23.dp),colors.onSurfaceVariant)
            included == null -> {
                Glyph(R.Remove,"移除",enabled = !favoriteSaving) { change(false) }
                Glyph(R.Add,"添加",enabled = !favoriteSaving) { change(true) }
            }
        }
    }
    HorizontalDivider(color = colors.onSurface.copy(alpha = .08f))
}

private fun Entry.image() = artwork()
private fun Entry.count() = raw.jsonObjectOrNull()?.optInt("trackCount",-1)?.takeIf { it >= 0 }?.let { "$it 首" }.orEmpty()

@Composable
private fun Session.RemoteRow(entry: Entry, song: Song, source: Source, changed: Boolean?, change: (Entry, Boolean) -> Unit) {
    var resolved by remember(entry,song) { mutableStateOf(entry) }
    val readable = "getPlaylistDetail" in source.members
    var loading by remember(entry,song) { mutableStateOf(readable) }
    var included by remember(entry,song) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(entry,song,source,refresh) {
        if (!readable) return@LaunchedEffect
        loading = true
        included = null
        try {
            val page = favoriteIndex.readers.withPermit { withTimeout(15000) { online.detail(entry) } }
            ensureActive()
            val detail = page.detail ?: entry
            resolved = detail
            included = when {
                page.songs.any { it.key == song.key } -> true
                !page.more && (detail.raw.jsonObjectOrNull()?.optInt("trackCount",0) ?: Int.MAX_VALUE) <= page.songs.size -> false
                else -> null
            }
        } catch (_: Exception) { ensureActive() }
        finally { loading = false }
    }
    val list = resolved
    if (list.sourceId == entry.sourceId && list.id == entry.id && list.accountId == entry.accountId &&
        list.installation == source.installation && list.editablePlaylist()) {
        CollectionRow(list.title,list.count(),list.image(),false,changed ?: included,loading && changed == null) { change(list,it) }
    } else Caption(entry.title + " · 当前账号不可编辑")
}

@Composable
private fun SearchLists(value: String, enabled: Boolean, edit: (String) -> Unit) {
    CodaInput(value, edit, Modifier.fillMaxWidth(), "搜索歌单", search = true, enabled = enabled)
}

@Composable
internal fun Session.FavoriteContent(song: Song, close: () -> Unit) = key(song.key) {
    val state by online.state.collectAsState()
    val local by library.state.collectAsState()
    val available = aggregate(state.sources).filter { src ->
        !src.account.isNullOrBlank() && src.problem == null &&
            ("likeSong" in src.members || "updatePlaylistTracks" in src.members) &&
            (song.belongsTo(src) ||
                "searchSongs" in src.members && song.publicRecording())
    }.sortedBy { it.id != song.sourceId }
    var cycle by remember { mutableIntStateOf(0) }
    val targets = remember(song,available,cycle) {
        available.map { src -> Destination(src,song.takeIf { it.belongsTo(src) }) } +
            Destination(null,song)
    }
    for (dest in targets) key(dest) { LoadDestination(dest,song) }
    var query by remember { mutableStateOf("") }
    var creating by remember(targets) { mutableStateOf<Destination?>(null) }
    var name by remember { mutableStateOf("") }
    var privateList by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val active = remember(targets) { mutableStateOf(true) }
    val dirty = remember(active) { mutableStateOf(false) }
    DisposableEffect(active) {
        onDispose {
            active.value = false
            if (dirty.value) refresh++
        }
    }
    fun matches(title: String) = title.contains(query.trim(),ignoreCase = true)
    val shown = targets.filter { dest ->
        val source = dest.source
        query.isBlank() || ((source == null || "likeSong" in source.members) &&
            matches(dest.liked?.title ?: "我喜欢的音乐")) ||
            (if (source == null) local.playlists.any { matches(it.name) }
             else dest.song == null || dest.loading || dest.catalog?.page?.more == true || dest.error.isNotBlank() || dest.playlists.any { matches(it.title) })
    }
    fun save(dest: Destination,title: String,add: Boolean,entry: Entry? = null,localId: String? = null,
             create: Boolean = false) {
        val track = dest.song ?: return
        if (favoriteSaving) return
        val src = dest.source
        val privacy = privateList
        error = ""
        saveFavorite {
            var created = false
            try {
                if (src == null) {
                    val id = if (create) library.createPlaylist(title).also { created = true } else localId
                    when {
                        id == null -> library.favorite(track,add)
                        add -> library.add(id,listOf(track))
                        else -> library.remove(id,track)
                    }
                } else {
                    dest.checkAccount(this@FavoriteContent)
                    val list = if (create) online.createFavoriteTarget(src.id,title,privacy,track.accountId).also {
                        created = true
                        check(it.sourceId == src.id && it.accountId == track.accountId && it.installation == src.installation &&
                            it.category == Category.PLAYLIST)
                    } else entry
                    dest.checkAccount(this@FavoriteContent)
                    if (list == null) {
                        online.mutate(src.id,"likeSong",songs = listOf(track),enabled = add)
                        favoriteIndex.changed(src,track,add)
                    } else {
                        check(list.installation == src.installation && list.editablePlaylist()) { "歌单或编辑权限已变化" }
                        online.mutate(src.id,"updatePlaylistTracks",list,listOf(track),enabled = add)
                        dest.changes[list.id to track.key] = add
                    }
                }
                notify(if (add) "已收藏到「$title」" else "已从「$title」中移除")
                if (active.value) {
                    creating = null
                    if (create && src != null) dest.catalog?.reload(keepContent = true)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                error = if (created) "歌单已创建，未确认歌曲是否已加入，请刷新核对" else safeError(e)
                if (!active.value) notify(error)
                creating = null
            } finally {
                if (active.value) dirty.value = true else refresh++
            }
        }
    }
    val listState = rememberLazyListState()
    LaunchedEffect(query,targets) { listState.scrollToItem(0) }
    val flush = full && favoriteSong == null
    val inset = if (flush) Modifier else Modifier.padding(horizontal = 16.dp,vertical = 12.dp)
    Column(Modifier.fillMaxSize().then(inset),Arrangement.spacedBy(9.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Title("收藏到歌单",Modifier.weight(1f),18)
            val control = Modifier.background(LocalContentColor.current.copy(.08f),CircleShape)
            Box(control) {
                val creatable = targets.filter { it.canCreate && it.song != null }
                Glyph(R.Add,"新建歌单并收藏",enabled = !favoriteSaving,size = 20,hit = 36) {
                    name = ""
                    privateList = false
                    creating = creatable.singleOrNull()
                    menu = creating == null
                }
                CodaMenu(menu,{ menu = false }) {
                    creatable.forEach { dest ->
                        Menu(dest.title,onClick = {
                            menu = false
                            name = ""
                            privateList = false
                            creating = dest
                        })
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(control) {
                Glyph(R.Close,"关闭收藏到歌单",enabled = !favoriteSaving,size = 20,hit = 36,onClick = close)
            }
        }
        SearchLists(query,!favoriteSaving) { query = it }
        if (favoriteSaving) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Text(error,color = colors.error,maxLines = 2)
        creating?.let { dest ->
            Column(Modifier.weight(.65f,fill = false).verticalScroll(rememberScrollState())) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(dest) { focus.requestFocus() }
                Caption("在" + dest.title + "新建歌单")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CodaInput(name,{ name = it.take(100) },Modifier.weight(1f).focusRequester(focus),
                        hint = "歌单名称", enabled = !favoriteSaving, onSubmit = {
                            if (!favoriteSaving && name.isNotBlank()) save(dest,name.trim(),true,create = true)
                        })
                    Glyph(R.Close,"取消新建歌单",enabled = !favoriteSaving) { creating = null }
                    Glyph(R.Check,"创建并收藏",active = true,enabled = !favoriteSaving && name.isNotBlank()) {
                        save(dest,name.trim(),true,create = true)
                    }
                }
                if (dest.source != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    CodaCheck(privateList,{ privateList = it }, enabled = !favoriteSaving)
                    Caption(if (privateList) "私密歌单" else "公开歌单")
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize(),listState,contentPadding = PaddingValues(end = 8.dp)) {
                if (shown.isEmpty()) item { Caption("没有匹配的歌单") }
                shown.forEach { dest ->
                    val src = dest.source
                    val track = dest.song
                    item {
                        if (targets.size > 1) Row(Modifier.fillMaxWidth().padding(vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                            Title(dest.title,Modifier.weight(1f),14)
                            if (src != null) Caption(state.accounts.find { it.sourceId == src.id && it.id == src.account }?.name.orEmpty(),
                                Modifier.widthIn(max = 100.dp))
                        }
                        if (src != null && track != song) {
                            if (track != null) Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Caption("已匹配 · " + track.title + " · " + track.artist)
                                    Caption(listOf(track.album,time(track.durationMs)).filter(String::isNotBlank).joinToString(" · "))
                                }
                                if (dest.matches.size > 1) Pill("更换",enabled = !favoriteSaving) {
                                    if (creating == dest) creating = null
                                    dest.song = null
                                }
                            }
                            else {
                                Caption(dest.message)
                                if (!dest.search && !app.canMatch(src.id)) Pill("搜索此录音",enabled = !favoriteSaving) { dest.search = true }
                                dest.matches.forEach { hit ->
                                    Row(Modifier.fillMaxWidth()
                                        .then(if (favoriteSaving) Modifier else Modifier.action { dest.song = hit })
                                        .padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Line(hit.title)
                                            Caption(hit.artist + " · " + hit.album + " · " + time(hit.durationMs))
                                        }
                                        Caption("选用")
                                    }
                                }
                            }
                        }
                        if (dest.loading) Caption("正在读取歌单…")
                        if (dest.error.isNotBlank()) Caption(dest.error)
                    }
                    if (track == null) return@forEach
                    val liked = dest.liked
                    val title = liked?.title ?: "我喜欢的音乐"
                    if ((src == null || "likeSong" in src.members) && matches(title)) item {
                        val included = if (src == null) local.favorites.any { it.key == track.key }
                            else favoriteIndex.includes(src,track)
                        CollectionRow((src?.name ?: "本地") + " · " + title,liked?.count() ?: if (src == null) local.favorites.size.toString() + " 首" else "红心歌曲",
                            liked?.image(),true,included,src != null && favoriteIndex.pending(src)) { save(dest,title,it) }
                    }
                    if (src == null) items(local.playlists.filter { matches(it.name) },key = { "local:" + it.id }) { list ->
                        CollectionRow(list.name,list.songs.size.toString() + " 首",list.songs.firstOrNull(),false,
                            list.songs.any { it.key == song.key }) { save(dest,list.name,it,localId = list.id) }
                    } else items(dest.playlists.filter { matches(it.title) },key = { "remote:" + it.orderKey }) { list ->
                        RemoteRow(list,track,src,dest.changes[list.id to track.key]) { resolved,add ->
                            save(dest,resolved.title,add,resolved)
                        }
                    }
                    val catalog = dest.catalog
                    if (catalog != null && catalog.page.more && !dest.loading && dest.error.isEmpty()) item {
                        Pill("加载更多歌单 · " + dest.title, R.ExpandMore, enabled = !favoriteSaving) { catalog.more() }
                    }
                }
                if (available.isNotEmpty()) item {
                    Pill("刷新收藏状态",R.Refresh,enabled = !favoriteSaving) { cycle++; refresh++; error = "" }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(listState),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// Desktop counterpart of Coda 0.1.7 SongCommentsColumn.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.library.publicRecording
import coda.transfer.matchedRecording
import kotlinx.coroutines.*

internal fun Song.belongsTo(provider: Source) = sourceId == provider.id &&
    accountId == provider.account.orEmpty() && installation == provider.installation

internal fun commentRecording(original: Song, provider: Source, hits: List<Song>): Song? {
    if (original.belongsTo(provider)) return original
    if (!original.publicRecording()) return null
    // An exact ISRC can beat a metadata-only match. Ties still need manual review.
    return matchedRecording(original, hits.filter { it.belongsTo(provider) })
}

// A partial search or an ambiguous version is not evidence that a source lacks the recording.
internal fun coda.core.Page.missingRecording() = songs.isEmpty() && !more

@Composable
internal fun Session.PlayerComments(song: Song?) {
    if (song == null) return
    val registry by online.state.collectAsState()
    val shareable = remember(song) { song.publicRecording() }
    val providers = ordered(registry.sources.filter { "getComments" in it.members &&
        (song.belongsTo(it) || aggregation.enabled(it) && "searchSongs" in it.members && shareable) })
    val direct = providers.find { song.belongsTo(it) }
    var hot by remember(song.key, song.installation) { mutableStateOf(true) }
    val platformScroll = rememberScrollState()
    var selected by remember(song.key, song.installation, providers) { mutableStateOf(direct) }
    var missing by remember(song.key, song.installation, providers) { mutableStateOf(emptySet<Source>()) }
    // Only an explicit click can send a title to a different provider.
    val source = selected
    val owner = source?.let { runCatching { app.transferIdentity(it.id) }.getOrNull() }
    key(song.key,song.installation,source,owner) {
        var target by remember { mutableStateOf(if (source == direct) direct?.let { song } else null) }
        var error by remember { mutableStateOf<String?>(null) }
        var attempt by remember { mutableIntStateOf(0) }
        fun valid() = source != null && source in online.state.value.sources && owner != null &&
            owner.first == source.installation && owner.third == source.account.orEmpty() && owner == app.transferIdentity(source.id)
        LaunchedEffect(attempt) {
            if (source == null || source == direct) return@LaunchedEffect
            error = null
            try {
                check(valid()) { "来源或账户已变化" }
                val result = withTimeout(18000) {
                    online.search(source.id,(song.title + " " + song.artist).trim().take(180))
                }
                val recording = withContext(Dispatchers.Default) { commentRecording(song,source,result.songs) }
                ensureActive()
                check(valid()) { "来源或账户已变化" }
                target = recording
                if (result.missingRecording()) {
                    missing = missing + source
                    error = "该平台未找到这首歌"
                } else if (recording == null) error = "未能确认唯一录音，请手动核对版本"
            } catch (e: Exception) {
                ensureActive()
                error = safeError(e)
            }
        }
        CommentColumn { compact ->
            CommentHeader(hot, target != null && busy == 0) { hot = it }
            if (providers.size > 1 || providers.isNotEmpty() && direct == null) {
                ProviderStrip(providers, source, platformScroll, busy == 0, missing) { selected = it }
            }
            val track = target
            if (source == null || track == null || owner == null || owner.third != source.account.orEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), Alignment.Center) {
                    if (source != null && owner != null && owner.third == source.account.orEmpty() && error == null) {
                        CircularProgressIndicator(Modifier.size(24.dp),Color.White,2.dp)
                    } else Blank(R.ChatBubbleOutline, when {
                        providers.isEmpty() -> "当前来源没有评论"
                        source == null -> "选择评论来源"
                        else -> "暂时无法读取评论"
                    },error ?: if (providers.isEmpty()) "可手动查找其他版本" else "选择来源后按歌名和歌手匹配录音") {
                        if (error != null) Pill("重试",R.Refresh) {
                            if (source != null) missing = missing - source
                            attempt++
                        }
                        Pill("版本与来源") { go(Page.Matching, song = song) }
                    }
                }
            } else {
                val focus = remember { FocusRequester() }
                val login = commentLogin(source, registry)
                var reply by remember { mutableStateOf<Comment?>(null) }
                var submitted by remember { mutableIntStateOf(0) }
                Box(Modifier.weight(1f)) {
                    key(hot,submitted) {
                        CommentFeed(track,hot,::valid,login, onDeleted = { id ->
                            if (reply?.id == id) reply = null
                        }) {
                            reply = it
                            focus.requestFocus()
                        }
                    }
                }
                if ("postComment" in source.members) {
                    if (track.accountId.isBlank()) {
                        Box(Modifier.fillMaxWidth().height(34.dp).clip(small).background(Color.White.copy(.1f))
                            .action { login() }, Alignment.Center) { Line("登录后参与评论") }
                    } else {
                        val parent = reply
                        if (parent != null) Row(verticalAlignment = Alignment.CenterVertically) {
                            Caption("回复 @" + parent.author, Modifier.weight(1f))
                            Glyph(R.Cancel,"取消回复",enabled = busy == 0,size = 16,hit = 28) { reply = null }
                        }
                        CommentComposer(focus, compact, parent != null, source.name) { text, done ->
                            work("评论已发送") {
                                check(valid()) { "来源或账户已变化" }
                                online.comment(track,"postComment",parent?.id,text)
                                currentCoroutineContext().ensureActive()
                                if (valid()) {
                                    reply = null
                                    hot = false
                                    submitted++
                                    done()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Session.commentLogin(source: Source, registry: PlatformState): () -> Unit {
    val start = loginPresenter(registry)
    var open by remember(source) { mutableStateOf(false) }
    if (open) CodaSheet({ open = false }, width = 380.dp, height = Dp.Unspecified) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Bar {
                Title("登录 · ${reviewLabel(source.name)}", Modifier.weight(1f), 17)
                PanelClose({ open = false }, "取消登录")
            }
            for (account in registry.accounts) {
                if (account.sourceId != source.id || account.expired || account.id == source.account) continue
                Bar {
                    AccountAvatar(source, account)
                    Line(reviewLabel(account.name), Modifier.weight(1f))
                    Pill("切换", enabled = busy == 0) {
                        open = false
                        work {
                            check(source in online.state.value.sources) { "来源或账户已变化" }
                            online.select(source.id, account.id)
                        }
                    }
                }
            }
            if (source.canSignIn()) LoginButtons(source) { open = false; start(it) }
            else Caption("此来源没有可用的登录方式")
        }
    }
    return { open = true }
}

// The cursor uses the raw page length even when adjacent pages overlap.
internal data class CommentThread(val rows: List<Comment> = emptyList(), val offset: Int = 0,
                                  val more: Boolean = false) {
    fun append(page: coda.core.Page): CommentThread {
        val merged = (rows + page.comments).distinctBy { it.id }
        return CommentThread(merged, offset + page.comments.size, page.more && merged.size > rows.size)
    }

    fun setLiked(id: String, liked: Boolean): CommentThread {
        val index = rows.indexOfFirst { it.id == id }
        if (index < 0 || rows[index].liked == liked) return this
        val row = rows[index]
        val count = (row.likes.toLong() + if (liked) 1 else -1).coerceIn(0L,Int.MAX_VALUE.toLong())
        return copy(rows = rows.toMutableList().apply { this[index] = row.copy(liked = liked, likes = count.toInt()) })
    }

    fun remove(id: String): CommentThread {
        val remaining = rows.filterNot { it.id == id }
        if (remaining.size == rows.size) return this
        return copy(rows = remaining, offset = (offset - 1).coerceAtLeast(0))
    }
}

@Composable
private fun Session.CommentFeed(track: Song, hot: Boolean, valid: () -> Boolean, login: () -> Unit,
                                onDeleted: (String) -> Unit, reply: (Comment) -> Unit) {
    var thread by remember { mutableStateOf(CommentThread()) }
    var attempt by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    // Track, provider, sort and successful submissions own the feed's composition key.
    // Unrelated library refreshes must not replace a paged thread with its first page.
    LaunchedEffect(attempt) {
        loading = true
        error = null
        val offset = thread.offset
        try {
            check(valid()) { "来源或账户已变化" }
            val page = online.comments(track,offset,if (hot) "hot" else "latest")
            ensureActive()
            check(valid()) { "来源或账户已变化" }
            // A concurrent like is retained. A deletion shifts the server offset,
            // so discard the old page and retry from the corrected position.
            if (offset == thread.offset) thread = thread.append(page) else attempt++
        } catch (e: Exception) {
            ensureActive()
            error = safeError(e)
        } finally {
            if (isActive) loading = false
        }
    }
    Feed(inset = 0, bottom = 8) {
        items(thread.rows, key = { it.id }) { row ->
            CommentRow(track,row,reply, onLogin = login, onLiked = { liked ->
                if (valid()) thread = thread.setLiked(row.id,liked)
            }, onDeleted = {
                if (valid()) {
                    thread = thread.remove(row.id)
                    onDeleted(row.id)
                }
            })
        }
        item {
            Column(Modifier.fillMaxWidth().heightIn(min = if (thread.rows.isEmpty()) 140.dp else 44.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    loading -> CircularProgressIndicator(Modifier.size(23.dp),Color.White,2.dp)
                    error != null -> {
                        Text(error.orEmpty(),color = Color.White.copy(.65f),fontSize = 13.sp)
                        Pill(if (thread.rows.isEmpty()) "重新加载" else "重试", R.Refresh) { attempt++ }
                    }
                    thread.more -> Pill("加载更多", R.ExpandMore, enabled = busy == 0) { attempt++ }
                    thread.rows.isEmpty() -> Text("还没有评论，来说说你的感受吧",color = Color.White.copy(.6f),fontSize = 14.sp)
                }
            }
        }
    }
}

@Composable
private fun CommentHeader(hot: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = (maxWidth - 104.dp).coerceAtMost(164.dp)
        val stacked = width < 88.dp
        Line("歌曲评论", Modifier.align(if (stacked) Alignment.TopStart else Alignment.CenterStart),
            size = 22, weight = androidx.compose.ui.text.font.FontWeight.Bold)
        val segment = if (stacked) minOf(maxWidth,164.dp) else width
        Box(Modifier.align(Alignment.CenterEnd).padding(top = if (stacked) 34.dp else 0.dp)
            .width(segment).height(31.dp).clip(small).background(Color.White.copy(.09f)).padding(2.dp)
            .semantics { contentDescription = "评论排序" }) {
            val shift by detailProgress(if (hot) 0f else 1f, 160)
            Box(Modifier.offset { IntOffset(((segment - 4.dp) * (.5f * shift)).roundToPx(), 0) }
                .fillMaxWidth(.5f).fillMaxHeight().background(Color.White.copy(.22f), small))
            Row(Modifier.fillMaxSize()) {
                for (choice in listOf(true,false)) {
                    Box(Modifier.weight(1f).fillMaxHeight().clip(small)
                        .semantics { selected = hot == choice }
                        .then(if (enabled) Modifier.action { select(choice) } else Modifier.semantics { disabled() }),
                        Alignment.Center) { Line(if (choice) "热门" else "最新", size = 12) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Session.ProviderStrip(providers: List<Source>, current: Source?, scroll: ScrollState, enabled: Boolean, missing: Set<Source>,
                          select: (Source) -> Unit) {
    val scope = rememberCoroutineScope()
    fun move(direction: Int) {
        scope.launch { scroll.animateScrollTo(scroll.value + direction * scroll.viewportSize.coerceAtLeast(1)) }
    }
    Row(Modifier.fillMaxWidth().semantics { contentDescription = "评论平台" },
        verticalAlignment = Alignment.CenterVertically) {
        if (scroll.canScrollBackward) Glyph(R.ChevronLeft,"上一个评论平台",size = 17,hit = 24) { move(-1) }
        Row(Modifier.weight(1f).horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            providers.forEach { provider ->
                val active = provider == current
                val unavailable = provider in missing
                val label = if (unavailable) provider.name + " · 未找到这首歌" else provider.name
                TooltipArea(tooltip = {
                    Surface(shape = small, color = colors.inverseSurface) {
                        Line(label, Modifier.padding(horizontal = 10.dp, vertical = 5.dp), 12, colors.inverseOnSurface)
                    }
                }) {
                    Box(Modifier.size(36.dp).graphicsLayer { alpha = if (unavailable) .3f else 1f }.clip(CircleShape)
                        .background(Color.White.copy(if (active) .18f else 0f))
                        .semantics { selected = active; contentDescription = label }
                        .then(if (enabled && !unavailable) Modifier.capsuleAction { select(provider) } else Modifier.semantics { disabled() }),
                        Alignment.Center) {
                        PlatformMark(provider,18,Color.White.copy(if (active) 1f else .5f))
                    }
                }
            }
        }
        if (scroll.canScrollForward) Glyph(R.ChevronRight,"下一个评论平台",size = 17,hit = 24) { move(1) }
    }
}

@Composable
private fun CommentColumn(content: @Composable ColumnScope.(Boolean) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight < 360.dp
        Column(Modifier.fillMaxSize(), Arrangement.spacedBy(if (compact) 4.dp else 16.dp)) { content(compact) }
    }
}

internal class CommentDraft {
    var value by mutableStateOf(TextFieldValue())
        private set
    val text get() = value.text
    var blocked by mutableStateOf(false)
        private set
    val canPost get() = !blocked && value.composition == null && text.isNotBlank()

    // Preserve the safe part of the draft. After a rejected paste even the
    // previous text must not be posted by a pending click.
    fun edit(input: String) = edit(TextFieldValue(input))

    fun edit(input: TextFieldValue) {
        if (input.text != text) blocked = looksLikeLoginData(input.text)
        if (!blocked || input.text == text) value = input
    }
}

@Composable
private fun Session.CommentComposer(focus: FocusRequester, compact: Boolean, replying: Boolean, platform: String,
                                    send: (String, () -> Unit) -> Unit) {
    val editor = remember { CommentDraft() }
    val manager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val lifetime = rememberCoroutineScope()
    DisposableEffect(focus) { onDispose { editing(focus,false) } }
    fun submit() {
        val draft = editor.text
        if (busy == 0 && editor.canPost) send(draft.trim()) {
            if (lifetime.isActive && draft == editor.text) {
                editor.edit("")
                if (focused) manager.clearFocus()
            }
        }
    }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.Bottom) {
        BasicTextField(editor.value, { input ->
            val changed = input.text != editor.text
            editor.edit(input)
            if (changed && editor.blocked) notify("已拦截登录数据。继续编辑后才能发送评论。")
        },Modifier.weight(1f).focusRequester(focus)
            .onPreviewKeyEvent {
                if (it.isCtrlPressed && !it.isAltPressed && !it.isShiftPressed && !it.isMetaPressed &&
                    (it.key == Key.Enter || it.key == Key.NumPadEnter) && editor.value.composition == null) {
                    if (it.type == KeyEventType.KeyDown) submit()
                    true
                } else false
            }
            .onFocusChanged { focused = it.isFocused; editing(focus,focused) }
            .semantics { contentDescription = "$platform · 评论内容，Ctrl + Enter 发送" }
            .clip(round).background(Color.White.copy(.10f))
            .border(1.dp,Color.White.copy(if (focused) .5f else .03f),round)
            .padding(10.dp,8.dp),
            enabled = busy == 0, maxLines = if (compact) 2 else 4, textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.White),
            cursorBrush = SolidColor(Color.White), decorationBox = { field ->
                Box {
                    if (editor.text.isEmpty()) Line("在 $platform 发表评论…",color = Color.White.copy(.64f))
                    field()
                }
            })
        Box(Modifier.clip(CircleShape).background(Color.White.copy(.14f))) {
            val action = if (replying) "发送回复" else "发送评论"
            Glyph(R.ArrowUpward, "$action · $platform · Ctrl + Enter",
                enabled = busy == 0 && editor.canPost, size = 17, hit = 34) { submit() }
        }
    }
}

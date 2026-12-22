// SPDX-License-Identifier: AGPL-3.0-or-later
// Source choices follow LyricsSourceMenu from Wow-CaiCai/Coda v0.1.7.
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import coda.measure
import coda.core.*
import coda.lyrics.*
import coda.library.publicRecording
import kotlinx.coroutines.*

internal fun Transcript.status(target: LyricTarget?): String {
    val document = LyricDocument(lines,plain,instrumental)
    val mode = when {
        target?.pinned == true -> "手动固定"
        target?.provider.isNullOrEmpty() -> "自动优选"
        else -> "指定来源"
    }
    return when {
        document.hasContent -> listOf(source,document.type,if (loading) "优选中…" else mode)
            .filter(String::isNotBlank).joinToString(" · ")
        loading -> if (mode == "自动优选") "自动优选中…" else "正在获取歌词…"
        else -> error ?: "$mode · 暂无歌词"
    }
}

@Composable
internal fun Session.LyricSourceOptions(close: () -> Unit) {
    val store = app.lyrics
    val registry by online.state.collectAsState()
    val target by store.target.collectAsState()
    val current = playbackLayout()
    val t by store.state.collectAsState()
    val binding = target?.takeIf { it.matches(current) } ?: return
    val song = binding.item.song
    val cross = song.sourceId == "local" || song.publicRecording()
    val choices = buildMap {
        put("", "自动优选")
        if (song.sourceId == "local") put("local","本地文件")
        for (s in ordered(registry.sources)) {
            if ("getLyrics" in s.members && (s.id == song.sourceId || cross && "searchSongs" in s.members))
                put(s.id,s.name)
        }
        if (cross && prefs.getBoolean("lyrics.amll",false)) put("AMLL","AMLL TTML")
    }
    if (binding.pinned) Menu("手动固定",R.Check,enabled = false) {}
    else if (binding.provider !in choices) Menu("指定来源不可用",R.Check,enabled = false) {}
    for ((id,name) in choices) {
        val allowed = id.isEmpty() || id == song.sourceId || id == "AMLL" || store.mayMatch(id)
        Menu(if (allowed) name else "$name · 仅手动搜索",
            if (!binding.pinned && binding.provider == id) R.Check else null,enabled = allowed) {
            close()
            work { store.prefer(binding,id) }
        }
    }
    HorizontalDivider()
    Menu(t.status(binding),enabled = false) {}
    if (t.lines.isNotEmpty()) LyricTimingControls(t)
    Menu("手动搜索歌词",R.Search) { close(); openLyricSearch() }
    if (!binding.pinned) Menu("重新获取",R.Refresh,!t.loading) { close(); store.reload() }
}

@Composable
internal fun Session.LyricSourcesPanel(onDismiss: (() -> Unit)? = null) {
    val store = app.lyrics
    val current = playbackLayout()
    val lyric by store.state.collectAsState()
    val registry by online.state.collectAsState()
    val binding by store.target.collectAsState()
    val target = binding?.takeIf { it.matches(current) }
    val song = current.song
    var amll by remember { mutableStateOf(prefs.getBoolean("lyrics.amll",false)) }
    var automatic by remember { mutableStateOf(prefs.getBoolean("lyrics.match",true)) }
    var settings by remember { mutableStateOf(onDismiss == null) }
    val providers = ordered(registry.sources.filter { "searchSongs" in it.members && "getLyrics" in it.members })
    val sources = providers.associate { it.id to it.name } + if (amll) mapOf("AMLL" to "AMLL TTML") else emptyMap()
    var keyword by remember(current.currentId) {
        mutableStateOf(listOfNotNull(song?.title,song?.artist).joinToString(" ").trim().take(180))
    }
    var source by remember(current.currentId,sources) {
        mutableStateOf(song?.sourceId?.takeIf { it in sources } ?: sources.keys.firstOrNull())
    }
    val selected = source
    val choice = rememberCoroutineScope()
    key(target,selected) {
        var search by remember { mutableIntStateOf(0) }
        var results by remember { mutableStateOf<LyricResults?>(null) }
        var note by remember { mutableStateOf("") }
        var choosing by remember { mutableStateOf(false) }
        val enabled = target != null && selected != null && keyword.isNotBlank() && !choosing
        fun submit() {
            if (enabled) {
                results = null
                search++
            }
        }
        LaunchedEffect(search) {
            if (search == 0 || target == null || selected == null) return@LaunchedEffect
            note = "正在检索…"
            try {
                val page = app.log.measure("lyrics.search") {
                    withContext(Dispatchers.IO) { withTimeout(20_000) { store.search(target,selected,keyword.trim()) } }
                }
                ensureActive()
                results = page
                note = if (page.hits.isEmpty()) "没有找到相符的歌词" else "共 ${page.hits.size} 项 · 选用后将固定此录音的歌词"
            } catch (e: Exception) {
                ensureActive()
                note = safeError(e)
            }
        }
        val layout = LocalPageLayout.current
        val inset = if (onDismiss != null) 16.dp else layout.inset.dp
        Column(Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = layout.formWidth)
            .fillMaxSize().padding(horizontal = inset, vertical = 10.dp)) {
            Bar {
                Title(if (onDismiss == null) "歌词来源" else "手动搜索歌词",Modifier.weight(1f),17)
                Glyph(R.Tune,"来源设置",active = settings) { settings = !settings }
                if (onDismiss != null) PanelClose(onDismiss, "关闭歌词搜索")
            }
            Feed(inset = 2,bottom = 10) {
                item {
                    if (song != null) {
                        Line(listOf(song.title,song.artist).filter(String::isNotBlank).joinToString(" · "))
                        if (lyric.songKey == song.key) Caption(lyric.status(target))
                        Spacer(Modifier.height(10.dp))
                        Field(keyword,"歌曲、歌手或专辑",Modifier.fillMaxWidth(),submit = ::submit,search = true) {
                            if (!choosing) {
                                keyword = it.take(180)
                                search = 0
                                results = null
                                note = ""
                            }
                        }
                        Bar {
                            Box(Modifier.weight(1f)) {
                                Choices(sources[selected] ?: "无可用来源",sources.map { (id,name) ->
                                    name to { if (!choosing) source = id }
                                })
                            }
                            Pill("搜索",R.Search,strong = true,enabled = enabled) { submit() }
                        }
                        if (sources.isEmpty()) PreferenceNote("请启用支持歌词搜索的插件，或开启 AMLL。")
                        if (note.isNotBlank()) PreferenceNote(note)
                    } else PreferenceNote("选择一首歌后可以搜索并固定歌词。")
                    if (settings || sources.isEmpty()) {
                        Toggle("自动从已授权的来源补全歌词",automatic) {
                            automatic = it
                            prefs.putBoolean("lyrics.match",it)
                            store.reload()
                        }
                        Toggle("使用 AMLL 社区逐字歌词",amll) {
                            amll = it
                            prefs.putBoolean("lyrics.amll",it)
                            store.reload()
                        }
                        PreferenceNote("AMLL 从公开站点获取索引和歌词文件，检索词在本机匹配。")
                        if (target != null) PreferenceActions {
                            Pill("恢复自动优选") { work { store.prefer(target,"") } }
                            if (!target.pinned) Pill("重新获取") { store.reload() }
                            Pill("偏移归零 · ${lyric.offsetMs} ms") { store.offset(target,0) }
                        }
                    }
                }
                val page = results
                if (page != null) items(page.hits) { hit ->
                    val same = remember(page,hit) { LyricMatching.automatic(page.target.item.song.recording(),hit.track) != null }
                    Bar {
                        Column(Modifier.weight(1f).padding(vertical = 7.dp)) {
                            Line(hit.track.title)
                            Caption(listOf(hit.track.artist,hit.track.album,
                                if (hit.track.duration > 0) time(hit.track.duration) else "").filter(String::isNotBlank).joinToString(" · "))
                        }
                        Pill(if (same) "选用" else "核对版本",strong = same,enabled = !choosing) {
                            fun select() {
                                choosing = true
                                choice.launch {
                                    try {
                                        app.log.measure("lyrics.choose") {
                                            withTimeout(20_000) { store.choose(page,hit) }
                                        }
                                        onDismiss?.invoke()
                                    } catch (e: Exception) {
                                        ensureActive()
                                        note = safeError(e)
                                    } finally { choosing = false }
                                }
                            }
                            if (same) select() else ask("录音信息未能确认一致","手动覆盖仅影响此歌曲及音源，可能出现不同步。","仍然选用") { select() }
                        }
                    }
                }
            }
        }
    }
}

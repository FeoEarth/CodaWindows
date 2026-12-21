// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coda.core.*
import coda.library.publicRecording
import coda.lyrics.LyricConfidence
import coda.lyrics.recording
import coda.online.*
import coda.transfer.recordingScore
import kotlinx.coroutines.*
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

internal fun Session.copyShare(song: Song) {
    val value = SongLinks.forTrack(song) ?: listOf(song.title,song.artist).filter(String::isNotBlank).joinToString(" — ")
    work("已复制") { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(value),null) }
}

// Nested metadata is only valid for the session which issued the parent song.
internal fun Song.relations(source: Source): List<Entry> {
    if (source.id != sourceId || source.account.orEmpty() != accountId ||
        installation.isBlank() || source.installation != installation) return emptyList()
    val payload = wire()
    return buildList {
        val album = payload.optJSONObject("album")
        if ("getAlbumDetail" in source.members && album?.text("id")?.let { it != "0" } == true) {
            val entry = album.entry(sourceId, accountId, Category.ALBUM, installation)
            add(entry.copy(title = entry.title.ifBlank { this@relations.album.ifBlank { "专辑详情" } }))
        }
        if ("getArtistDetail" in source.members || "getArtistTracks" in source.members) {
            payload.optJSONArray("artists").rows().filter { artist -> artist.text("id")?.let { it != "0" } == true }
                .distinctBy { it.text("id") }.take(16).forEach { artist ->
                    val entry = artist.entry(sourceId, accountId, Category.ARTIST, installation)
                    add(entry.copy(title = entry.title.ifBlank { "歌手详情" }))
                }
        }
    }
}

internal fun Entry.relationName() = (if (category == Category.ALBUM) "专辑" else "歌手") + " · " + title

@Composable
private fun Session.Target(song: Song, source: Source) {
    val methods = source.members
    val loggedIn = !source.account.isNullOrBlank() && source.account == song.accountId
    PreferenceActions {
        Pill("播放",R.PlayArrow,strong = true) { player.play(listOf(song)) }
        Pill("下一首",Mirror.QueueMusic) { player.enqueue(listOf(song),true) }
        Heart(song)
        if ("getComments" in methods) Pill("评论") { go(Page.Detail,song = song,member = "getComments") }
        Pill(if (SongLinks.forTrack(song) != null) "复制链接" else "复制歌曲信息") { copyShare(song) }
        if (!loggedIn && ("likeSong" in methods || "updatePlaylistTracks" in methods)) {
            Pill("选择账户") { go(Page.Account) }
        }
        song.relations(source).forEach { target ->
            Pill(target.relationName()) { go(Page.Detail,source.id,entry = target) }
        }
    }
}

internal enum class VersionHint(val label: String) {
    Code("录音编码相同"), Recording("录音相符"), Similar("版本相近"), Manual("其他版本")
}

internal class MatchState(private val original: Song?, provider: String = "") {
    private val metadata = original?.takeIf(Song::publicRecording)?.let { PlaybackMetadata(it.recording()) }
    private val playback = metadata.takeIf { provider.isNotEmpty() }
    var query by mutableStateOf(original?.let { song ->
        metadata?.queries()?.firstOrNull() ?: (song.title + " " + song.artist).trim()
    }.orEmpty())
    var target by mutableStateOf(provider.ifEmpty { original?.sourceId.orEmpty() })
    var request by mutableStateOf<MatchRequest?>(null)

    fun initialSong(song: Song, source: String?, account: String?) =
        song.takeIf { target == source && it.sourceId == source && it.accountId == account.orEmpty() }

    fun choices(hits: List<Song>): List<Pair<Song,VersionHint>> {
        if (original == null) return emptyList()
        if (playback != null) return playback.rankedVersions(hits).distinctBy { it.first.key }.map { (song,match) ->
            song to when (match?.confidence) {
                LyricConfidence.Recording -> VersionHint.Code
                null -> VersionHint.Manual
                else -> VersionHint.Similar
            }
        }
        return hits.map { hit ->
            hit to when (recordingScore(original,hit)) {
                1.0 -> VersionHint.Code
                null -> VersionHint.Manual
                else -> VersionHint.Recording
            }
        }.sortedBy { it.second }
    }

    fun initialChoice(options: List<Pair<Song,VersionHint>>): Song? =
        if (playback != null) null else options.singleOrNull { it.second != VersionHint.Manual }?.first
}

internal class MatchRequest(val source: Source, val owner: Triple<String,Long,String>, val keyword: String) {
    var pending by mutableStateOf(true)
    var results by mutableStateOf(emptyList<Pair<Song,VersionHint>>())
    var selected by mutableStateOf<Song?>(null)
    var message by mutableStateOf("正在匹配…")
}

@Composable
internal fun Session.MatchingPanel() {
    val page = route
    val original = page.song ?: return
    val model = page.matching
    val state by online.state.collectAsState()
    val sources = ordered(state.sources.filter { provider ->
        "searchSongs" in provider.members && provider.problem == null &&
            "search" !in state.plugins.find { it.id == provider.pluginId }?.details?.deniedFeatures.orEmpty()
    })
    val source = state.sources.find { it.id == model.target }
    val request = model.request
    val selectedSource = sources.firstOrNull { it.id == model.target } ?: sources.firstOrNull()?.takeIf { request == null }
    val valid = request != null && request.source == source && request.source == selectedSource &&
        runCatching { app.transferIdentity(request.source.id) }.getOrNull() == request.owner
    val minHeight = with(LocalDensity.current) { 360.dp.roundToPx() }
    fun submit(provider: Source) {
        val text = model.query.trim()
        if (text.isEmpty() || valid && request.pending && request.keyword == text) return
        val owner = runCatching { app.transferIdentity(provider.id) }.getOrNull()
        if (owner == null || owner.third != provider.account.orEmpty()) {
            notify("来源或账号已变化，请重试")
            return
        }
        model.target = provider.id
        model.request = MatchRequest(provider,owner,text)
    }
    LaunchedEffect(request,valid) {
        if (request == null || !valid || !request.pending) return@LaunchedEffect
        try {
            val found = withContext(Dispatchers.Default) {
                val hits = withTimeout(18_000) { online.search(request.source.id,request.keyword) }.songs
                    .filter { it.sourceId == request.source.id && it.accountId == request.owner.third }
                model.choices(hits.distinctBy { it.key })
            }
            ensureActive()
            if (model.request !== request || request.owner != app.transferIdentity(request.source.id)) return@LaunchedEffect
            request.results = found
            request.selected = model.initialChoice(found)
            request.message = when {
                found.isEmpty() -> "没有找到歌曲"
                request.selected != null -> "识别到一个相符录音"
                else -> "请核对歌手、版本与时长后选择"
            }
        } catch (e: TimeoutCancellationException) { request.message = "搜索超时，请重试" }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { request.message = safeError(e) }
        request.pending = false
    }
    // The floating player overlays the bottom of the feed. Move only enough
    // to expose the actions of the chosen row above that reserved space.
    val animate = detailMotion
    LaunchedEffect(request,request?.pending,request?.selected) {
        if (request == null || !valid || request.pending || request.results.isEmpty()) return@LaunchedEffect
        val scroll = page.scroll
        withFrameNanos {}
        val layout = scroll.layoutInfo
        val bottom = layout.viewportEndOffset - layout.afterContentPadding
        val selected = request.selected
        if (selected == null) {
            if (bottom < minHeight) scroll.scrollToItem(1)
            return@LaunchedEffect
        }
        val index = request.results.indexOfFirst { it.first == selected }
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index + 2 } ?: return@LaunchedEffect
        scroll.revealExpanded(item,animate)
    }
    PreferenceFeed {
        item {
            PreferenceHeading("版本与来源")
            Panel {
                VersionHeader(original)
                if (request == null && source != null && model.initialSong(original,source.id,source.account) != null)
                    Target(original,source)
            }
            Spacer(Modifier.height(16.dp))
        }
        item {
            if (sources.isEmpty()) PreferenceNote("启用提供搜索的插件后可查找其他平台的版本")
            else {
                Bar {
                    SourceChoices(sources,selectedSource?.id.orEmpty(),all = null) { id ->
                        if (model.target != id) {
                            model.target = id
                            model.request = null
                        }
                    }
                    Field(model.query,"输入歌名或歌手",Modifier.weight(1f),search = true,
                        submit = { selectedSource?.let(::submit) }) { model.query = it }
                    Pill(if (request?.pending == true && valid) "搜索中" else "搜索",strong = true,
                        enabled = selectedSource != null && model.query.isNotBlank() && (request?.pending != true ||
                            !valid || request.keyword != model.query.trim())) { selectedSource?.let(::submit) }
                }
                Spacer(Modifier.height(12.dp))
            }
            if (request != null) {
                Bar {
                    Caption(if (valid) request.message else "来源或账号已变化，请重新搜索",Modifier.weight(1f))
                    if (valid && request.results.isNotEmpty()) Caption("${request.results.size} 个结果")
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        if (request != null && valid) itemsIndexed(request.results) { index,(hit,hint) ->
            val chosen = request.selected == hit
            Column(Modifier.fillMaxWidth(),Arrangement.spacedBy(8.dp)) {
                VersionRow(original,hit,index,hint,chosen) { request.selected = hit }
                if (chosen) key(hit.key) { Target(hit,source) }
            }
            Spacer(Modifier.height(if (chosen) 14.dp else 6.dp))
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 LibraryPages.CloudList, with source-bound Windows operations.
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.core.*
import coda.online.validCloudId
import kotlinx.coroutines.*

private const val CLOUD_TRACKS = "getCloudTracks"

private fun Source.ownsCloudRow(id: String, owner: String, instance: String) =
    problem == null && "deleteCloudTrack" in members && this.id == id && owner.isNotBlank() &&
        account == owner && instance.isNotBlank() && installation == instance

internal fun Route.canDeleteCloudSong(source: Source, song: Song): Boolean {
    val inDrive = when (page) {
        Page.Cloud -> filter.isBlank() || filter == source.id
        Page.Detail -> id == source.id && member == CLOUD_TRACKS
        else -> false
    }
    return inDrive && song.kind == "cloud" && source.ownsCloudRow(song.sourceId, song.accountId, song.installation) &&
        validCloudId(song.raw.jsonObjectOrNull()?.opt("_drive"))
}

internal fun LazyListScope.unmatchedFiles(ui: Session, files: List<CloudFile>, provider: String? = null) {
    if (files.isEmpty()) return
    item {
        val label = if (provider == null) "未匹配到歌曲的文件" else "未匹配到歌曲的文件 · $provider"
        Title(label,Modifier.padding(vertical = 12.dp),16)
    }
    items(files) { file ->
        Bar {
            Line(file.name,Modifier.weight(1f))
            val source = ui.online.state.value.sources.firstOrNull { it.ownsCloudRow(file.sourceId, file.account, file.installation) }
            if (file.cloudId != null && source != null) {
                Glyph(R.DeleteOutline, "删除云盘文件", enabled = ui.busy == 0) {
                    ui.ask("从云盘永久删除？","${source.name} · ${file.name}\n此操作无法撤销。","删除", destructive = true) {
                        ui.work {
                            ui.online.removeCloudFile(file)
                            ui.refresh++
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Session.CloudUploads(sources: List<Source>, compact: Boolean = false) {
    val targets = sources.filter { !it.account.isNullOrBlank() && it.problem == null && "uploadCloudFile" in it.members }
    if (targets.isEmpty()) return
    var failed by remember(targets) { mutableStateOf<Pair<Source, List<String>>?>(null) }
    var expanded by remember(targets) { mutableStateOf(false) }
    fun canUpload(source: Source): Boolean {
        val plugin = online.state.value.plugins.firstOrNull { it.id == source.pluginId }
        if ("upload" !in plugin?.details?.deniedFeatures.orEmpty()) return true
        ask("需要上传权限", "请在该插件的权限中核对上传操作，保存后再选择文件。", "审核权限") {
            work { online.permissions(source.pluginId) }
        }
        return false
    }
    var progress by remember(targets) { mutableStateOf("") }
    fun upload(source: Source, paths: List<String>) {
        if (!canUpload(source)) return
        val identity = runCatching { app.transferIdentity(source.id) }.getOrNull()
        if (identity == null || identity.first != source.installation || identity.third != source.account) {
            notify("来源或账户已变更，请刷新云盘")
            return
        }
        ask("上传 ${paths.size} 个文件到${source.name}？", paths.take(5).joinToString("\n"), "上传") {
            work {
                val pending = mutableListOf<String>()
                var reason = ""
                try {
                    for ((index, path) in paths.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        progress = "上传 " + (index + 1) + " / " + paths.size
                        try {
                            online.uploadCloudFile(source.id,path,identity)
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            pending += path
                            if (reason.isEmpty()) reason = when (e) {
                                is coda.plugins.PluginFailure -> coda.plugins.pluginProblem(e)
                                is java.io.IOException -> "文件或网络不可用"
                                else -> "请核对账号、文件和上传权限"
                            }
                        }
                    }
                } finally { progress = "" }
                failed = if (pending.isEmpty()) null else source to pending
                notify("上传完成 ${paths.size - pending.size} 项 · 未确认 ${pending.size} 项" +
                    if (pending.isEmpty()) "" else "\n$reason。请核对云盘后再重试。")
                refresh++
            }
        }
    }
    fun pick(source: Source) {
        if (busy == 0 && canUpload(source)) choose("选择歌曲",multi = true, extensions = coda.library.audioExtensions.toList()) { upload(source,it) }
    }
    fun open() {
        if (targets.size == 1 && failed == null) pick(targets.single()) else expanded = true
    }
    Box {
        if (progress.isNotEmpty()) Caption(progress)
        else if (compact) Glyph(R.Upload,"上传歌曲",enabled = busy == 0,active = failed != null) { open() }
        else Pill("上传歌曲",R.Upload,enabled = busy == 0) { open() }
        CodaMenu(expanded, { expanded = false }) {
            failed?.let { (source, paths) ->
                Menu("核对后重试 ${paths.size} 项 · ${source.name}", R.Refresh, busy == 0) {
                    expanded = false
                    upload(source,paths)
                }
            }
            targets.forEach { target ->
                Menu("上传到${target.name}", R.Upload, busy == 0) {
                    expanded = false
                    pick(target)
                }
            }
        }
    }
}

// Like CloudList in LibraryPages, keep the selected drive and filter in the route.
// Requests retain their own paging, retries, account and unmatched-file identities.
@Composable
internal fun Session.CloudList(
    sources: List<Source>,
    drives: List<Pair<Source, Request>>,
    step: PlatformStep,
) {
    val r = route
    val pages = drives.map { it.second.page }
    val size = pages.sumOf { it.songs.size }
    val all = rememberLibraryContent(size, pages) { job ->
        if (pages.size == 1) pages.single().songs else buildList(size) {
            pages.forEach { job?.ensureActive(); addAll(it.songs) }
        }
    }
    val filtered = all?.let { r.rememberLibraryRows(it, r.query, r.sort) { song -> song } }
    val songs = filtered.orEmpty()
    val trackRows = rememberTrackRows(songs)
    val selected = sources.find { it.id == r.filter }
    fun pick(id: String) {
        if (r.filter == id) return
        r.filter = id
        r.selected.clear()
        r.flowIndex = 0
        r.flowBack = false
        r.scroll.requestScrollToItem(0)
    }
    val loading = drives.any { it.second.loading }
    val capacity = drives.singleOrNull()?.second?.page?.description.orEmpty()
    val heading = listOfNotNull(selected?.name ?: "全部云盘", capacity.takeIf { it.isNotBlank() }).joinToString(" · ")
    val management = drives.map { (source, _) ->
        "管理 ${source.name}" to { go(Page.Detail, source.id, member = CLOUD_TRACKS) }
    }
    SelectKeys(filtered)
    CollectionPage(split = true, tracks = trackRows, header = {
        Field(r.query, "在云盘中搜索", Modifier.fillMaxWidth().padding(bottom = 8.dp), search = true) {
            r.query = it
            r.selected.clear()
            r.scroll.requestScrollToItem(0)
        }
        Bar {
            SourceChoices(sources, selected?.id.orEmpty(), "全部云盘", select = ::pick)
            Spacer(Modifier.weight(1f))
            CloudUploads(drives.map { it.first },compact = true)
            Glyph(R.Refresh, "刷新云盘", enabled = !loading) { r.selected.clear(); refresh++ }
        }
        DetailHeader("音乐云盘", heading,
            remember(all, pages) { detailMetadata(null, all.orEmpty(), pages.any { it.more }) }, all?.firstOrNull(), false, songs,
            filtered == null || loading, { hit ->
                Glyph(R.Shuffle, "随机播放", enabled = songs.isNotEmpty(), hit = hit) { player.play(songs.shuffled()) }
            }, management + ("歌单迁移" to { go(Page.Transfer) }))
    }) { columns ->
        if (drives.isEmpty()) item {
            Blank(R.CloudOff, "没有可用的云盘", "登录支持音乐云盘的账户后即可查看。") {
                AccountSwitcher()
                Pill(step.label) { go(step.page, step.id) }
            }
        }
        for ((source, response) in drives) {
            val error = response.error ?: continue
            item(key = "drive-error-" + source.id) {
                Blank(R.CloudOff, "${source.name}加载失败", error) {
                    RecoveryAction(response, source)
                    Pill("重试",R.Refresh) { response.reload(keepContent = true) }
                }
            }
        }
        if (drives.isNotEmpty() && size == 0 && !loading && drives.all { it.second.error == null && it.second.page.files.isEmpty() }) {
            item { Blank(R.Cloud, "云盘还没有歌曲", "上传音乐后可在这里刷新查看。") { CloudUploads(drives.map { it.first }) } }
        }
        if (loading && size == 0) filteringRows(8, columns, if (compactWindow) 54 else 64)
        else if (filtered == null) filteringRows(size, columns, if (compactWindow) 54 else 64)
        else if (songs.isEmpty() && size > 0) item {
            Blank(R.SearchOff, "没有匹配的歌曲", "仅搜索已载入的云盘歌曲。") {
                Pill("清除搜索") { r.query = "" }
            }
        }
        collectionTracks(this@CloudList, trackRows, columns)
        for ((source, response) in drives) {
            unmatchedFiles(this@CloudList,response.page.files,source.name.takeIf { drives.size > 1 })
            if (response.page.more && response.error == null) item(key = "drive-more-" + source.id) {
                Pill(if (response.loading) "正在读取…" else "加载更多 · " + source.name,
                    R.ExpandMore, enabled = !response.loading) { response.more() }
            }
        }
    }
}

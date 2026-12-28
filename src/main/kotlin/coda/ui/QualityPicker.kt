// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda 0.1.7 PlaybackSourcePicker and CodaAndroid PlaybackSourceUI.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coda.core.*
import coda.accessHelp
import kotlinx.coroutines.*

internal val qualityChoices = qualityLabels + ("highest" to "最高可用")
internal fun qualityName(raw: String): String = qualityChoices[qualityLevel(raw)]
    ?: if (raw.matches(Regex("[0-9]{2,4}[kK]"))) "${raw.dropLast(1)} kb/s" else "音质未知"

private val modes = mapOf("auto" to "自动", "official" to "官方", "custom" to "自定义")
private val QualityOption.id get() = Triple(group,selection.provider,if (group == QualityGroup.Local) selection.pin else selection.quality)

private fun Playback.using(row: QualityOption) = when {
    row.selection.provider == "local" -> resolvedProvider == "local" && resolvedPin == row.selection.pin
    resolvedPin.isBlank() -> false
    else -> resolvedPin == row.selection.pin
}

private fun Playback.evidence(song: Song,row: QualityOption): QualityOption {
    if (!using(row) || preview || format.isBlank() || !song.matchesAudioDuration(decodedDurationMs)) return row
    return row.copy(verified = QualityFacts(resolvedQuality,format,decodedDurationMs,
        row.verified?.sizeBytes, row.verified?.verificationMs))
}

internal fun QualityFacts.measurements() = listOfNotNull(
    sizeBytes?.takeIf { it > 0 }?.let {
        if (it < 1_048_576) "${(it + 1023) / 1024} KiB" else "%.1f MiB".format(it / 1_048_576.0)
    },
    verificationMs?.takeIf { it >= 0 }?.let { if (it == 0L) "验证用时 <1 ms" else "验证用时 $it ms" },
).joinToString(" · ")

// DownloadSourceSearch.firstFoundOnly. Each provider has one platform for a
// particular recording. A manual tier check remains possible after a hit.
internal suspend fun queryTiers(targets: List<QualityOption>, run: suspend (QualityOption) -> Boolean) {
    for (row in targets.groupBy { it.group to it.selection.provider }.values) {
        val custom = row.first().group == QualityGroup.Custom
        for (tier in if (custom) row.sortedByDescending { qualityRank(it.selection.quality) } else row) {
            if (run(tier) && custom) break
        }
    }
}

internal enum class QualityFailure(val label: String, val canSearch: Boolean = false) {
    Ambiguous("有多个相近版本，请手动核对", true), NoMatch("未匹配到相同录音", true),
    Timeout("查询超时"), Duration("时长不符或仅供试听"), Other("查询失败")
}

internal fun qualityFailure(error: Exception) = when {
    error is TimeoutCancellationException -> QualityFailure.Timeout
    error is RecordingUnavailable -> if (error.ambiguous) QualityFailure.Ambiguous else QualityFailure.NoMatch
    error.message == "音频时长不符" -> QualityFailure.Duration
    else -> QualityFailure.Other
}

private class QualityList(private val service: QualityService, private val song: Song, private val valid: () -> Boolean) {
    var rows by mutableStateOf(emptyList<QualityOption>())
    var loading by mutableStateOf(true)
    var running by mutableStateOf<QualityOption?>(null)
    var error by mutableStateOf("")
    var help by mutableStateOf<AccessHelp?>(null)
    val failed = mutableStateMapOf<Triple<QualityGroup,String,String>,QualityFailure>()
    val reviews = mutableStateMapOf<String,VersionReview>()
    private var job: Job? = null

    suspend fun load(selection: Selection) {
        loading = true
        try {
            val data = service.inventory(song,selection)
            if (valid()) rows = data
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            help = e.accessHelp(song.sourceId)
            error = help?.issue?.label ?: "无法读取音源，请重新打开音源优选"
        }
        finally { loading = false }
    }

    suspend fun refresh() {
        if (!valid() || loading) return
        val snapshot = rows
        val updated = service.resources(song,snapshot)
        if (valid() && snapshot === rows) rows = updated
    }

    fun cancel() { job?.cancel() }

    fun verified(result: QualityOption) {
        reviews.remove(result.selection.provider)
        failed.remove(result.id)
        rows = rows.map { if (it.id == result.id) result else it }
    }

    fun query(scope: CoroutineScope, targets: List<QualityOption>, claims: Boolean = false) {
        if (job?.isActive == true || !valid()) return
        job = scope.launch {
            error = ""
            help = null
            try {
                queryTiers(targets) { row ->
                    ensureActive()
                    if (!valid()) return@queryTiers false
                    if (row.selection.provider in reviews) return@queryTiers false
                    running = row
                    failed.remove(row.id)
                    try {
                        if (claims) {
                            val options = withTimeout(30_000) { service.claims(song,row) }
                            if (!valid()) return@queryTiers false
                            if (options.isEmpty()) error = "未返回此曲音质，可逐档查询"
                            else {
                                val old = rows.filter { it.group == row.group && it.selection.provider == row.selection.provider }
                                val keep = old.filter { it.verified != null || it.selection.pin.isNotEmpty() }
                                val updated = (keep.map { it.copy(hasOptions = false) } + options).distinctBy { it.id }
                                rows = rows.flatMap { if (it == old.first()) updated else if (it in old) emptyList() else listOf(it) }
                            }
                            false
                        } else {
                            val result = withTimeout(45_000) { service.query(song,row) }
                            ensureActive()
                            if (!valid()) return@queryTiers false
                            verified(result)
                            result.issue == null && result.verified != null
                        }
                    } catch (e: Exception) {
                        ensureActive()
                        if (!valid()) return@queryTiers false
                        val reason = qualityFailure(e)
                        e.accessHelp(row.selection.provider.ifBlank { song.sourceId })?.let { help = it }
                        if (reason.canSearch && e is RecordingUnavailable && row.group == QualityGroup.Platform) {
                            reviews[row.selection.provider] = VersionReview(row,e.alternatives,rows)
                        } else if (claims) error = "查询音质失败，可逐档查询" else failed[row.id] = reason
                        false
                    }
                }
            } finally { running = null }
        }
    }
}

@Composable
internal fun Session.QualityPicker(p: Playback, dismiss: () -> Unit) {
    val slot = remember { p.currentId }
    val song = remember { p.song }
    val service = player.quality
    if (slot == null || song == null || slot != p.currentId || song != p.song || service == null) {
        LaunchedEffect(Unit) { dismiss() }
        return
    }
    val state by online.state.collectAsState()
    val snapshot = remember { state }
    var mode by audioPreference("playbackSourceMode","auto")
    val controller = remember(mode) {
        QualityList(service,song) { player.state.value.currentId == slot && player.state.value.mixPercent == null && online.state.value == snapshot }
    }
    val jobs = rememberCoroutineScope()
    val close = {
        controller.cancel()
        player.cancelSwitch(slot)
        dismiss()
    }
    if (state != snapshot) {
        LaunchedEffect(Unit) { close() }
        return
    }
    DisposableEffect(controller) { onDispose { controller.cancel(); player.cancelSwitch(slot) } }
    LaunchedEffect(controller) { controller.load(player.state.value.selection) }
    LaunchedEffect(controller,p.resolvedPin,controller.running) {
        while (isActive) {
            controller.refresh()
            delay(2500)
        }
    }
    val metered = currentNetworkMetered()
    var normal by audioPreference("audioQuality","exhigh")
    var limited by audioPreference("audioQualityMetered","exhigh")
    fun prefer(cost: Boolean, tier: String) {
        prefs.put(if (cost) "audioQualityMetered" else "audioQuality",tier)
        if (cost) limited = tier else normal = tier
    }
    var requested by remember(mode) { mutableStateOf<Pair<QualityOption,Boolean>?>(null) }
    LaunchedEffect(p.selection,p.switching,p.error,requested) {
        val (target,cost) = requested ?: return@LaunchedEffect
        if (!p.switching && p.selection == target.selection && p.using(target)) {
            if (target.group == QualityGroup.Original && target.selection.quality in qualityChoices)
                prefer(cost,target.selection.quality)
            requested = null
        } else if (p.error != null && !p.switching) requested = null
    }
    val busy = p.mixPercent != null || p.switching || controller.running != null || controller.loading
    fun choose(row: QualityOption) {
        if (busy || player.state.value.mixPercent != null || player.state.value.currentId != slot || snapshot != online.state.value) return
        if (p.using(row)) {
            if (row.group == QualityGroup.Original && row.selection.quality in qualityChoices)
                prefer(metered,row.selection.quality)
        } else {
            requested = row to metered
            player.switchFor(slot,row.selection)
        }
    }
    val rows = remember(mode,controller.rows,p.resolvedPin,p.resolvedProvider,p.format,p.resolvedQuality,p.decodedDurationMs,p.preview) {
        controller.rows.filter { state.allowsAudio(mode,song,it.selection.provider) }.map { p.evidence(song,it) }
    }
    val best = remember(rows) { bestQuality(rows) }
    val found = rows.filter { it.group == QualityGroup.Custom && it.verified != null && it.issue == null }
        .mapTo(mutableSetOf()) { it.selection.provider }
    val remaining = rows.filter { it.verified == null && it.issue == null && it.id !in controller.failed && !p.using(it)
        && it.selection.provider !in controller.reviews
        && (it.group != QualityGroup.Custom || it.selection.provider !in found) }
    val custom = controller.rows.any { it.group == QualityGroup.Custom && it.issue == null }
    val automaticCustom = controller.rows.any { it.group == QualityGroup.Custom && it.issue == null && it.automatic }
    val provider = when (p.resolvedProvider) {
        "local" -> if (song.sourceId == "local") "本地文件" else "已下载"
        else -> state.sources.find { it.id == p.resolvedProvider }?.name
            ?: state.plugins.find { it.id == p.resolvedProvider }?.name ?: "尚未解析音源"
    }
    val fileOnly = song.sourceId == "local"
    val scroll = rememberLazyListState()
    var review by remember(mode) { mutableStateOf<VersionReview?>(null) }
    var preferences by remember { mutableStateOf(false) }
    val expanded = remember { mutableStateMapOf<String,Boolean>() }
    var reveal by remember { mutableStateOf<String?>(null) }
    val preferred = if (metered) limited else normal
    val height = when {
        fileOnly -> Dp.Unspecified
        state.sources.size <= 1 && !custom -> 560.dp
        else -> 680.dp
    }
    CodaSheet({ if (review != null) review = null else close() },560.dp,height) {
        val pending = review
        if (pending != null) {
            VersionPicker(song,pending,service,valid = {
                val active = player.state.value
                review === pending && active.currentId == slot && active.song == song && active.mixPercent == null &&
                    !active.switching && online.state.value == snapshot
            },back = { review = null }) { row ->
                controller.verified(row)
                review = null
                choose(row)
            }
            return@CodaSheet
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp,vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Title("音源优选",Modifier.weight(1f),18)
            if (p.switching || controller.running != null) {
                CircularProgressIndicator(Modifier.size(15.dp),strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Pill(if (p.switching) "取消切换" else "取消查询") {
                    requested = null
                    controller.cancel()
                    player.cancelSwitch(slot)
                }
            } else Pill("完成",strong = true,onClick = close)
        }
        HorizontalDivider(color = colors.outlineVariant)
        val status = when {
            p.switching -> "正在切换音源，保留当前进度…"
            controller.running != null -> "正在查询 · ${controller.running?.title}"
            else -> p.error ?: controller.error
        }
        if (status.isNotEmpty()) Line(status,Modifier.padding(horizontal = 18.dp,vertical = 6.dp),12,
            if (busy) colors.primary else colors.error)
        if (fileOnly) {
            // A restored queue can be paused without a deck. Show the file probe separately
            // from the audible decoder and never offer a redundant switch to the same file.
            val local = rows.singleOrNull()
            val facts = local?.verified
            val decoded = p.resolvedProvider == "local" && p.format.isNotBlank()
            val tier = if (decoded) p.resolvedQuality else facts?.quality
            val info = if (decoded) p.format else facts?.format
            val note = when {
                decoded -> if (p.playing) "正在播放本地文件" else "已暂停 · 当前使用本地文件"
                controller.loading -> "正在检查本地文件…"
                facts == null -> local?.issue ?: "无法读取本地文件，请检查文件位置"
                p.loading -> "已检查文件 · 播放器正在准备解码"
                else -> "已检查文件 · 播放器尚未开始解码"
            }
            Column(Modifier.fillMaxWidth().padding(18.dp),Arrangement.spacedBy(14.dp)) {
                Bar {
                    Cover(song,Modifier.size(64.dp), thumbnail = 64.dp)
                    Column(Modifier.weight(1f),Arrangement.spacedBy(3.dp)) {
                        Title(listOf(song.title,song.artist).filter(String::isNotBlank).joinToString(" · "),size = 15)
                        Line(if (tier.isNullOrBlank()) "本地文件" else "本地文件 · ${qualityName(tier)}",
                            color = colors.primary,weight = FontWeight.Medium)
                        if (!info.isNullOrBlank()) Caption(info)
                        facts?.measurements()?.takeIf { it.isNotEmpty() }?.let { Caption(it) }
                    }
                }
                HorizontalDivider(color = colors.outlineVariant)
                Bar {
                    if (controller.loading && !decoded) CircularProgressIndicator(Modifier.size(15.dp),strokeWidth = 2.dp)
                    else Icon(if (decoded) R.GraphicEq else R.Info,null,Modifier.size(16.dp),tint = colors.onSurfaceVariant)
                    Caption(note,Modifier.weight(1f))
                }
            }
            return@CodaSheet
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val short = maxHeight < 440.dp
            val animate = detailMotion
            LaunchedEffect(reveal) {
                val key = reveal ?: return@LaunchedEffect
                try {
                    withFrameNanos {}
                    val item = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return@LaunchedEffect
                    scroll.revealExpanded(item,animate)
                } finally { if (reveal == key) reveal = null }
            }
            LazyColumn(Modifier.fillMaxSize(),state = scroll,contentPadding = PaddingValues(18.dp,if (short) 8.dp else 14.dp),
                verticalArrangement = Arrangement.spacedBy(if (short) 8.dp else 12.dp)) {
                item {
                    val info = listOfNotNull(provider.takeIf { p.resolvedProvider.isNotBlank() },
                        qualityName(p.resolvedQuality).takeIf { p.resolvedQuality.isNotBlank() },
                        p.format.takeIf(String::isNotBlank),"试听".takeIf { p.preview })
                    VersionHeader(song,info.takeIf { it.isNotEmpty() }?.joinToString(" · "))
                    val help = controller.help ?: p.accessHelp ?: if (!controller.loading && rows.isEmpty())
                        state.missingAccess(song.sourceId,AccessIssue.Playback) else null
                    if (help != null && !busy) Bar {
                        Caption(help.issue.label, Modifier.weight(1f))
                        AccessLink(help,close)
                    }
                }
                item(key = "preferences") {
                    Row(Modifier.fillMaxWidth().clip(small).background(colors.surfaceVariant.copy(.55f))
                        .control(true,{
                            preferences = !preferences
                            reveal = "preferences".takeIf { preferences }
                        },small).padding(horizontal = 12.dp,vertical = 10.dp),
                        Arrangement.spacedBy(8.dp),Alignment.CenterVertically) {
                        Icon(R.Tune,null,Modifier.size(17.dp),colors.onSurfaceVariant)
                        Line("音质偏好",Modifier.weight(1f),weight = FontWeight.Medium)
                        Caption(listOfNotNull(modes[mode],if (metered) "计费网络" else "常规网络",
                            qualityName(preferred)).joinToString(" · "))
                        Icon(if (preferences) R.ExpandLess else R.ExpandMore,if (preferences) "收起" else "展开",
                            Modifier.size(17.dp),colors.onSurfaceVariant)
                    }
                    if (!preferences) return@item
                    Spacer(Modifier.height(if (short) 8.dp else 12.dp))
                    Panel {
                        if (custom || mode == "custom") {
                            Bar {
                                Line("音源模式",Modifier.weight(1f))
                                modes.filterKeys { custom || it != "custom" }.forEach { (id,title) ->
                                    Pill(title,strong = mode == id,enabled = !busy && (id != "custom" || automaticCustom)) {
                                        mode = id
                                        prefs.put("playbackSourceMode",id)
                                    }
                                }
                            }
                            if (!automaticCustom && custom) {
                                Caption("仅获手动查询授权。请在插件与音源中允许自动匹配后再启用自定义模式。")
                                val id = rows.first { it.group == QualityGroup.Custom && it.issue == null }.selection.provider
                                val issue = if (state.accessOwner(id)?.lx == true) AccessIssue.LxAutomatic else AccessIssue.Automatic
                                AccessLink(AccessHelp(issue,id),close)
                            }
                            else Caption(when (mode) {
                                "official" -> "仅使用平台音源，官方指资源所属平台。"
                                "custom" -> if (custom) "仅使用已启用的独立音源与 LX。" else "没有可用自定义音源，请恢复自动选择。"
                                else -> "优先使用平台音源，必要时尝试自定义音源。"
                            })
                            HorizontalDivider(color = colors.outlineVariant)
                        }
                        for (cost in listOf(false,true)) key(cost) {
                            ListeningPreference(cost,cost == metered,if (cost) limited else normal,!busy) { tier ->
                                requested = null
                                prefer(cost,tier)
                            }
                        }
                        HorizontalDivider(color = colors.outlineVariant)
                        SpatialPreference()
                        Bar {
                            Caption("更改当前网络档位将重新选择在线音源",Modifier.weight(1f))
                            Pill("按偏好重新选择",enabled = !busy && (mode != "custom" || automaticCustom)) {
                                requested = null
                                player.switchFor(slot,Selection())
                            }
                        }
                    }
                }
                item {
                    QualityComparison(p,best,remaining,controller.loading,busy,::choose) { controller.query(jobs,it) }
                }
                if (!controller.loading && rows.isEmpty()) item { Caption("暂无可用音源，请检查文件或插件授权。") }
                for (group in QualityGroup.entries) {
                    val groups = rows.filter { it.group == group }.groupBy { if (group == QualityGroup.Local) "" else it.selection.provider }
                    if (groups.isEmpty()) continue
                    item {
                        Title(when (group) {
                            QualityGroup.Local -> "本地副本"
                            QualityGroup.Original -> "所属平台"
                            QualityGroup.Platform -> "其他平台"
                            QualityGroup.Custom -> "自定义音源"
                        },size = 15)
                    }
                    for ((id,options) in groups) {
                        val key = group.name + ":" + id
                        item(key = key) {
                            val open = expanded[key] ?: (group == QualityGroup.Local || group == QualityGroup.Original || groups.size == 1 && options.size <= 3)
                            SourceOptions(p,state,controller,options,best,preferred,busy,open,
                                close = close,
                                toggle = {
                                    expanded[key] = !open
                                    reveal = key.takeUnless { open }
                                },
                                query = { row,claims -> controller.query(jobs,listOf(row),claims) },
                                find = { review = it }, choose = ::choose)
                        }
                    }
                    if (group == QualityGroup.Original) item { Caption("切换成功后，同时设置当前网络的音质偏好。") }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(scroll),Modifier.align(Alignment.CenterEnd).fillMaxHeight())
        }
    }
}

@Composable
private fun QualityComparison(p: Playback, best: QualityOption?, remaining: List<QualityOption>,
                              loading: Boolean, busy: Boolean, choose: (QualityOption) -> Unit,
                              query: (List<QualityOption>) -> Unit) {
    val platforms = remaining.filter { it.group == QualityGroup.Platform || it.group == QualityGroup.Original }
    val scripts = remaining.filter { it.group == QualityGroup.Custom }
    val finished = !loading && platforms.isEmpty() && scripts.isEmpty()
    if (finished && best == null) {
        Row(Modifier.fillMaxWidth().padding(6.dp), Arrangement.spacedBy(8.dp),Alignment.CenterVertically) {
            Icon(R.Info,null,Modifier.size(17.dp),colors.onSurfaceVariant)
            Caption("暂时没有已验证的整曲，请查看下方音源。",Modifier.weight(1f))
        }
        return
    }
    Panel {
        Bar {
            Icon(R.GraphicEq,null,Modifier.size(22.dp),colors.primary)
            Column(Modifier.weight(1f),Arrangement.spacedBy(3.dp)) {
                Title(if (best == null) "比对音源" else "最佳音源",size = 15)
                Caption(when {
                    loading -> "正在检查本地副本…"
                    best != null -> "${best.title} · ${qualityName(best.verified!!.quality)}"
                    else -> "同音质优先本地，查询可能消耗平台额度"
                })
            }
            if (best != null) {
                if (p.using(best)) Icon(R.CheckCircle,"正在使用最佳音源",Modifier.size(20.dp),colors.primary)
                else Pill("切换到最佳",strong = true,enabled = !busy) { choose(best) }
            } else if (platforms.isNotEmpty()) {
                Pill("比对平台音源",strong = true,enabled = !busy) { query(platforms) }
            }
        }
        if (scripts.isNotEmpty() || best != null && platforms.isNotEmpty()) {
            if (scripts.isNotEmpty()) PreferenceNote("每个自定义音源找到整曲后即停止查询。查询可能消耗额度。")
            else PreferenceNote("查询可能消耗平台额度。")
            PreferenceActions {
                if (best != null && platforms.isNotEmpty()) Pill("继续比对",enabled = !busy) { query(platforms) }
                if (scripts.isNotEmpty()) Pill("查询自定义音源",strong = best == null && platforms.isEmpty(),enabled = !busy) { query(scripts) }
            }
        }
    }
}

@Composable
private fun Session.SourceOptions(
    p: Playback, state: PlatformState, controller: QualityList, options: List<QualityOption>,
    best: QualityOption?, preferred: String, busy: Boolean, open: Boolean,
    close: () -> Unit, toggle: () -> Unit, query: (QualityOption,Boolean) -> Unit,
    find: (VersionReview) -> Unit, choose: (QualityOption) -> Unit,
) {
    val first = options.first()
    val local = first.group == QualityGroup.Local
    val provider = first.selection.provider
    val review = if (first.group == QualityGroup.Platform) controller.reviews[provider] else null
    val multiple = options.size > 1
    val source = state.sources.firstOrNull { it.id == provider }
    val sameIssue = first.issue?.takeIf { problem -> options.all { it.issue == problem } }
    val expandable = multiple && review == null && sameIssue == null && !local
    val using = options.firstOrNull { p.using(it) }
    val verified = options.count { it.verified != null && it.issue == null }
    val active = controller.running?.takeIf { it.selection.provider == provider }
    Panel {
        if (!local) Bar {
            Row(Modifier.weight(1f).clip(small).then(if (expandable) Modifier.action(toggle) else Modifier).heightIn(min = 34.dp),
                Arrangement.spacedBy(10.dp),Alignment.CenterVertically) {
                if (source != null) {
                    PlatformMark(source,24)
                } else Icon(R.Extension,null,Modifier.size(22.dp),colors.onSurfaceVariant)
                Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(),Arrangement.spacedBy(7.dp),Alignment.CenterVertically) {
                        Title(first.title,Modifier.weight(1f,fill = false),14)
                        first.account?.let { Caption(it,Modifier.widthIn(max = 96.dp)) }
                    }
                    val summary = when {
                        sameIssue != null -> sameIssue
                        review != null -> if (review.alternatives.isEmpty()) QualityFailure.NoMatch.label else
                            "找到 ${review.alternatives.size} 个相近版本，请选择"
                        active != null -> "正在查询${qualityName(active.selection.quality)}…"
                        using != null -> "正在使用 · ${qualityName(using.verified?.quality ?: using.selection.quality)}"
                        verified > 0 -> "已验证 ${verified} 档音质"
                        multiple -> "${options.size} 档音质"
                        else -> ""
                    }
                    if (summary.isNotEmpty() && (review != null || sameIssue != null || expandable && !open)) Line(summary,size = 12,
                        color = if (using != null || review != null) colors.secondary else colors.onSurfaceVariant)
                }
                if (expandable) Icon(if (open) R.ExpandLess else R.ExpandMore,if (open) "收起音质" else "展开音质",
                    Modifier.size(18.dp),colors.onSurfaceVariant)
            }
            if (sameIssue != null && first.accessIssue != null && !busy) AccessLink(AccessHelp(first.accessIssue,provider),close)
            else if (review != null) Pill("查找版本",R.Search,enabled = !busy) { find(review) }
            else {
                if (first.hasOptions) Pill("查询此曲音质",enabled = !busy) { query(first,true) }
                if (first.group == QualityGroup.Platform && (!multiple || open)) {
                    val ready = options.filter { it.issue == null }
                    val target = ready.firstOrNull { it.selection.quality == preferred } ?: ready.firstOrNull()
                    if (target != null) Glyph(R.Search,"在${first.title}查找版本",enabled = !busy) {
                        find(VersionReview(target,emptyList(),ready,searched = false))
                    }
                }
            }
        }
        if (review != null || local || sameIssue == null && (!multiple || open)) {
            val visible = if (review == null) options else options.filter { it.verified != null || p.using(it) }
            for ((index,row) in visible.withIndex()) key(row.id) {
                if (index > 0 || !local) HorizontalDivider(color = colors.outlineVariant.copy(.65f))
                val failed = if (row.verified == null) controller.failed[row.id] else null
                TierRow(row,p.using(row),row == best,preferred,busy,controller.running?.id == row.id,failed) {
                    if (row.verified == null) query(row,false) else choose(row)
                }
            }
        }
    }
}

@Composable
private fun TierRow(row: QualityOption, current: Boolean, best: Boolean, preferred: String, busy: Boolean,
                    querying: Boolean, failed: QualityFailure?, activate: () -> Unit) {
    val tier = row.selection.quality
    val original = row.group == QualityGroup.Original
    val result = row.verified
    val title = if (row.group == QualityGroup.Local) row.title else qualityName(tier)
    Bar {
        Column(Modifier.weight(1f),Arrangement.spacedBy(2.dp)) {
            Line(if (original && tier == preferred) "$title · 期望" else title,weight = FontWeight.Medium)
            when {
                querying -> Caption("正在查询…")
                row.issue != null -> Line(row.issue,size = 12,color = colors.error)
                failed != null -> Line(failed.label,size = 12,color = colors.error)
                result != null -> {
                    if (row.downgraded) Line("实际为${qualityName(result.quality)}，低于标称音质",size = 12,color = colors.error)
                    val info = listOfNotNull(qualityName(result.quality).takeIf { !row.downgraded && it != title },
                        result.format,result.measurements()).filter(String::isNotBlank)
                    if (info.isNotEmpty()) Caption(info.joinToString(" · "))
                }
            }
        }
        if (best || current) Line(if (current) "使用中" else "最佳",size = 12,color = colors.secondary)
        if (row.issue == null && (!current || original && result != null && tier != preferred)) {
            Pill(when {
                current -> "设为期望"
                failed != null -> "重试"
                result != null -> "切换"
                else -> "查询"
            },enabled = !busy,onClick = activate)
        }
    }
}

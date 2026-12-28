// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 MeteredDownloadAlert and DownloadSourcePicker, adapted to Windows network costs.
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import coda.core.downloadPreference
import coda.accessHelp
import coda.core.AccessHelp
import coda.core.AccessIssue
import coda.core.preferredTier
import coda.core.Download
import coda.core.Selection
import coda.core.Song
import coda.core.Tier
import coda.system.meteredNetwork
import kotlinx.coroutines.*

private const val noticeKey = "downloads.customSourceNoticeAccepted"

internal class DownloadPrompt(
    val count: Int,
    val single: Song? = null,
    val deferred: Boolean = false,
    val proceed: (Boolean, Selection?) -> Unit,
)

internal fun Session.requestDownloads(songs: List<Song>) {
    if (songs.isEmpty() || downloadPrompt != null) return
    val owner = route
    val selectionSnapshot = owner.selected.toMap()
    // Capture just the current recording's preferred source. Keep the queue
    // out of the confirmation and only build requests if the user proceeds.
    val preferred = player.state.value.let { current ->
        current.song?.takeIf { it.sourceId == current.selection.provider }?.key
    }
    downloadPrompt = DownloadPrompt(songs.size, songs.singleOrNull()) { wait, chosen ->
        work {
            val result = withContext(Dispatchers.Default) {
                val fallback = chosen ?: Selection()
                val jobs = songs.map { song ->
                    val selection = if (chosen == null && song.key == preferred) Selection(provider = song.sourceId) else fallback
                    song to selection
                }
                library.enqueueDownloads(jobs, wait)
            }
            if (selectionSnapshot.isNotEmpty()) owner.selected.complete(selectionSnapshot, result.accepted)
            val skipped = songs.size - result.added - result.failed
            notify(buildString {
                if (result.added > 0) append("已加入下载任务 · ${result.added} 首")
                if (skipped > 0) {
                    if (isNotEmpty()) append("，")
                    append("已有 $skipped 首在下载列表中")
                }
                result.lastFailure?.let {
                    if (isNotEmpty()) append("，")
                    append("${result.failed} 首未加入 · ${safeError(it)}")
                }
            })
        }
    }
}

internal fun Session.retryDownloads(jobs: List<Download>, retry: (Boolean) -> Unit) {
    if (jobs.isEmpty() || downloadPrompt != null) return
    downloadPrompt = DownloadPrompt(jobs.size, deferred = jobs.any { it.waitForUnmetered }) { wait, _ -> retry(wait) }
}

internal fun downloadChoices(song: Song, options: List<Tier>) = options.filter {
    it.selection.provider == song.sourceId && it.selection.pin.isEmpty() && it.selection.quality.isNotBlank()
}.distinctBy { it.selection }

internal fun defaultDownloadChoice(choices: List<Tier>, preferred: String): Tier? {
    val allowed = choices.filter { it.restriction.isNullOrBlank() }
    val target = preferredTier(allowed.map { it.selection.quality }, preferred)
    return allowed.firstOrNull { it.selection.quality == target }
}

@Composable
private fun Session.DownloadSource(song: Song, dismiss: () -> Unit, select: (Selection) -> Unit) {
    var choices by remember { mutableStateOf(emptyList<Tier>()) }
    var error by remember { mutableStateOf("") }
    var help by remember { mutableStateOf<AccessHelp?>(null) }
    var revision by remember { mutableStateOf<Triple<String, Long, String>?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf<Tier?>(null) }
    LaunchedEffect(attempt) {
        error = ""
        help = null
        choices = emptyList()
        selected = null
        try {
            val owner = app.transferIdentity(song.sourceId)
            check(owner.third == song.accountId) { "账户已变化，请重新选择歌曲" }
            val rows = withTimeoutOrNull(15_000) { player.quality?.downloadTiers(song).orEmpty() }
                ?: error("查询下载音质超时")
            ensureActive()
            check(owner == app.transferIdentity(song.sourceId)) { "来源已变化，请重新查询" }
            revision = owner
            choices = downloadChoices(song, rows)
            val preferred = downloadPreference(prefs, player.quality?.metered == true)
            selected = defaultDownloadChoice(choices, preferred)
            if (choices.isEmpty()) {
                help = online.state.value.missingAccess(song.sourceId,AccessIssue.Download)
                error = help?.issue?.label ?: "此录音没有提供下载授权的音源。"
            }
        } catch (failure: Exception) {
            ensureActive()
            help = failure.accessHelp(song.sourceId)
            error = safeError(failure)
        }
    }
    CodaDialog("下载音源与音质", dismiss, "下载", {
        if (revision != null && runCatching { app.transferIdentity(song.sourceId) }.getOrNull() == revision)
            selected?.let { select(it.selection) }
        else {
            selected = null
            error = "来源或账户已变化，请重新查询"
        }
    }, enabled = selected != null && error.isEmpty()) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Cover(song, Modifier.size(52.dp), thumbnail = 52.dp)
            Column(Modifier.weight(1f)) {
                Title(song.title, size = 16)
                Caption(song.artist, size = 13)
            }
        }
        if (choices.isNotEmpty() && choices.none { it.restriction.isNullOrBlank() }) {
            PreferenceNote("当前没有可下载的音质，请核对下方限制或改用其他来源。")
            Pill("重新查询", R.Refresh) { attempt++ }
        }
        when {
            error.isNotBlank() -> {
                Text(error, fontSize = 13.sp, color = colors.onSurfaceVariant)
                PreferenceActions {
                    help?.let { AccessLink(it,dismiss) }
                    Pill("重新查询", R.Refresh) { attempt++ }
                }
            }
            choices.isEmpty() -> Caption("正在查询可下载的音质…", size = 13)
            else -> choices.forEach { tier ->
                val enabled = tier.restriction.isNullOrBlank()
                Row(Modifier.fillMaxWidth().contentAction(enabled) { selected = tier }.padding(8.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    androidx.compose.material3.Icon(if (tier == selected) R.CheckCircle else R.RadioButtonUnchecked,
                        null, Modifier.size(18.dp), if (tier == selected) colors.primary else colors.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Line(tier.label, size = 14, color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
                        if (!enabled) Caption(tier.restriction.orEmpty())
                    }
                }
            }
        }
    }
}

@Composable
internal fun Session.DownloadConfirmation(prompt: DownloadPrompt) = key(prompt) {
    var accepted by remember { mutableStateOf(prefs.getBoolean(noticeKey, false)) }
    fun dismiss() { if (downloadPrompt === prompt) downloadPrompt = null }
    fun start(wait: Boolean, choice: Selection? = null) {
        if (downloadPrompt !== prompt) return
        dismiss()
        prompt.proceed(wait, choice)
    }
    if (!accepted) {
        CodaDialog("下载说明", ::dismiss, "同意并下载", {
            prefs.putBoolean(noticeKey, true)
            accepted = true
        }) {
            Text("歌曲版权归权利人所有，下载内容仅供个人学习和欣赏，请勿传播。仅可下载来源允许离线保存的歌曲。",
                fontSize = 14.sp, lineHeight = 21.sp)
        }
    } else if (prompt.single != null) {
        DownloadSource(prompt.single, ::dismiss) { start(false, it) }
    } else {
        var metered by remember { mutableStateOf<Boolean?>(null) }
        var showNetwork by remember { mutableStateOf(false) }
        LaunchedEffect(prompt) {
            if (prompt.count == 1 && !prompt.deferred) start(false)
            else {
                metered = withContext(Dispatchers.IO) { meteredNetwork() }
                if (metered == false) start(true) else showNetwork = true
            }
        }
        if (showNetwork) CodaDialog(if (metered == true) "当前网络按流量计费" else "无法确认当前网络是否计费",
            ::dismiss, "继续下载", { start(false) }, secondary = { Pill("等待非计费网络") { start(true) } }) {
            Text("下载 ${prompt.count} 首歌曲可能消耗较多流量。", fontSize = 14.sp, lineHeight = 21.sp)
        }
    }
}

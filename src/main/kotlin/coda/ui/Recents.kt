// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 Features/Pages/LibraryPages.swift, RecentsView and RecentsList.
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import coda.core.Song
import coda.core.Source
import coda.core.Account
import coda.library.ListeningEvent
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private const val RECENT_LIMIT = 500
private const val RECENT_METHOD = "getRecentSongs"

internal sealed class RecentSource(val label: String) {
    data object Local : RecentSource("本机")
    data object Combined : RecentSource("全部设备")
    data class Device(val id: String, val name: String) : RecentSource(name.ifBlank { "其他设备" })
    data class Platform(val source: Source) : RecentSource(source.name)
}

internal fun recentSources(
    platforms: List<Source>, devices: Map<String, String>, accounts: List<Account> = emptyList(),
) = buildList {
    add(RecentSource.Local)
    if (devices.isNotEmpty()) {
        add(RecentSource.Combined)
        devices.forEach { (id, name) -> add(RecentSource.Device(id, name)) }
    }
    platforms.filter { src -> !src.matchOnly && src.problem == null && !src.account.isNullOrBlank() && RECENT_METHOD in src.members &&
        accounts.none { it.sourceId == src.id && it.id == src.account && it.expired } }
        .forEach { add(RecentSource.Platform(it)) }
}

internal fun recentDevices(remote: List<ListeningEvent>, cutoff: Long, job: Job? = null): Map<String, String> = buildMap {
    for (row in remote) {
        job?.ensureActive()
        if (row.startedAt > cutoff && row.device.isNotBlank()) putIfAbsent(row.device, row.deviceName)
    }
}

// Device names and provider names are not unique. Never put internal IDs in the menu.
internal fun recentLabels(options: List<RecentSource>): Map<RecentSource, String> {
    val counts = hashMapOf<String, Int>()
    val used = hashSetOf<String>()
    return options.associateWith { source ->
        var name = source.label
        while (!used.add(name)) {
            val count = (counts[source.label] ?: 1) + 1
            counts[source.label] = count
            name = "${source.label} ($count)"
        }
        name
    }
}

internal fun Route.selectRecents(next: RecentSource) {
    if (next == recentSource) return
    recentSource = next
    selected.clear()
    scroll.requestScrollToItem(0)
    flowIndex = 0
    flowBack = false
    flowFocus.clear()
}

// Keep the old Windows combined view available without mixing a synced
// listening event into the device's editable history or its backup.
internal fun recentTracks(
    source: RecentSource, local: List<Song>, remote: List<ListeningEvent>, clearedAt: Long, job: Job? = null,
): List<Song> {
    if (source == RecentSource.Local) return local
    require(source == RecentSource.Combined || source is RecentSource.Device)
    val records = remote.asSequence().filter {
        job?.ensureActive()
        it.startedAt > clearedAt && it.device.isNotBlank() && (source !is RecentSource.Device || it.device == source.id)
    }.map { it.track }
    val combined = if (source == RecentSource.Combined) local.asSequence() + records else records
    return combined.distinctBy { it.key }.take(1000).toList()
}

internal class Recents(
    val source: RecentSource, val options: Map<RecentSource, String>, val tracks: List<Song>?,
    val request: Request?, val showOlder: (() -> Unit)?,
) {
    val label get() = options.getValue(source)
    val loading get() = tracks == null || tracks.isEmpty() && request?.loading == true
    val error get() = request?.error.takeIf { tracks.isNullOrEmpty() }
}

@Composable
internal fun Session.recents(local: List<Song>): Recents {
    val page = route
    val snapshots = library.snapshots
    val synced by remember(snapshots) {
        snapshots.map { it.remote to it.clearedAt }.distinctUntilChanged()
    }.collectAsState(snapshots.value.let { it.remote to it.clearedAt })
    val registry by online.state.collectAsState()
    val (remote, cutoff) = synced
    val devices = rememberLibraryContent(remote.size, remote, cutoff) { job -> recentDevices(remote, cutoff, job) }
    val platforms = aggregate(registry.sources)
    val options = remember(platforms, devices, registry.accounts) {
        recentLabels(recentSources(platforms, devices.orEmpty(), registry.accounts))
    }
    val selected = page.recentSource
    // The device index can span 20,000 synced events. Keep the selected
    // device while it loads without showing the local user's rows in its place.
    if (devices == null && (selected is RecentSource.Device || selected == RecentSource.Combined)) {
        return Recents(selected, recentLabels(options.keys.toList() + selected), null, null, null)
    }
    val source = selected.takeIf { it in options } ?: RecentSource.Local
    // Read the new origin immediately, even before the selection effect has run.
    LaunchedEffect(page, source) { if (page.recentSource !in options) page.selectRecents(RecentSource.Local) }
    val platform = (source as? RecentSource.Platform)?.source
    val response = if (platform == null) null else {
        val identity = listOf(platform, RECENT_METHOD, refresh)
        request(page, identity) {
            check(platform in online.state.value.sources) { "账户已变化" }
            val result = online.browse(platform.id, RECENT_METHOD)
            check(platform in online.state.value.sources && result.songs.all {
                it.sourceId == platform.id && it.accountId == platform.account && it.installation == platform.installation
            }) { "账户已变化" }
            result
        }
    }
    LaunchedEffect(response) {
        if (response?.olderThan(60_000L) == true) {
            page.selected.clear()
            response.reload(keepContent = true)
        }
    }
    val more = source == RecentSource.Local && !page.showOlderRecents && local.size > RECENT_LIMIT
    val tracks = when {
        response != null -> response.page.songs
        source == RecentSource.Local -> if (more) local.subList(0, RECENT_LIMIT) else local
        else -> rememberLibraryContent(remote.size, source, local, remote, cutoff) { job ->
            recentTracks(source, local, remote, cutoff, job)
        }
    }
    return Recents(source, options, tracks, response, if (more) ({ page.showOlderRecents = true }) else null)
}

internal fun Session.clearRecents(page: Route) {
    ask("清空本机播放记录？", "只清空本机的最近播放。听歌报告、其他设备和平台账号的记录都会保留。",
        "清空", destructive = true) {
        work {
            library.clearHistory()
            if (page.recentSource == RecentSource.Local) page.selected.clear()
        }
    }
}

internal fun Session.recentActions(recent: Recents): List<Pair<String, () -> Unit>> {
    val page = route
    return buildList {
        if (recent.request != null && !recent.request.loading) add("刷新最近播放" to {
            page.selected.clear()
            recent.request.reload(keepContent = true)
        })
        recent.showOlder?.let { add("显示全部本机记录" to it) }
        if (recent.source == RecentSource.Local && !recent.tracks.isNullOrEmpty()) {
            add("清空本机播放记录" to { clearRecents(page) })
        }
    }
}

@Composable
internal fun Session.RecentSourceButton(recent: Recents, hit: Int) {
    val page = route
    var expanded by remember(page) { mutableStateOf(false) }
    Glyph(R.Schedule, "切换播放记录来源", hit = hit, size = 22) { expanded = true }
    CodaMenu(expanded, { expanded = false }, Modifier.widthIn(max = 320.dp).heightIn(max = 380.dp)) {
        for ((source, name) in recent.options) Menu(name, checked = source == recent.source) {
            expanded = false
            page.selectRecents(source)
        }
    }
}

@Composable
internal fun Session.RecentsBar(recent: Recents, flow: Boolean) {
    val page = route
    val failed = !recent.tracks.isNullOrEmpty() && recent.request?.error != null
    val actions = if (flow) recentActions(recent) else emptyList()
    if (!failed && (!flow || recent.options.size == 1 && actions.isEmpty())) return
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        if (flow && recent.options.size > 1) {
            Choices(recent.label, recent.options.map { (option, name) ->
                name to { page.selectRecents(option) }
            }, R.Schedule)
        }
        if (failed) {
            Caption("刷新失败，仍显示上次记录", Modifier.weight(1f))
            Pill("重试") { recent.request?.reload(keepContent = true) }
        } else Spacer(Modifier.weight(1f))
        if (actions.isNotEmpty()) Box {
            var expanded by remember(recent.source) { mutableStateOf(false) }
            Glyph(R.MoreHoriz, "更多播放记录操作") { expanded = true }
            CodaMenu(expanded, { expanded = false }) {
                actions.forEach { (name, action) -> Menu(name) { expanded = false; action() } }
            }
        }
    }
}

@Composable
internal fun Session.RecentFailure(recent: Recents) {
    Blank(R.WifiOff, "最近播放加载失败", recent.error.orEmpty()) {
        recent.request?.let { request ->
            RecoveryAction(request, (recent.source as? RecentSource.Platform)?.source)
            Pill("重试", R.Refresh) { request.reload() }
        }
    }
}

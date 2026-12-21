// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 TrackList and Coda Android TrackActionsMenu.
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.automirrored.rounded.ManageSearch
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import coda.core.Song
import coda.core.Source

internal fun Song.availableSearchVersion(source: Source?): Boolean =
    source != null && !source.matchOnly && source.problem == null && belongsTo(source)

// Two explicitly selected versions can have separate visible rows. In that
// case only the row for the actual queue item gets a transport indicator.
internal fun Song.showsCurrentTrack(current: Song?, versions: List<Song>, selected: Map<String, Song>): Boolean {
    if (current == null) return false
    fun Song.matches() = sameIdentity(current) && (installation == current.installation ||
        installation.isEmpty() || current.installation.isEmpty())
    if (matches()) return true
    return versions.size > 1 && current.key !in selected && versions.any { it.matches() }
}

@Composable
internal fun Session.SearchVersions(
    versions: List<Song>, compact: Boolean, expanded: Boolean, show: (Boolean) -> Unit,
) {
    val count = versions.size
    val first = versions.first()
    val chosen = if (first.key in route.selected) sourceIndex[first.sourceId]?.takeIf(first::availableSearchVersion) else null
    Box {
        Row(Modifier.height(if (compact) 20.dp else 30.dp).clip(small)
            .background(colors.onSurface.copy(.055f))
            .semantics { contentDescription = "跨平台版本 · $count 个来源" }
            .contentAction { show(true) }
            .padding(horizontal = if (compact) 3.dp else 8.dp),
            Arrangement.spacedBy(if (compact) 2.dp else 4.dp), Alignment.CenterVertically) {
            if (chosen != null) {
                PlatformMark(chosen, if (compact) 13 else 16)
                Line(chosen.name, Modifier.widthIn(max = if (compact) 40.dp else 130.dp), size = if (compact) 10 else 12)
            } else {
                for (index in 0 until minOf(count, if (compact) 2 else 3)) {
                    val version = versions[index]
                    val source = sourceIndex[version.sourceId]
                    if (source != null && version.availableSearchVersion(source)) PlatformMark(source, if (compact) 13 else 16)
                }
                if (!compact) Line("$count 个版本", size = 12)
                else if (count > 2) Line("+${count - 2}", size = 10)
            }
            Icon(R.ExpandMore, null, Modifier.size(if (compact) 12.dp else 15.dp), colors.onSurfaceVariant)
        }
        CodaMenu(expanded, { show(false) }, Modifier.width(334.dp).heightIn(max = 372.dp)) {
            val owner = route
            val revision = owner.searchVersion
            val platform = owner.platform
            val selecting = owner.selected.isNotEmpty()
            Caption(if (selecting) "选择版本" else "播放版本", Modifier.padding(horizontal = 16.dp, vertical = 5.dp))
            versions.forEachIndexed { index, song ->
                val source = sourceIndex[song.sourceId]
                val name = source?.name ?: song.sourceId
                val selectedVersion = song.key in owner.selected
                val current = song.showsCurrentTrack(currentSong, emptyList(), owner.selected)
                val enabled = song.availableSearchVersion(source)
                fun invoke(action: () -> Unit) {
                    show(false)
                    // A popup can outlive its composition for a frame during dismissal.
                    if (owner !== route || owner.searchVersion != revision || owner.platform != platform) return
                    if (song.availableSearchVersion(online.state.value.sources.find { it.id == song.sourceId })) action()
                    else notify("来源或账号已变化，请重新搜索")
                }
                fun select() = invoke { owner.pick(versions, index, false) }
                Row(Modifier.padding(horizontal = 6.dp).fillMaxWidth().height(54.dp).clip(small)
                    .semantics { selected = selectedVersion }
                    .contentAction(enabled) {
                        if (selecting) select() else invoke { playFromRoute(listOf(song)) }
                    }.padding(horizontal = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                    if (source != null && enabled) PlatformMark(source, 20)
                    else Icon(R.CloudOff, null, Modifier.size(20.dp), colors.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        Line(if (current) "$name · 当前歌曲" else name,
                            color = if (current) colors.primary else colors.onSurface)
                        val album = song.album.ifBlank { song.artist.ifBlank { song.title } }
                        val duration = if (song.durationMs > 0) " · ${time(song.durationMs)}" else ""
                        Caption(if (enabled) album + duration else "来源已变化，请重新搜索")
                    }
                    Glyph(if (selectedVersion) R.CheckCircle else R.RadioButtonUnchecked,
                        (if (selectedVersion) "取消选择" else "选择") + " · $name",
                        active = selectedVersion, enabled = enabled, size = 17, hit = 28) { select() }
                    Glyph(R.SkipNext, "下一首播放 · $name", enabled = enabled, size = 17, hit = 28) {
                        invoke { player.enqueue(listOf(song), next = true) }
                    }
                    Glyph(Mirror.ManageSearch, "版本与来源 · $name", enabled = enabled, size = 19, hit = 28) {
                        invoke { go(Page.Matching, song = song) }
                    }
                }
            }
        }
    }
}

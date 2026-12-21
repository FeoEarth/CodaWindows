// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 ArtistDetailView/AlbumDetailView and Coda Android CollectionPages.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import coda.core.*
import coda.online.entry
import coda.online.text
import org.json.JSONObject

internal const val singlesTab = "singles"
internal const val albumsTab = "getArtistAlbums"
internal fun String.catalogMember() = if (this == singlesTab) albumsTab else this

internal fun Entry.isSingleRelease(): Boolean {
    if (category != Category.ALBUM) return false
    val item = runCatching { JSONObject(raw) }.getOrNull() ?: return false
    val type = item.text("releaseType", "subType").orEmpty().lowercase()
    return when {
        "ep" in type || "single" in type || "单曲" in type -> true
        "album" in type || "专辑" in type -> false
        else -> item.optInt("trackCount", item.optInt("size")) == 1
    }
}

internal fun Route.isCurrentEntry(target: Entry): Boolean {
    val current = resolvedEntry ?: entry ?: return false
    return current.category == target.category && current.id == target.id && current.sourceId == target.sourceId &&
        current.accountId == target.accountId && current.installation == target.installation
}

private fun JSONObject.isArtistNamed(name: String) =
    name.isNotBlank() && text("id")?.let { it != "0" } == true && text("name", "title") == name

// Album identity is independent of song identity. Never infer a compilation's
// artist from an arbitrary first track or cross an account/installation boundary.
internal fun Entry.creditedArtist(source: Source, songs: List<Song>, complete: Boolean): Entry? {
    if (category != Category.ALBUM || source.id != sourceId || source.account.orEmpty() != accountId ||
        installation.isBlank() || source.installation != installation || source.problem != null ||
        source.members.none { it in setOf("getArtistDetail", "getArtistTracks", albumsTab) }) return null
    val item = runCatching { JSONObject(raw) }.getOrNull() ?: return null
    val credits = listOfNotNull(item.optJSONArray("artists")?.optJSONObject(0), item.optJSONObject("artist"))
    val artist = credits.firstNotNullOfOrNull { it.text("name", "title") }
        ?: subtitle.substringBefore(" / ").trim()
    val credit = credits.firstOrNull { it.isArtistNamed(artist) }
    if (credit != null) return credit.entry(sourceId, accountId, Category.ARTIST, installation)
    val first = songs.firstOrNull() ?: return null
    if (first.sourceId != sourceId || first.accountId != accountId || first.installation != installation) return null
    val inferred = if (artist.isNotBlank()) artist else first.artist.takeIf { name ->
        name.isNotBlank() && complete && item.optInt("trackCount") <= songs.size &&
            songs.all { it.artist == name && it.sourceId == sourceId && it.accountId == accountId && it.installation == installation }
    } ?: return null
    val payload = runCatching { JSONObject(first.raw ?: return null) }.getOrNull() ?: return null
    val artists = payload.optJSONArray("artists") ?: return null
    for (i in 0 until artists.length()) {
        val candidate = artists.optJSONObject(i) ?: continue
        if (candidate.isArtistNamed(inferred))
            return candidate.entry(sourceId, accountId, Category.ARTIST, installation)
    }
    return null
}

@Composable
internal fun Session.DiscographyShelf(owner: Route, source: Source, artist: Entry, member: String, album: Entry? = null) {
    val identity = if (album == null) listOf(refresh, source, member, "") else listOf(refresh, source, member, artist.id)
    val shelf = request(owner, identity) {
        online.detail(artist, it, member)
    }
    val entries = shelf.page.entries
    val groups = remember(entries, member, album) {
        when {
            album != null -> mapOf(member to entries.filterNot { it.id == album.id })
            member == albumsTab -> {
                val (singles, albums) = entries.partition { it.isSingleRelease() }
                linkedMapOf(albumsTab to albums, singlesTab to singles)
            }
            else -> mapOf(member to entries)
        }
    }
    val largest = groups.maxBy { it.value.size }.key
    for ((section, releases) in groups) {
        if (releases.isEmpty()) continue
        key(section) {
            val rail = owner.scrolls.getOrPut(section) { LazyListState() }
            val label = when {
                album != null -> "该歌手的其他专辑"
                section == singlesTab -> "EP 与单曲"
                section == albumsTab -> "专辑"
                else -> "相似歌手"
            }
            Bar {
                if (album != null) Title(label, Modifier.weight(1f), if (compactWindow) 19 else 22)
                else ShelfHeading(label, Modifier.weight(1f), if (compactWindow) 19 else 22) { nav.push(owner.artistSection(section)) }
                if (rail.canScrollBackward || rail.canScrollForward) Arrows(rail)
            }
            PreviewEntries(releases, rail, singleRow = true)
            // Only one rail drives the shared cursor. A short EP shelf must
            // not recursively fetch the artist's entire album catalog.
            if (shelf.canAutoPage && section == largest)
                ShelfPaging(rail, shelf.round) { shelf.more() }
        }
    }
    when {
        shelf.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
        shelf.error != null -> Bar {
            Caption(shelf.error.orEmpty(), Modifier.weight(1f))
            Pill("重试", R.Refresh) { shelf.more() }
        }
        shelf.page.more && (!shelf.canAutoPage || groups.values.all { it.isEmpty() }) ->
            Pill("加载更多", R.ExpandMore) { shelf.more() }
    }
}

@Composable
internal fun CollectionIntroduction(title: String, description: String, close: () -> Unit) {
    CodaSheet(close, 520.dp, 480.dp) {
        Column(Modifier.fillMaxSize().padding(20.dp), Arrangement.spacedBy(14.dp)) {
            Bar {
                Title(title, Modifier.weight(1f), 19)
                Pill("完成", onClick = close)
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                val scroll = rememberScrollState()
                SelectionContainer(Modifier.verticalScroll(scroll).padding(end = 14.dp)) {
                    Text(description, fontSize = 15.sp, lineHeight = 24.sp)
                }
                VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
            }
        }
    }
}

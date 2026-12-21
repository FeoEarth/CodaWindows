// SPDX-License-Identifier: AGPL-3.0-or-later
// Based on Wow-CaiCai/Coda 0.1.7 AggregateSearch and SearchIdentity.
package coda.ui

import androidx.compose.runtime.*
import coda.core.Category
import coda.core.Entry
import coda.core.Source
import coda.core.Song
import coda.online.RecordingGroup
import kotlinx.coroutines.*
import org.json.JSONObject

// Combined search asks separately for songs, artists, albums and playlists.
// Collapse connection failures on the first page only. A failed "more" must
// stay next to its results and keep its own cursor and retry button.
internal val Request.initialSearchNetworkError: Boolean
    get() = !loading && recovery == RequestRecovery.Network && error != null &&
        page.songs.isEmpty() && page.entries.isEmpty()

internal fun retryNetworkSearch(requests: Collection<Request>) {
    for (request in requests) if (request.initialSearchNetworkError) request.reload()
}

internal class SearchSnapshot<T>(val rows: T, val updating: Boolean)
private class CompletedSearch<T>(val revision: Any, val rows: T)

// Scoped by Search's query, category, providers and account revision. Keep the
// previous rows mounted while another provider or page is being ranked. A
// reload that discarded its rows must never show the old snapshot again.
@Composable
internal fun <T : Any> rememberSearchSnapshot(
    requests: List<Request>, pages: List<List<*>>, empty: T, build: suspend CoroutineScope.() -> T,
): SearchSnapshot<T> {
    if (pages.all { it.isEmpty() }) return SearchSnapshot(empty, false)
    // remember compares immutable pages. Using them as a Compose key would
    // recursively hash the entire catalog including raw plugin metadata.
    val revision = remember(pages) { Any() }
    val resets = requests.map { it.contentRevision }
    var completed by remember(resets) { mutableStateOf<CompletedSearch<T>?>(null) }
    LaunchedEffect(revision, resets) {
        val rows = withContext(Dispatchers.Default, build)
        ensureActive()
        completed = CompletedSearch(revision, rows)
    }
    val latest = completed
    return SearchSnapshot(latest?.rows ?: empty, latest?.revision !== revision)
}

// A late page can change the preferred source. Keep each explicit choice visible
// under its original key, including when two previously separate rows merge.
internal fun List<RecordingGroup>.withSelectedVersions(selected: Map<String, Song>): List<RecordingGroup> {
    if (selected.isEmpty()) return this
    fun Song.choice() = selected[key]?.takeIf { it.installation == installation }
    // Ctrl+A and selections from the local rail normally leave all primaries
    // unchanged. Keep the ranked rows and their projected song list in place.
    if (none { group ->
            group.versions.size > 1 && group.versions.any { it.key != group.primary.key && it.choice() != null }
        }) return this
    return buildList(size) {
        for (group in this@withSelectedVersions) {
            val before = size
            for (version in group.versions) {
                val choice = version.choice() ?: continue
                if (choice.key == group.primary.key) add(group)
                else add(RecordingGroup(choice, listOf(choice) + group.versions.filterNot { it.key == choice.key }))
            }
            if (size == before) add(group)
        }
    }
}

/** Keep the raw provider records intact so opening another version retains its account and installation. */
internal data class SearchCatalog(val cards: List<Entry>, val versions: Map<Entry, List<Entry>>)

private val decoratedArtist = Regex("""\p{So}|[\p{IsHan}][.。·,，'~_\-]+$""")
private val spaces = Regex("""\s+""")
private fun String.searchName() = trim().lowercase().replace(spaces, " ")

private data class CatalogIdentity(val category: Category, val title: String, val credit: String)

private fun Entry.identity(): CatalogIdentity? {
    val name = title.searchName()
    if (name.isEmpty()) return null
    return when (category) {
        Category.ARTIST -> if (decoratedArtist.containsMatchIn(name)) null else CatalogIdentity(category, name, "")
        Category.ALBUM -> if (subtitle.isBlank()) null else CatalogIdentity(category, name, subtitle.searchName())
        else -> null // Playlists with the same title are independent.
    }
}

private fun Entry.albumSize(): Int {
    if (category != Category.ALBUM) return 0
    return runCatching {
        val metadata = JSONObject(raw)
        metadata.optInt("size", metadata.optInt("trackCount", 0))
    }.getOrDefault(0)
}

private fun comparableSize(first: Int, second: Int): Boolean {
    val small = minOf(first, second)
    val large = maxOf(first, second)
    return when {
        small <= 0 -> true
        small == 1 -> large == 1
        else -> large - small <= 2 || small >= large * .7
    }
}

internal enum class CatalogAccess { Unavailable, Browse, Tracks }

// Match Details' artist tabs and MusicCatalog.detail's fallback members. An artist
// with just an albums tab can be opened, but playEntry cannot fetch any songs.
internal fun Entry.catalogAccess(source: Source?): CatalogAccess {
    if (source == null || source.id != sourceId || source.problem != null || source.matchOnly ||
        source.account.orEmpty() != accountId || source.installation != installation) return CatalogAccess.Unavailable
    val members = source.members
    val tracks = when (category) {
        Category.ARTIST -> "getArtistDetail" in members || "getArtistTracks" in members
        Category.ALBUM -> "getAlbumDetail" in members
        Category.PLAYLIST -> "getPlaylistDetail" in members || "getToplistPreview" in members ||
            ("getLikedSongs" in members && runCatching { JSONObject(raw).optBoolean("isLiked") }.getOrDefault(false))
        Category.SCENE -> "getSceneFeed" in members
        else -> false
    }
    return when {
        tracks -> CatalogAccess.Tracks
        category == Category.ARTIST && ("getArtistAlbums" in members || "getSimilarArtists" in members) -> CatalogAccess.Browse
        category == Category.SHELF && "getSectionItems" in members -> CatalogAccess.Browse
        else -> CatalogAccess.Unavailable
    }
}

internal fun searchCatalog(
    pages: List<List<List<Entry>>>, sources: Map<String, Source> = emptyMap(), job: Job? = null,
): SearchCatalog {
    val hits = mixedShelves(pages, job)
    if (pages.size < 2 || hits.all { it.category == Category.PLAYLIST }) return SearchCatalog(hits, emptyMap())
    // If a platform lists multiple namesakes, don't guess which one represents another platform.
    val buckets = hits.groupBy { job?.ensureActive(); it.identity() }
    val replacements = mutableMapOf<Entry, Entry>()
    val versions = mutableMapOf<Entry, List<Entry>>()
    for ((identity, group) in buckets) {
        job?.ensureActive()
        if (identity == null || group.size < 2 || group.distinctBy { it.sourceId }.size != group.size) continue
        val sizes = group.map { it.albumSize() }.filter { it > 0 }
        if (sizes.isNotEmpty() && !comparableSize(sizes.min(), sizes.max())) continue
        val shown = group.maxWith(compareBy<Entry> {
            it.catalogAccess(sources[it.sourceId]) != CatalogAccess.Unavailable
        }.thenBy { !it.cover.isNullOrBlank() })
        versions[shown] = listOf(shown) + group.filterNot { it === shown }
        group.forEach { replacements[it] = shown }
    }
    if (replacements.isEmpty()) return SearchCatalog(hits, emptyMap())
    return SearchCatalog(hits.map { job?.ensureActive(); replacements[it] ?: it }.distinct(), versions)
}

internal data class SearchRequestKey(val source: Source, val keyword: String, val category: Category, val version: Int)

/** Keep the category cursor on drill-down without inheriting the parent's scroll position or selection. */
internal fun Route.searchSection(source: String, category: Category, index: Int): Route =
    allResults(source, index).also { next ->
        next.searchVersion = searchVersion
        cached.forEach { (key, result) ->
            if (key is SearchRequestKey && key.keyword == keyword && key.version == searchVersion &&
                key.category == category && (source.isBlank() || source == key.source.id)) next.cached[key] = result
        }
    }

internal fun Route.resetSearchResults() {
    searchVersion++
    cached.keys.removeAll { it is SearchRequestKey }
    scrolls.keys.removeAll { it is SearchPosition }
    selected.clear()
}

internal data class SearchPosition(val source: String, val category: Category?, val shelf: String = "")

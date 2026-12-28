// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.*
import coda.core.Download
import coda.core.Song
import kotlinx.coroutines.*

internal fun List<Song>.filtered(text: String, sort: Int): List<Song> =
    libraryRows(this, text, sort) { it }

internal fun List<Song>.match(text: String): List<Song> = filtered(text, 0)

internal fun filteredDownloads(downloads: List<Download>, filter: String, sort: Int): List<Download> =
    libraryRows(downloads, filter, sort) { it.song }

// Decorate once per match. Kotlin's stable sort keeps duplicate slots and equal keys in input order.
internal fun <T> libraryRows(
    rows: List<T>, text: String, sort: Int, job: Job? = null, song: (T) -> Song,
): List<T> {
    val terms = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
    val matches = if (terms.isEmpty()) rows else rows.filter {
        job?.ensureActive()
        val track = song(it)
        terms.all { term ->
            track.title.contains(term, true) || track.artist.contains(term, true) ||
                track.album.contains(term, true) || track.albumArtist?.contains(term, true) == true
        }
    }
    if (matches.size < 2) return matches
    return when (sort) {
        1, 2, 3 -> {
            val collator = java.text.Collator.getInstance(java.util.Locale.CHINA)
            val keyed = matches.mapTo(ArrayList(matches.size)) {
                job?.ensureActive()
                val track = song(it)
                val key = when (sort) {
                    1 -> track.title
                    2 -> track.artist
                    else -> track.album
                }
                key.takeUnless(String::isBlank)?.let { collator.getCollationKey(it.lowercase()) } to it
            }
            val compare = java.util.Comparator.nullsLast<java.text.CollationKey>(naturalOrder())
            keyed.sortWith { a, b ->
                job?.ensureActive()
                compare.compare(a.first, b.first)
            }
            keyed.map {
                job?.ensureActive()
                it.second
            }
        }
        4 -> matches.sortedWith { a, b ->
            job?.ensureActive()
            song(a).durationMs.compareTo(song(b).durationMs)
        }
        5 -> matches.asReversed()
        else -> matches
    }
}

@Composable
internal fun <T> Route.rememberLibraryRows(
    rows: List<T>, query: String = filter, order: Int = sort, song: (T) -> Song,
): List<T>? {
    val text = query.trim()
    if (text.isEmpty() && order == 0) return rows
    if (text.isEmpty() && order == 5) {
        return remember(rows, text, order) { libraryRows(rows, text, order, song = song) }
    }
    return rememberLibraryContent(rows.size, this, rows, text, order) { job ->
        libraryRows(rows, text, order, job, song)
    }
}

// A separate state per request prevents even a late A -> B -> A result from
// replacing current rows. Callers pass snapshots, never read Compose state on a worker.
@Composable
internal fun <T : Any> rememberLibraryContent(
    count: Int, vararg inputs: Any?, build: (Job?) -> T,
): T? {
    if (count < 1024) return remember(*inputs) { build(null) }
    val result = remember(*inputs) { mutableStateOf<T?>(null) }
    LaunchedEffect(result) {
        result.value = withContext(Dispatchers.Default) { build(coroutineContext.job) }
    }
    return result.value
}

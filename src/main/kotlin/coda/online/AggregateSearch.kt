// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda Android AggregateSearch.SearchGroups.
// The displayed representative never replaces the source-specific ids of other recordings.
package coda.online

import coda.core.Song
import coda.lyrics.LyricTitle
import coda.transfer.PreparedRecording
import coda.transfer.recordingScore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class RecordingGroup(val primary: Song, val versions: List<Song>)

// Title lookup is cheap. Parse the provider JSON, artist credits and album only
// for titles that actually occur on two platforms, once per candidate.
private class Hit(val track: Song, val order: Int, val rank: Int) {
    private var recording: PreparedRecording? = null
    fun prepared() = recording ?: PreparedRecording(track).also { recording = it }
}

private class Group(first: Hit) {
    val hits = arrayListOf(first)
    var weight = 1.0 / (10 + first.rank)

    fun accepts(hit: Hit) = hits.none { it.track.sourceId == hit.track.sourceId } &&
        hits.all { recordingScore(it.prepared(), hit.prepared()) != null }

    fun result(playable: Set<String>): RecordingGroup {
        if (hits.size == 1) {
            val only = hits.first().track
            return RecordingGroup(only, listOf(only))
        }
        hits.sortWith(compareBy<Hit> { it.order }.thenBy { it.rank })
        val lead = hits.firstOrNull { it.track.sourceId in playable } ?: hits.first()
        return RecordingGroup(lead.track, buildList(hits.size) {
            add(lead.track)
            for (hit in hits) if (hit !== lead) add(hit.track)
        })
    }
}

internal suspend fun groupRecordings(pages: List<List<Song>>, playable: Set<String>): List<RecordingGroup> {
    val context = currentCoroutineContext()
    val groups = mutableListOf<Group>()
    val byTitle = mutableMapOf<String, MutableList<Group>>()
    val unique = hashSetOf<String>()
    // Walk the already ranked pages in the same stable order as a rank/source
    // sort. A duplicate hit never needs a parsed recording or a second row.
    val providers = pages.indices.filter { pages[it].isNotEmpty() }
    val count = providers.maxOfOrNull { pages[it].size } ?: return emptyList()
    if (providers.size == 1) {
        return buildList(count) {
            for (song in pages[providers.single()]) {
                context.ensureActive()
                if (unique.add(song.key)) add(RecordingGroup(song, listOf(song)))
            }
        }
    }
    for (rank in 0 until count) {
        for (provider in providers) {
            context.ensureActive()
            val track = pages[provider].getOrNull(rank) ?: continue
            if (!unique.add(track.key)) continue
            val hit = Hit(track, provider, rank)
            val bucket = byTitle.getOrPut(LyricTitle.of(track.title).base) { mutableListOf() }
            // Never pick the first of two matching recordings. A title too
            // broad to check completely is also ambiguous.
            val compatible = if (bucket.size > 64) null else bucket.singleOrNull { it.accepts(hit) }
            if (compatible != null) {
                compatible.hits.add(hit)
                compatible.weight += 1.0 / (10 + rank)
            } else Group(hit).also {
                groups.add(it)
                if (bucket.size <= 64) bucket.add(it)
            }
        }
    }
    context.ensureActive()
    groups.sortByDescending { it.weight }
    return groups.map { context.ensureActive(); it.result(playable) }
}

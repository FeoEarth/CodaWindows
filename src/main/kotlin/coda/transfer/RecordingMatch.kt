// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid SearchIdentity.kt and transfer/RecordingMatch.kt.
package coda.transfer

import coda.core.Song
import coda.lyrics.*
import coda.library.publicRecording
import kotlin.math.abs

internal class PreparedRecording(val song: Song) {
    val title: LyricTitle = LyricTitle.of(song.title)
    // Matching uses names, artists, durations and ISRC. Do not retain another
    // serialized copy of the plugin payload in the recording index.
    val track: Track? = if (song.durationMs <= 0 || title.base.isBlank()) null
        else song.matchingRecording()?.let {
            val isrc = LyricMatching.validIsrc(it.isrc)
            if (isrc == it.isrc) it else it.copy(isrc = isrc)
        }
    val credits: List<Set<String>> = track?.credits().orEmpty()
    val albumKey: String = if (track != null) LyricTextIdentity.key(track.album) else ""
    val eligible: Boolean = credits.size in 1..64
}

private fun Track.credits() = LyricMatching.artists(this).mapNotNull { artist ->
    val forms = LyricMatching.artistForms(artist.name)
    if (artist.aliases.isEmpty() && forms.size == 1)
        forms.first().takeIf(String::isNotBlank)?.let { setOf(it) }
    else buildSet {
        for (alias in artist.aliases) LyricMatching.artistForms(alias).filterTo(this, String::isNotBlank)
        forms.filterTo(this, String::isNotBlank)
    }.takeIf { it.isNotEmpty() }
}

/** The lead must agree independently of guest credits. Each guest can match only once. */
private fun creditsMatch(left: List<Set<String>>, right: List<Set<String>>): Boolean {
    if (left.isEmpty() || left.size != right.size || left.size > 64 || left.first().none(right.first()::contains)) return false
    if (left.size == 1) return true
    val remaining = right.toMutableList()
    remaining.removeAt(0)
    for (person in left.drop(1)) {
        val index = remaining.indexOfFirst { other -> person.any(other::contains) }
        if (index < 0) return false
        remaining.removeAt(index)
    }
    return true
}

internal fun recordingScore(expected: PreparedRecording, hit: PreparedRecording): Double? {
    if (!expected.eligible || !hit.eligible || expected.track == null || hit.track == null) return null
    val l = expected.title
    val r = hit.title
    if (l.base != r.base || l.versions != r.versions || l.variantDetails != r.variantDetails ||
        l.annotations != r.annotations || abs(expected.track.duration - hit.track.duration) > (if ("live" in l.versions) 1000L else 3000L)) return null
    if (!creditsMatch(expected.credits, hit.credits)) return null
    val match = LyricMatching.automatic(expected.track, hit.track, instrumental = false) ?: return null
    if (expected.track.isrc != null && expected.track.isrc == hit.track.isrc) return 1.0
    if (match.confidence != LyricConfidence.Recording || expected.albumKey.isBlank() || expected.albumKey != hit.albumKey) return null
    return .9
}

/** Comparable confidence in 0..1. A tie must be shown to a listener, never resolved by search order. */
internal fun recordingScore(expected: Song, hit: Song): Double? {
    if (expected.durationMs <= 0 || hit.durationMs <= 0) return null
    return recordingScore(PreparedRecording(expected), PreparedRecording(hit))
}

internal data class Suggestion(val song: Song, val score: Double?) {
    val label get() = when (score) {
        1.0 -> "ISRC 一致"
        .9 -> "录音一致"
        else -> "请核对版本"
    }
}
internal fun rank(song: Song, hits: List<Song>): List<Suggestion> {
    val prepared = PreparedRecording(song)
    return hits.filter { it.publicRecording() }.distinctBy { it.id }
        .map { Suggestion(it, if (prepared.eligible) recordingScore(prepared, PreparedRecording(it)) else null) }
        .sortedWith(compareByDescending<Suggestion> { it.score }.thenBy { abs(it.song.durationMs - song.durationMs) })
        .take(6)
}

internal class RecordingIndex(songs: List<Song> = emptyList()) {
    private val ids = hashSetOf<String>()
    private val titles = mutableMapOf<String, MutableList<PreparedRecording>>()
    init { songs.forEach(::add) }
    fun add(song: Song) {
        ids.add(song.id)
        val entry = PreparedRecording(song)
        titles.getOrPut(entry.title.base) { mutableListOf() }.add(entry)
    }
    fun titled(song: Song): List<Song> = titles[LyricTitle.of(song.title).base]?.map { it.song }.orEmpty()
    fun rank(song: Song): List<Suggestion> {
        val prepared = PreparedRecording(song)
        val candidates = titles[prepared.title.base] ?: return emptyList()
        return candidates.asSequence().filter { it.song.publicRecording() }.distinctBy { it.song.id }
            .map { Suggestion(it.song, if (prepared.eligible) recordingScore(prepared, it) else null) }
            .sortedWith(compareByDescending<Suggestion> { it.score }.thenBy { abs(it.song.durationMs - song.durationMs) })
            .take(6).toList()
    }
    operator fun contains(song: Song): Boolean {
        if (song.id in ids) return true
        val prepared = PreparedRecording(song)
        val candidates = titles[prepared.title.base] ?: return false
        return candidates.any { recordingScore(it, prepared) != null }
    }
}

internal fun matchedRecording(song: Song, hits: List<Song>): Song? {
    val ranked = rank(song,hits)
    val first = ranked.firstOrNull()?.takeIf { it.score != null } ?: return null
    return first.song.takeUnless { ranked.getOrNull(1)?.score == first.score }
}

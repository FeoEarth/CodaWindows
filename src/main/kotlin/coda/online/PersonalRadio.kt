// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 PlaybackQueuePlan.PersonalFMRefill, with Windows account and permission checks.
package coda.online

import coda.core.Song
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal suspend fun personalRadioBatch(
    tail: Song,
    recent: Set<String>,
    identity: () -> Triple<String, Long, String>,
    retryDelayMs: Long = 1000L,
    fetch: suspend () -> List<Song>,
): List<Song> {
    val version = identity()
    if (tail.installation != version.first || tail.accountId != version.third) return emptyList()
    repeat(3) { attempt ->
        if (attempt > 0) delay(retryDelayMs)
        currentCoroutineContext().ensureActive()
        if (identity() != version) return emptyList()
        val page = try {
            fetch()
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (attempt == 2 || !failure.transientLookupFailure()) throw failure
            return@repeat
        }
        currentCoroutineContext().ensureActive()
        if (identity() != version) return emptyList()
        val seen = recent.toMutableSet()
        val fresh = page.asSequence().filter { song ->
            song.sourceId == tail.sourceId && song.accountId == tail.accountId &&
                song.installation == tail.installation && seen.add(song.key)
        }.take(30).toList()
        if (fresh.isNotEmpty()) return fresh
    }
    return emptyList()
}

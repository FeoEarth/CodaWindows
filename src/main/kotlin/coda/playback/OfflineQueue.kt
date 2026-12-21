// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 OfflineQueueSelector, adapted to stable Windows queue slots.
package coda.playback

import coda.core.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

internal class OfflineSuccessor(val item: QueueItem, val skipped: Int)

// Traverse the actual order once. Play Next and shuffle are already reflected
// in it. Do not filter or reorder the user's queue to make an offline copy.
internal suspend fun Playback.nextStored(
    selections: Map<String, Selection>, failed: Set<String>, available: (Song, Selection) -> Boolean,
): OfflineSuccessor? {
    val start = queue.slotOf(currentId)
    if (start < 0) return null
    val count = if (radioSource == null && repeat == Repeat.ALL) queue.size else queue.lastIndex - start
    val context = currentCoroutineContext()
    return runInterruptible {
        for (step in 1..count) {
            context.ensureActive()
            val item = queue[(start + step) % queue.size]
            if (item.id in failed) continue
            val choice = if (item.id == currentId) selection else selections[item.id] ?: Selection()
            if (available(item.song,choice)) return@runInterruptible OfflineSuccessor(item,step - 1)
        }
        null
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.QueueItem
import coda.core.Repeat
import coda.core.Selection
import coda.core.Song
import coda.core.slotOf

internal const val NORMAL_LEAD_SECONDS = 12
internal enum class PreloadStep { Wait, Warm, Decode }

// An empty plugin JVM is optional. Give startup, seeks and late refills
// time to settle. Never delay a real stream request waiting for this gate.
internal class WorkerWarmup {
    @Volatile private var readySince: Long? = null

    fun reset() { readySince = null }

    fun sample(now: Long, padding: Int, target: Int, rate: Int, stressed: Boolean) {
        // Allow one partial write quantum, including on small exclusive devices.
        if (stressed || padding <= 0 || target - padding >= rate / 100 || padding * 2L < target) {
            if (readySince != null) reset()
        } else if (readySince == null) readySince = now
    }

    fun ready(now: Long) = readySince?.let { now - it >= 250_000_000L } == true
}

/** Prepare a local bridge only. Resolving a stream still needs a fresh permission check. */
internal interface SourceWarmup {
    fun prepareWorker(song: Song, selection: Selection)
}

internal fun Playback.nextItem(from: String?, automatic: Boolean): QueueItem? {
    val index = queue.slotOf(from)
    if (index < 0) return null
    if (radioSource != null) return queue.getOrNull(index + 1)
    if (automatic && repeat == Repeat.ONE) return queue[index]
    return queue.getOrNull(index + 1) ?: queue.firstOrNull()?.takeIf { repeat == Repeat.ALL }
}

internal fun Playback.activeMix(options: MixOptions) =
    options.takeIf { autoMix && repeat != Repeat.ONE && radioSource == null }

// Leave headroom for decoder rounding, device padding and clock drift. A
// transition may start long before the end, so never shorten the AutoMix lead.
internal fun timerAllowsPreload(remainingMs: Long, mix: MixOptions?, until: Long?, now: Long): Boolean =
    until == null || mix != null || remainingMs <= until - now + 2_000

// A hint for idle retirement only. Reading the immutable queue cannot start a
// worker, resolve a URL, grant a permission or do I/O on the output thread.
internal fun Playback.upcomingSource(options: MixOptions, ready: Boolean, now: Long, direct: Boolean = false): String? {
    if (!playing || ready || sleepAtEnd || durationMs <= 0 || mixPercent != null) return null
    val mix = if (direct) null else activeMix(options)
    val remaining = durationMs - positionMs
    if (remaining > ((mix?.lead ?: NORMAL_LEAD_SECONDS) + 10) * 1000L ||
        !timerAllowsPreload(remaining, mix, sleepUntilMs, now)) return null
    val next = nextItem(currentId, true) ?: return null
    if (next.song.sourceId == "local") return null
    if (next.id == currentId && selection.provider.isNotBlank()) return selection.provider.takeUnless { it == "local" }
    // LX does not allow speculative resolution. Reuse a recently active
    // provider only when an actual handoff to the same platform is near.
    if (remaining <= 10_000 && resolvedProvider.startsWith("lx:") && next.song.sourceId == song?.sourceId)
        return resolvedProvider
    return next.song.sourceId
}

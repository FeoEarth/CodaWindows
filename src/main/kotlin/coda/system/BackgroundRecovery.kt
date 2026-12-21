// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import coda.core.Playback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

private const val SECOND = 1_000_000_000L

/** One minimize. Only the IO monitor advances the timers. The audio thread
 * can interrupt any stage, including the last sample before reapplying a cap. */
internal class BackgroundRecovery {
    // Identity matters: a second warning of the same severity is a new event.
    private class Hold(val empty: Boolean)
    private val hold = MutableStateFlow<Hold?>(null)
    val allowed get() = hold.value == null
    val changes = hold.map { it == null }.distinctUntilChanged()

    private var observed: Hold? = null
    private var stableSince: Long? = null
    private var playing = false
    private var lastSample = 0L
    private var resumedAt: Long? = null
    private var backoff = 1
    private var stepAt = 0L
    @Volatile var steps = 0
        private set

    fun warn(empty: Boolean) {
        hold.update { Hold(empty || it?.empty == true) }
        ChildProcesses.signalChange()
    }

    fun suspendForPaging() {
        hold.compareAndSet(null, Hold(false))
    }

    // While recovering, require continuous device progress or a real pause.
    // A failed device open is neither. A sleep or stalled monitor starts over.
    fun sample(now: Long, state: Playback, advancingSince: Long?, paging: Boolean) {
        val event = hold.value
        val gap = now - lastSample
        lastSample = now
        val ready = !paging && !state.loading && !state.switching &&
            (if (state.playing) advancingSince != null else state.error == null)
        if (resumedAt?.let { now - it >= 120 * SECOND } == true) {
            backoff = 1
            resumedAt = null
        }
        if (event == null) {
            if (steps > 0) {
                if (!ready || gap > 3 * SECOND) stepAt = now
                if (now - stepAt >= 5 * SECOND) {
                    steps--
                    stepAt = now
                }
            }
            return
        }

        if (event !== observed) {
            // Back off once per failed retry, not once per pump in a burst.
            if (resumedAt != null) backoff = minOf(4, backoff * 2)
            resumedAt = null
            observed = event
            stableSince = null
        }
        if (!ready) {
            stableSince = null
            return
        }
        if (playing != state.playing || gap > 3 * SECOND) stableSince = null
        playing = state.playing
        val since = stableSince ?: now.also { stableSince = it }
        val required = when {
            !playing -> 7
            event.empty -> 60 * backoff
            else -> 30 * backoff
        }
        if (now - since < required * SECOND) return
        if (playing && advancingSince != null && now - advancingSince < required * SECOND) return
        steps = 4
        stepAt = now
        if (hold.compareAndSet(event, null)) {
            resumedAt = now
            observed = null
        }
    }
}

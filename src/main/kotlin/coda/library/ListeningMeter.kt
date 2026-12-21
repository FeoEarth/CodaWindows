// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda v0.1.7 PlaybackListeningAccumulator and FeoEarth/CodaAndroid ListeningMeter.
package coda.library

import coda.core.Playback

/** Progress comes from the deck. Elapsed monotonic time caps delayed ticks and excludes seeks. */
internal class ListeningMeter {
    @Volatile private var event: ListeningEvent? = null
    val hasPending: Boolean get() = event != null
    private var slot: String? = null
    private var checkpoint = 0L
    private var position = 0L
    private var prior = 0L
    private var running = false

    private fun ready(force: Boolean): ListeningEvent? {
        val row = event ?: return null
        if (row.heardMs < ListeningEvent.MINIMUM_MS || row.heardMs == checkpoint) return null
        if (!force && checkpoint != 0L && row.heardMs - checkpoint < 15000) return null
        checkpoint = row.heardMs
        return row
    }

    fun sample(state: Playback?, elapsed: Long, wall: Long): ListeningEvent? {
        val track = state?.song
        val next = state?.positionMs ?: 0
        val advancing = state != null && state.playing && !state.loading && state.volume > 0f
        val length = event?.durationMs ?: 0L
        val repeated = length > 0 && position >= length - 1500 && next < 1200 && position - next > 2000
        var finished: ListeningEvent? = null
        if (slot != state?.currentId || repeated || track?.key != event?.track?.key) {
            finished = ready(true)
            event = null
            running = false
            checkpoint = 0
            slot = state?.currentId
        }
        if (event == null && advancing && track != null) {
            event = ListeningEvent(uuid(), track, wall, 0L, track.durationMs.takeIf { it > 0 } ?: state.durationMs)
        }
        val delta = next - position
        val dt = elapsed - prior
        if (running && dt > 0 && delta in 1..(dt * 1.25 + 500).toLong()) {
            event = event?.let { it.copy(heardMs = it.heardMs + minOf(dt, delta)) }
        }
        prior = elapsed
        position = next
        running = advancing
        return finished ?: ready(!advancing)
    }
}

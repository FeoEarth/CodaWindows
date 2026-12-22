// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.samePlaybackLayout
import coda.core.Player
import coda.core.Song
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A single producer fans out playhead ticks only to time-sensitive consumers. */
internal class PlaybackUpdates(initial: Playback) {
    private val live = MutableStateFlow(initial)
    private val content = MutableStateFlow(initial)
    val state = live.asStateFlow()
    val contentChanges = content.asStateFlow()

    fun publish(next: Playback) {
        live.value = next
        if (!samePlaybackLayout(content.value, next)) content.value = next
    }
}

/** Queue UI actions target the exact snapshot that supplied the row or confirmation. */
sealed interface QueueEdit {
    class Move(val id: String, val to: Int) : QueueEdit
    class Remove(val id: String) : QueueEdit
    // Only an explicit current-item action can remove the audible slot.
    data object RemoveCurrent : QueueEdit
    class Select(val id: String) : QueueEdit
    data object Clear : QueueEdit
}

/** Desktop playback capabilities used by views, without access to the audio engine. */
interface PlaybackControls : Player {
    val mixOptions: StateFlow<MixOptions>
    /** Transient transport feedback. Never attach a skipped slot's error to its successor. */
    val notices: Flow<String>

    fun editQueue(displayed: Playback, edit: QueueEdit)

    /** A released scrub or lyric click belongs to the displayed queue entry. */
    fun seekFor(itemId: String, positionMs: Long)

    fun configure(options: MixOptions)

    val endpoint: StateFlow<String?>

    fun chooseEndpoint(id: String?)

    /** Monotonic output pressure counter. UI effects can back off without waking the audio thread. */
    val outputWarnings: Long get() = 0L

    val audioRoute: StateFlow<AudioRoute>

    fun chooseOutputMode(mode: OutputMode)

    /** Briefly reserve output headroom before a costly window transition. */
    fun prepareForWindowChange(firstPlayer: Boolean = false)

    /** The first audible update can bring up the now-playing UI before the player page opens. */
    fun prepareForFirstPlayback()

    fun openSpectrum(): SpectrumReader

    fun radio(
        songs: List<Song>,
        index: Int,
    )

    fun advanceRadio(expected: String)

    fun endRadio()

    fun appendScene(
        tail: String,
        songs: List<Song>,
    )
}

/** Keep a reader open only while visible. Closing the last reader discards old frames. */
interface SpectrumReader : AutoCloseable {
    interface Peaks {
        val bass: Float
        val melody: Float
    }

    /** Private snapshot of the bands for the audible queue slot. */
    fun levels(
        now: Long,
        id: String?,
    ): FloatArray?

    /** Fill a caller-owned array without per-frame allocations when supported. */
    fun levelsInto(
        now: Long,
        id: String?,
        out: FloatArray,
    ): Boolean {
        val values = levels(now, id) ?: return false
        values.copyInto(out, endIndex = minOf(values.size, out.size))
        return true
    }

    /** Consumed only by the artwork animation, never by the level meter. */
    fun takePeaks(
        now: Long,
        id: String?,
    ): Peaks?
}

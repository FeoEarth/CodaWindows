// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.Selection

/**
 * The output thread drains a block about every 10 ms, while the UI and the queue
 * file observe playback about every 33 ms. Remember the latest drained block in
 * place and build one [Playback] when a reader actually needs it.
 */
internal class AudibleClock {
    private var pending = false
    private var itemId: String? = null
    private var selection = Selection()
    private var durationMs = 0L
    private var decodedDurationMs = 0L
    private var provider = ""
    private var quality = ""
    private var pin = ""
    private var preview = false
    private var positionMs = 0L
    private var format = ""
    private var mixPercent: Int? = null
    private var mixTarget: String? = null

    fun offer(block: Rendered) {
        val deck = block.deck
        val source = deck.source
        offer(deck.item.id, deck.selection, deck.durationMs, deck.input?.durationMs ?: 0,
            source?.provider.orEmpty(), deck.actualQuality, source?.pin.orEmpty(), source?.preview == true,
            block.position, deck.format, block.mixPercent, block.target)
    }

    fun offer(
        itemId: String, selection: Selection, durationMs: Long, decodedDurationMs: Long,
        provider: String, quality: String, pin: String, preview: Boolean, positionMs: Long,
        format: String, mixPercent: Int?, mixTarget: String?,
    ) {
        pending = true
        this.itemId = itemId
        this.selection = selection
        this.durationMs = durationMs
        this.decodedDurationMs = decodedDurationMs
        this.provider = provider
        this.quality = quality
        this.pin = pin
        this.preview = preview
        this.positionMs = positionMs
        this.format = format
        this.mixPercent = mixPercent
        this.mixTarget = mixTarget
    }

    fun clear() { pending = false }

    /** Apply a drained block even when it names the next queue item. */
    fun apply(current: Playback): Playback = if (pending) write(current) else current

    /**
     * Fold a position sample into the song it belongs to. A sample left behind by the
     * previous item must not overwrite a playback state that already names the next one.
     */
    fun take(current: Playback): Playback {
        if (!pending) return current
        if (current.currentId != null && itemId != current.currentId) {
            pending = false
            return current
        }
        return write(current)
    }

    private fun write(current: Playback): Playback {
        pending = false
        // A repeated position can still carry a quality change or the start
        // of a mix. Compare only the fields this sample would replace.
        if (current.positionMs == positionMs && current.currentId == itemId &&
            current.durationMs == durationMs && current.decodedDurationMs == decodedDurationMs &&
            current.selection == selection && current.resolvedProvider == provider &&
            current.resolvedQuality == quality && current.resolvedPin == pin && current.preview == preview &&
            current.format == format && current.mixPercent == mixPercent && current.mixTarget == mixTarget) return current
        return current.copy(currentId = itemId, selection = selection, durationMs = durationMs,
            decodedDurationMs = decodedDurationMs, resolvedProvider = provider, resolvedQuality = quality,
            resolvedPin = pin, preview = preview, positionMs = positionMs, format = format,
            mixPercent = mixPercent, mixTarget = mixTarget)
    }
}

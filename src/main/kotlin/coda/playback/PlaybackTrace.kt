// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.Diagnostics
import coda.elapsedSince

/** One decoder occurrence. The slot is for in-memory matching only, never for the log. */
internal class PlaybackTrace(
    private val log: Diagnostics, val slot: String, private val ahead: Boolean, switching: Boolean,
) {
    val operation = log.nextOperation()
    private val started = System.nanoTime()
    private var waiting: Long? = null
    private var interrupted = ahead || switching
    var audible = false
        private set
    @Volatile var speculative = ahead || switching

    init {
        val name = when {
            ahead -> "playback.preload.request"
            switching -> "playback.switch.request"
            else -> "playback.request"
        }
        log.record(name, operation = operation, span = operation, debug = ahead)
    }

    fun event(name: String, failure: Throwable? = null, elapsed: Long? = null, debug: Boolean = false) {
        log.record(name, failure, elapsed, operation = operation, span = log.nextOperation(),
            parent = operation, debug = debug)
    }

    fun decoded() {
        if (log.detailed) event("playback.decoder.ready", elapsed = elapsedSince(started), debug = true)
    }

    // The output owner calls this only after a complete block has left the sink.
    fun firstAudio() {
        audible = true
        speculative = false
        event(if (ahead) "playback.handoff" else "playback.first.audio",
            elapsed = if (interrupted) null else elapsedSince(started))
    }

    fun pause() {
        interrupted = true
        waiting = null
        event("playback.pause", debug = true)
    }

    fun buffering(empty: Boolean) {
        if (!audible) return
        if (empty) {
            waiting = System.nanoTime()
            event("playback.buffer.wait", debug = true)
        } else {
            val start = waiting ?: return
            waiting = null
            event("playback.buffer.recovered", elapsed = elapsedSince(start))
        }
    }

    fun cancel() {
        if (!audible) event("playback.request.cancelled", elapsed = elapsedSince(started), debug = ahead)
    }
}

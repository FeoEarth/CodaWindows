// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import kotlinx.coroutines.*
import java.awt.EventQueue

// Called by the single monitor coroutine. Sample shorter hitches without
// increasing the polling rate or logging every slow frame on a busy machine.
internal class UiDelayReporter(private val log: Diagnostics) {
    private var lastBrief: Long? = null

    fun completed(startNanos: Long, waited: Long, elapsed: Long, stalled: Boolean) {
        when {
            stalled -> log.record("performance.ui.recovered", elapsedMs = elapsed)
            waited >= 5_000 -> return // Probably suspended, not an isolated UI delay.
            elapsed >= 1_000 -> log.record("performance.ui.slow", elapsedMs = elapsed)
            elapsed >= 100 && lastBrief?.let { startNanos - it < 30_000_000_000L } != true -> {
                lastBrief = startNanos
                log.record("performance.ui.brief.slow", elapsedMs = elapsed)
            }
        }
    }
}

/** Observe dispatch latency only. Keep one event outstanding even when a window stops responding. */
internal suspend fun Diagnostics.monitorUi() {
    delay(5_000)
    val reporter = UiDelayReporter(this)
    var peak = 0L
    var samples = 0
    while (currentCoroutineContext().isActive) {
        if (!observing) {
            samples = 0
            peak = 0
            delay(2_000)
            continue
        }
        val debug = detailed
        val ack = CompletableDeferred<Long>()
        val start = System.nanoTime()
        EventQueue.invokeLater { ack.complete(elapsedSince(start)) }
        if (debug) {
            delay(500)
            if (!ack.isCompleted) delay(1_500)
        } else delay(2_000)
        val waited = elapsedSince(start)
        // A late probe itself can mean sleep or a suspended process.
        val stalled = !ack.isCompleted && waited < 5_000
        if (stalled) record("performance.ui.slow", elapsedMs = waited)
        val elapsed = ack.await()
        reporter.completed(start, waited, elapsed, stalled)
        if (!debug || !detailed || waited >= 5_000) {
            samples = 0
            peak = 0
        } else {
            peak = maxOf(peak, elapsed)
            if (++samples == 30) {
                record("performance.ui.peak", elapsedMs = peak, count = samples, debug = true)
                samples = 0
                peak = 0
            }
        }
    }
}

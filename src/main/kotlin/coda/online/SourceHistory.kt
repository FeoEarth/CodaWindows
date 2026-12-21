// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.diagnosticReason
import coda.plugins.PluginFailure
import kotlin.time.Duration.Companion.minutes

// Only retry transient read failures, never a denial or an HTTP response.
internal fun Exception.transientLookupFailure(): Boolean = when (this) {
    is PluginFailure -> responseStatus == null && code in setOf("network", "timeout", "runtime_lost")
    is java.net.SocketException, is java.net.SocketTimeoutException, is java.net.UnknownHostException -> true
    else -> false
}

/** Session-only, keyed by catalog and provider. Never keep song IDs, URLs or exceptions. */
internal class SourceHistory(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val capacity: Int = 128,
) {
    private data class Key(val catalog: String, val provider: String)
    internal data class Score(val reliability: Double = .5, val latencyMs: Long? = null, val failures: Int = 0) {
        val unreliable get() = failures >= 2
    }
    private data class Sample(val at: Long, val score: Score)
    private val samples = LinkedHashMap<Key, Sample>()
    private var generation = 0L

    // Use a stable snapshot while sorting. Late completions cannot repopulate
    // history after logout, a script change or a permission revocation.
    inner class Round internal constructor(private val catalog: String, private val epoch: Long) {
        fun scores(providers: Collection<String>): Map<String, Score> = synchronized(this@SourceHistory) {
            if (epoch != generation || samples.isEmpty()) return@synchronized emptyMap()
            val now = clock()
            buildMap {
                for (id in providers) recent(Key(catalog, id), now)?.let { put(id, it) }
            }
        }

        fun success(id: String, latencyMs: Long) = record(id, latencyMs.coerceAtLeast(1))

        fun failure(id: String, error: Exception? = null) {
            // Permissions, unavailable recordings, account problems and cancelled
            // races tell us nothing about this provider's health on the next song.
            if (error == null || error.diagnosticReason() in serviceErrors) record(id, null)
        }

        private fun record(id: String, elapsed: Long?) = synchronized(this@SourceHistory) {
            if (epoch != generation) return@synchronized
            val now = clock()
            val key = Key(catalog, id)
            val old = recent(key, now) ?: Score()
            val success = elapsed != null
            val latency = when {
                elapsed == null -> old.latencyMs
                old.latencyMs == null -> elapsed
                else -> old.latencyMs + (elapsed - old.latencyMs) / 4
            }
            // Exponential smoothing gives recent outcomes more weight without
            // storing a growing sample window or permanently excluding a provider.
            val rate = old.reliability * .75 + if (success) .25 else 0.0
            samples.remove(key)
            samples[key] = Sample(now, Score(rate, latency, if (success) 0 else old.failures + 1))
            if (samples.size > capacity) samples.remove(samples.keys.first())
        }
    }

    @Synchronized fun begin(catalog: String) = Round(catalog, generation)
    @Synchronized fun clear() {
        generation++
        samples.clear()
    }

    private fun recent(key: Key, now: Long) = samples[key]?.takeIf { now - it.at < retentionMs }?.score

    private companion object {
        val retentionMs = 10.minutes.inWholeMilliseconds
        val serviceErrors = setOf("network", "connection", "dns", "timeout", "tls", "runtime-lost",
            "service-unavailable", "rate-limited", "incomplete", "io")
    }
}

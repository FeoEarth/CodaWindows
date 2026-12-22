// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid PlaybackRouting.kt.
// Compare from the first answer, bounded independently by the no-result deadline.
package coda.online

import coda.accessHelp
import coda.core.AccessIssue
import coda.diagnosticReason
import coda.plugins.PluginFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val PLAYBACK_DEADLINE_MS = 26_000L

// Only promote a permission failure that the host has attributed to an
// actual provider. Never use a script's message or treat a paywall as a grant.
internal fun Exception?.routedAccessBlock(): Boolean {
    if (this !is PluginFailure || failedProvider == null) return false
    val help = accessHelp(failedProvider) ?: return false
    return help.issue != AccessIssue.Membership
}

internal data class RankedAudio<I, T>(
    val choice: Pair<I, T>?, val failures: Map<I, String>, val causes: Map<I, Exception> = emptyMap(),
    val deadlineReached: Boolean = false,
) {
    // A fast negative from the first provider says nothing about the sources
    // that ran out of time. Don't count unstarted providers as failed either.
    fun failure(first: I, retryFailure: Exception? = null): Exception {
        causes.values.firstOrNull { it.diagnosticReason() == "timeout" }?.let { return it }
        if (deadlineReached) return java.net.SocketTimeoutException("音源响应超时")
        val primary = retryFailure ?: causes[first]
        if (primary == null || primary is PluginFailure && primary.tierUnavailable()) {
            causes.values.firstOrNull { it.routedAccessBlock() }?.let { return it }
        }
        return primary ?: java.io.IOException("未找到可以播放的音频")
    }
}

/**
 * Favor priority when it is ready in time. The caller can proceed without
 * waiting for a losing socket to finish unwinding its own bounded timeout.
 */
internal suspend fun <I, T : Any> racePlayback(
    options: List<I>, windowMs: Long, deadlineMs: Long,
    reason: (Exception) -> String = { it.localizedMessage ?: "无法播放" },
    fetch: suspend (I) -> T,
): RankedAudio<I, T> = racePlaybackInternal(options, windowMs, deadlineMs, reason, null, null, false, false, fetch)

internal suspend fun <I, T : Any> racePlaybackBest(
    options: List<I>, windowMs: Long, deadlineMs: Long,
    reason: (Exception) -> String = { it.localizedMessage ?: "无法播放" },
    comparator: Comparator<T>,
    acceptable: ((T) -> Boolean)? = null,
    settleOnFirstAcceptable: Boolean = false,
    settleBestAvailableAtWindow: Boolean = false,
    fetch: suspend (I) -> T,
): RankedAudio<I, T> = racePlaybackInternal(
    options, windowMs, deadlineMs, reason, comparator, acceptable,
    settleOnFirstAcceptable, settleBestAvailableAtWindow, fetch,
)

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun <I, T : Any> racePlaybackInternal(
    options: List<I>, windowMs: Long, deadlineMs: Long,
    reason: (Exception) -> String,
    comparator: Comparator<T>?,
    acceptable: ((T) -> Boolean)?,
    settleOnFirstAcceptable: Boolean,
    settleBestAvailableAtWindow: Boolean,
    fetch: suspend (I) -> T,
    staggerMs: ((I) -> Long?)? = null,
    mayOverlap: (I,I) -> Boolean = { _,_ -> true },
    preview: (T) -> Boolean = { false },
): RankedAudio<I, T> {
    if (options.isEmpty()) return RankedAudio(null, emptyMap())
    data class Result<T>(val rank: Int, val value: T?, val error: String?, val cause: Exception? = null)
    val context = currentCoroutineContext()
    val parent = context[Job]
    val childrenJob = SupervisorJob()
    val detach = parent?.invokeOnCompletion { childrenJob.cancel() }
    val children = CoroutineScope(context.minusKey(Job) + childrenJob)
    val events = Channel<Result<T>>(if (staggerMs == null) options.size else 2)
    val failures = linkedMapOf<I, String>()
    val causes = linkedMapOf<I, Exception>()
    val results = mutableMapOf<Int, T>()
    val pending = mutableSetOf<Int>()
    var cursor = 0
    var nextAt = Long.MIN_VALUE
    val start = System.nanoTime()
    var grace = Long.MAX_VALUE
    val deadline = start + TimeUnit.MILLISECONDS.toNanos(deadlineMs)
    fun startCandidate() {
        context.ensureActive()
        val rank = cursor++
        val option = options[rank]
        pending += rank
        if (staggerMs != null) {
            nextAt = staggerMs(option)?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) } ?: Long.MAX_VALUE
        }
        children.launch {
            val result: Result<T> = try {
                Result(rank, fetch(option), null)
            } catch (error: Throwable) {
                // A loser interrupted after settlement cannot change the outcome. An
                // individual candidate's own timeout must still wake the waiting parent.
                if (!isActive) return@launch
                val reported = if (error is Exception) error else Exception(error)
                Result(rank, null, reason(reported), reported)
            }
            events.trySend(result)
        }
    }
    try {
        if (staggerMs == null) repeat(options.size) { startCandidate() } else startCandidate()
        fun record(event: Result<T>) {
            pending.remove(event.rank)
            if (event.rank == cursor - 1) nextAt = Long.MIN_VALUE
            if (event.value != null) {
                // Distinguish time spent obtaining playable audio from time comparing its quality.
                if (grace == Long.MAX_VALUE && !preview(event.value))
                    grace = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(windowMs)
                results[event.rank] = event.value
            } else {
                failures[options[event.rank]] = requireNotNull(event.error)
                event.cause?.let { causes[options[event.rank]] = it }
            }
        }
        // Collect events that have already arrived without waiting for unfinished
        // candidates: a completed failure (e.g. a preview rejection) must stay in
        // the result even when an acceptable winner settles the race first.
        // Cancelled candidates send no event, so they are never recorded as faults.
        fun drainArrived() {
            while (true) record(events.tryReceive().getOrNull() ?: return)
        }
        while (pending.isNotEmpty() || cursor < options.size) {
            val now = System.nanoTime()
            val rank = results.keys.minOrNull()
            val hasAcceptable = acceptable?.let { predicate -> results.values.any(predicate) } == true
            val canSettleAtGrace = comparator == null || acceptable == null || hasAcceptable
            if (rank != null && (settleOnFirstAcceptable && hasAcceptable ||
                    now >= grace && (settleBestAvailableAtWindow || canSettleAtGrace) ||
                    comparator == null && pending.none { it < rank })) {
                drainArrived()
                break
            }
            if (now >= deadline) {
                drainArrived()
                break
            }
            // If the newer request finishes first, the older one still owns
            // its slot. Recheck it before advancing to another kind of source.
            val launchAt = if (cursor < options.size && pending.size < 2 &&
                pending.all { mayOverlap(options[it],options[cursor]) }) nextAt else Long.MAX_VALUE
            if (now >= launchAt) {
                val arrived = events.tryReceive().getOrNull()
                if (arrived != null) record(arrived) else startCandidate()
                continue
            }
            val wake = minOf(if (now < grace && rank != null) grace else deadline, deadline, launchAt)
            // Select atomically so the stagger timer cannot consume and drop
            // a result arriving at the same instant.
            val next = select<Result<T>?> {
                events.onReceive { it }
                onTimeout(TimeUnit.NANOSECONDS.toMillis(wake - now).coerceAtLeast(1)) { null }
            } ?: continue
            record(next)
        }
        // Linked insertion order is completion order. Draining diagnostics must not let a
        // later answer (or account display order) displace the first one to reach the goal.
        val firstTarget = if (settleOnFirstAcceptable && acceptable != null)
            results.entries.firstOrNull { acceptable(it.value) }?.key else null
        val winnerRank = firstTarget ?: if (comparator == null) results.keys.minOrNull()
            else results.entries.minWithOrNull { first, second -> comparator.compare(first.value, second.value) }?.key
        val winner = winnerRank?.let { options[it] to results.getValue(it) }
        if (winner == null) pending.forEach {
            failures[options[it]] = "查找超时"
            causes[options[it]] = java.net.SocketTimeoutException("音源响应超时")
        }
        return RankedAudio(winner, failures, causes, winner == null && (pending.isNotEmpty() || cursor < options.size))
    } finally {
        events.close()
        childrenJob.cancel()
        detach?.dispose()
    }
}

/**
 * Start in preference order and wake the next candidate on failure. Only
 * explicitly eligible LX scripts can overlap another custom source.
 * Only a non-preview response meeting the target ends discovery early.
 * No provider is excluded by its index. The enclosing race owns the global deadline.
 */
internal suspend fun orderedAudio(
    ids: List<String>, custom: Set<String>, windowMs: Long, target: Int, fallbackMs: Long = 650,
    candidateMs: Long = PLAYBACK_DEADLINE_MS / 4,
    spatial: Boolean = false, slow: Set<String> = emptySet(),
    concurrentLx: Set<String> = emptySet(), lxStaggerMs: Long = 1_500L,
    fetch: suspend (String) -> coda.core.Stream,
): RankedAudio<String,coda.core.Stream> {
    require(ids.distinct().size == ids.size)
    require(custom.containsAll(concurrentLx))
    // Only the returned stream can satisfy this preference. A request for
    // Atmos is not proof of delivery, particularly for an LX URL.
    fun rank(stream: coda.core.Stream): Int =
        if (spatial && coda.core.qualityLevel(stream.quality) == "sky") Int.MAX_VALUE
        else coda.core.qualityRank(stream.quality)
    fun meets(stream: coda.core.Stream) = !stream.preview && rank(stream) >= target
    val started = AtomicInteger()
    return racePlaybackInternal(ids,windowMs,PLAYBACK_DEADLINE_MS,
        reason = { "无法播放" },
        comparator = compareBy<coda.core.Stream> { it.preview }.thenByDescending { rank(it) },
        acceptable = ::meets, settleOnFirstAcceptable = true, settleBestAvailableAtWindow = true,
        staggerMs = {
            when (it) {
                in concurrentLx -> lxStaggerMs
                in custom -> null
                in slow -> fallbackMs / 4
                else -> fallbackMs
            }
        },
        mayOverlap = { active,next -> active !in custom || active in concurrentLx && next in concurrentLx },
        preview = { it.preview },
        fetch = { id ->
            // A custom source may need catalog search, script resolution and
            // PCM verification. Give it three slices so a stalled first script
            // still leaves a slice for fallbacks. Never restart a slow request.
            if (started.incrementAndGet() == ids.size) fetch(id)
            else supervisorScope {
                val attempt = async { fetch(id) }
                val limit = if (id in custom) candidateMs * 3 else candidateMs
                withTimeoutOrNull(limit) { attempt.await() }
                    ?: if (started.get() == ids.size) attempt.await()
                    else throw java.net.SocketTimeoutException("音源响应超时")
            }
        })
}

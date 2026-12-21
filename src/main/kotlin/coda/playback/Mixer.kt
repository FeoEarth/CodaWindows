// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import kotlinx.coroutines.*
import kotlin.math.*

// Reuse a marker only after the endpoint drains it and the audible clock
// has copied the fields. through is the absolute endpoint frame number.
internal class Rendered(val deck: Deck) {
    var frames = 0
    var position = 0L
    var through = 0L
    var mixPercent: Int? = null
    var target: String? = null
    var samples: FloatArray? = null
}

private val soloFrame = MixFrame()

/** A generation owns all jobs it can observe. Cancelling it detaches even uncooperative resolvers. */
internal class Mixer(
    var primary: Deck,
    private val create: (QueueItem, Long, Stream?) -> Deck,
    private val scope: CoroutineScope,
    private val analysis: Lazy<Analysis>,
    private val report: (String, Throwable?) -> Unit,
) {
    private var standby: Deck? = null
    private var analysisJob: Deferred<MixPlan?>? = null
    private var planned = false
    private var attempted = false
    private var plan: MixPlan? = null
    private var elapsed = 0
    val mixing get() = elapsed > 0
    // Input diagnostics and the decoded PCM FIFO are populated independently.
    val standbyReady get() = !mixing && primary.input != null &&
        standby?.let { !it.failed && it.input != null && it.buffered } == true
    val next get() = standby?.item
    val nextProvider get() = standby?.source?.provider
    var status = ""
        private set
    private val limiter = if (primary.direct) null else Limiter()
    val pcm = FloatArray(if (primary.direct) 0 else QUANTUM * 2)

    fun cancel() {
        reset()
        primary.cancel()
    }

    fun reset() {
        standby?.cancel()
        standby = null
        analysisJob?.cancel()
        analysisJob = null
        attempted = false
        planned = false
        elapsed = 0
        plan = null
        status = ""
    }

    fun takeNext(item: QueueItem): Deck? {
        val d = standby ?: return null
        if (d.item != item || d.start != 0L || mixing || d.failed ||
            (d.source?.expiresAtMs ?: Long.MAX_VALUE) <= System.currentTimeMillis()) return null
        standby = null
        return d
    }

    private fun promote() {
        val next = requireNotNull(standby)
        standby = null
        primary.cancel()
        primary = next
        reset()
    }

    // A matching next track can share the device clock. If the source
    // format changes, drain completely before reopening at the new rate.
    fun writeDirect(sink: ExclusiveOutput, limit: Int): Rendered? {
        val next = standby
        if (primary.exhausted && !primary.failed && next != null && !next.failed &&
            next.ready && next.raw?.format == primary.raw?.format &&
            (next.source?.expiresAtMs ?: Long.MAX_VALUE) > System.currentTimeMillis()) promote()
        if (!primary.ready) return null
        val frames = checkNotNull(primary.raw).write(sink, limit)
        return if (frames > 0) primary.marker(frames) else null
    }

    fun preloadStep(options: MixOptions?, sleepUntil: Long?): PreloadStep {
        if (attempted) return PreloadStep.Wait
        val duration = primary.durationMs
        val remaining = duration - primary.position
        val lead = (options?.lead ?: NORMAL_LEAD_SECONDS) * 1000L
        if (duration <= 0 || remaining > lead + 2_000L) return PreloadStep.Wait
        if (sleepUntil != null && (primary.input?.durationMs ?: 0L) > 0L &&
            !timerAllowsPreload(remaining, options, sleepUntil, System.currentTimeMillis())) return PreloadStep.Wait
        // Leave a gap between launching the optional bridge and decoding.
        // A late warmup would put both process starts on the same refill.
        return when {
            remaining <= lead -> PreloadStep.Decode
            remaining <= lead + 500L -> PreloadStep.Wait
            else -> PreloadStep.Warm
        }
    }

    fun prepare(item: QueueItem, options: MixOptions?) {
        val outgoing = primary.durationMs / 1000.0
        val left = outgoing - primary.seconds
        if (!attempted) {
            val sameRecording = item.song.key == primary.item.song.key &&
                item.song.installation == primary.item.song.installation
            attempted = true
            planned = options == null || sameRecording
            // A repeated track can now have a downloaded copy or a different
            // network tier. Only a local file can bypass the prefetch resolver.
            val reuse = primary.source?.takeIf { sameRecording && primary.selection == Selection() &&
                (it.provider == "local" || item.song.sourceId == "local") }
            standby = create(item, 0, reuse)
            status = "准备下一首"
        }
        val b = standby ?: return
        if (planned || options == null || b.failed) return
        val a = primary
        val sa = a.source ?: return
        val sb = b.source ?: return
        if (!a.mixable || !b.mixable) {
            status = "试听、特殊声道或格式未确认，普通切歌"
            return
        }
        val incoming = b.durationMs / 1000.0
        if (incoming <= 1) return
        val online = sa.url.startsWith("http:") || sb.url.startsWith("http:")
        val fallback = options.plan(outgoing, incoming)
        if (options.smart && (!online || options.online) && analysisJob == null) {
            status = "正在分析节拍"
            analysisJob = scope.async {
                try {
                    withTimeout(45000) {
                        // Share one 32 s window between sequential native passes.
                        // Two cache hits need no sample storage at all.
                        val scratch = lazy(LazyThreadSafetyMode.NONE) { AnalysisWindow() }
                        val worker = analysis.value
                        options.plan(outgoing, incoming, worker.analyze(a, sa, scratch), worker.analyze(b, sb, scratch))
                    }
                } catch (failure: Exception) {
                    ensureActive()
                    if (failure !is CancellationException || failure is TimeoutCancellationException)
                        report("playback.automix.analysis.failed", failure)
                    fallback
                }
            }
        }
        val job = analysisJob
        val chosen = when {
            job == null -> fallback
            job.isCompleted && !job.isCancelled -> @OptIn(ExperimentalCoroutinesApi::class) job.getCompleted()
            left <= max(1.0, outgoing - (fallback?.out ?: outgoing)) -> { job.cancel(); fallback }
            else -> return
        }
        planned = true
        plan = chosen
        if (chosen == null) {
            status = "分析不可用或置信度不足，普通切歌"
        } else {
            status = chosen.kind.label + " · " + "%.1f 秒".format(chosen.length) +
                (chosen.confidence?.let { " · 置信度 ${(100 * it).roundToInt()}% · " +
                    "%.3f× / %.3f×".format(java.util.Locale.ROOT, chosen.rateA, chosen.rateB) } ?: "")
            if (chosen.entry > 0) {
                b.cancel()
                standby = create(item, (chosen.entry * 1000).roundToLong(), sb)
            }
        }
    }

    private fun abandon(reason: String) {
        reset()
        attempted = true
        status = reason
    }

    /** Pull both decks into one interleaved block. The renderer never waits on a decoder. */
    fun render(
        limit: Int, options: MixOptions?, volume: Float, normalize: Boolean,
    ): Rendered? {
        val limiter = checkNotNull(limiter)
        val a = primary
        val duration = a.durationMs / 1000.0
        // A settled plan no longer needs a queue lookup or permission scan. The source
        // can still expire or fail while waiting for the end of the outgoing track.
        val pending = standby
        if (!mixing && pending != null && (pending.failed ||
                (pending.source?.expiresAtMs ?: Long.MAX_VALUE) <= System.currentTimeMillis())) {
            abandon("下一首预加载失败，结束时重试")
        } else if (!planned && pending != null) prepare(pending.item, options)
        val b = standby
        val p = plan
        if (b != null && !b.failed && a.exhausted && (mixing || !a.failed && b.start == 0L && b.ready)) {
            promote()
            return solo(limit, volume, normalize)
        }
        if (p != null && b != null && (mixing || a.seconds >= p.out)) {
            val handedOver = elapsed * 2 >= (p.length * RATE).roundToInt()
            if (handedOver && (b.failed || !b.ready)) {
                // Never roll back an audible handoff. Buffer or refresh B as primary.
                promote()
                return solo(limit, volume, normalize)
            }
            if (b.failed || b.exhausted) {
                abandon("混音中断，继续播放原曲")
            } else if (b.ready) {
                val remaining = duration - a.seconds
                if (!mixing && remaining < .25) {
                    if (b.start != 0L) abandon("准备过晚，普通切歌")
                    return solo(limit, volume, normalize)
                }
                if (!mixing && remaining < contentDuration(p.length, 1.0, p.rateA)) {
                    plan = p.copy(length = remaining / ((1.0 + p.rateA) * .5))
                }
                val current = requireNotNull(plan)
                val total = (current.length * RATE).roundToInt().coerceAtLeast(1)
                val progress = elapsed.toDouble() / total
                val af = current.frame(progress, false)
                val bf = current.frame(progress, true)
                val incoming = b.available(bf.speed)
                val count = minOf(limit, total - elapsed, a.available(af.speed), incoming)
                // Ramp out with the last available incoming samples. Deck.render
                // interpolates both gains from the previous block over this one.
                if (!handedOver && incoming == count && incoming < total - elapsed) {
                    if (count == 0 || !mixing) {
                        if (mixing) abandon("下一首缓冲不足，普通切歌")
                        return solo(limit, volume, normalize)
                    }
                    pcm.fill(0f)
                    a.render(pcm, count, MixFrame(speed = af.speed), normalize)
                    b.render(pcm, count, bf.copy(level = 0.0), normalize)
                    limiter.apply(pcm, count, volume)
                    abandon("下一首缓冲不足，普通切歌")
                    return a.marker(count)
                }
                if (count == 0) {
                    if (handedOver) {
                        promote()
                        return solo(limit, volume, normalize)
                    }
                    return null
                }
                if (!mixing) b.primeFade()
                val headroom = mixHeadroom(af, bf, a.peakDb, b.peakDb,
                    if (normalize) a.trim else 0.0, if (normalize) b.trim else 0.0)
                pcm.fill(0f)
                a.render(pcm, count, af.copy(gain = headroom), normalize)
                b.render(pcm, count, bf.copy(gain = headroom), normalize)
                limiter.apply(pcm, count, volume)
                elapsed += count
                val focus = if (elapsed * 2 >= total) b else a
                if (elapsed == total) {
                    promote()
                    return b.marker(count)
                }
                return focus.marker(count, elapsed * 100 / total, b.item.song.title)
            } else if (mixing) abandon("下一首缓冲不足，普通切歌")
        }
        return solo(limit, volume, normalize)
    }

    private fun solo(limit: Int, volume: Float, normalize: Boolean): Rendered? {
        val n = min(limit, primary.available(1.0))
        if (n == 0) return null
        pcm.fill(0f)
        primary.render(pcm, n, soloFrame, normalize)
        checkNotNull(limiter).apply(pcm, n, volume)
        return primary.marker(n)
    }
}

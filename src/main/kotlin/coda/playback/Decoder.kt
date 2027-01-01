// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import coda.system.ChildProcesses
import coda.diagnosticReason
import coda.accessHelp
import java.io.*
import java.net.URI
import java.nio.*
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlin.math.*

/** Accumulate arbitrary pipe fragments. Only a true, frame-aligned EOF can finish a deck. */
internal fun readPcm(input: InputStream, bytes: ByteArray, stride: Int): Int {
    var count = 0
    while (count < bytes.size) {
        val read = input.read(bytes, count, bytes.size - count)
        if (read < 0) break
        if (read == 0) {
            val byte = input.read()
            if (byte < 0) break
            bytes[count++] = byte.toByte()
        } else count += read
    }
    if (count % stride != 0) throw EOFException("PCM 帧不完整")
    return count
}

internal fun configureLoopback(environment: MutableMap<String, String>) {
    environment.keys.removeIf {
        when (it.lowercase()) {
            "http_proxy", "https_proxy", "all_proxy", "no_proxy" -> true
            else -> false
        }
    }
    val hosts = "127.0.0.1,localhost,::1"
    environment["no_proxy"] = hosts
    environment["NO_PROXY"] = hosts
}

private const val DECODE_BLOCKS = 60
internal const val RENDER_BLOCKS = BACKGROUND_RESERVE_FRAMES / QUANTUM
private const val DURATION_TOLERANCE_MS = 50L
private val noSamples = FloatArray(0)

internal class Decoder(private val bin: File) {
    // Reuse at most one retired FIFO across seeks and track changes, not
    // the sum of the primary, standby, quality and candidate decks.
    val buffers = PcmBlockPool(QUANTUM * 4, DECODE_BLOCKS + 2)
    companion object {
        private val running = ChildProcesses()
        fun liveDecoders() = running.snapshot()
    }

    suspend fun <T> decode(
        stream: Stream, positionMs: Long, analysis: Boolean = false, direct: Boolean = false,
        inspect: ((InputFormat) -> Unit)? = null, read: (InputStream) -> T,
    ): T = coroutineScope {
        val name = if (windows) "ffmpeg.exe" else "ffmpeg"
        val exe = File(bin, name).let { if (windows || it.isFile) it.absolutePath else name }
        val online = stream.url.startsWith("http://")
        // Only opaque local proxy handles cross the process boundary.
        if (online) {
            val uri = URI(stream.url)
            require(uri.host in listOf("127.0.0.1", "[::1]") && uri.userInfo == null && uri.query == null)
        } else require(File(stream.url).isAbsolute && File(stream.url).isFile)
        require(stream.headers.isEmpty())
        val args = mutableListOf(exe, "-nostdin", "-nostats", "-hide_banner", "-v", if (inspect == null) "error" else "info", "-xerror", "-threads", "1",
            "-protocol_whitelist", if (online) "http,tcp" else "file")
        args += listOf("-format_whitelist",
            "mp3,wav,aac,flac,ogg,mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,ape,asf,aiff,wv,tta,tak,dsf,iff,dsdiff,ac3,eac3,mpc,mpc8,amr,caf,opus")
        if (online) args += listOf("-rw_timeout", "55000000")
        if (positionMs > 0) args += listOf("-ss", "${positionMs}ms")
        if (direct) {
            require(!analysis && inspect != null)
            args += listOf("-reinit_filter", "0")
        }
        args += listOf("-i", stream.url, "-map", "0:a:0", "-vn", "-sn", "-dn", "-threads", "1")
        if (direct) {
            // Preserve the original rate and speaker layout. The pipe needs
            // a self-describing format; Float32 alone loses bits of PCM32.
            args += listOf("-map_metadata", "-1", "-bitexact", "-c:a", "pcm_f64le", "-f", "wav", "pipe:1")
        } else args += listOf("-ar", if (analysis) MIX_RATE.toString() else RATE.toString(),
            "-ac", if (analysis) "1" else "2", "-f", "f32le", "pipe:1")
        val builder = ProcessBuilder(args)
        if (online) configureLoopback(builder.environment())
        if (inspect == null) builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        stream.hold?.invoke().use { lease ->
            fun checkTransfer() {
                (lease as? StreamLease)?.problem?.let { throw StreamReadFailure(it) }
            }
            val result = try {
                consume(builder, inspect, direct, read)
            } catch (failure: Exception) {
                ensureActive()
                checkTransfer()
                throw failure
            }
            // Some demuxers accept a truncated HTTP response as a clean EOF.
            // Let the player renew at the last audible position instead of skipping.
            checkTransfer()
            result
        }
    }

    private suspend fun <T> CoroutineScope.consume(
        builder: ProcessBuilder, inspect: ((InputFormat) -> Unit)?, direct: Boolean, read: (InputStream) -> T,
    ): T {
        val process = builder.start()
        if (inspect != null) launch(Dispatchers.IO) {
            try { process.errorStream.use { inspectInput(it, inspect) } }
            catch (_: IOException) { /* the decoder may have been cancelled */ }
        }
        val killer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { process.toHandle().destroyForcibly() }
        }
        running.add(process)
        try {
            process.outputStream.close()
            val result = runInterruptible { read(process.inputStream) }
            check(process.waitFor(5, TimeUnit.SECONDS))
            if (direct && process.exitValue() != 0)
                throw UnsupportedAudio("直通解码中断，音频可能损坏或格式发生变化，请检查音源或切换输出模式")
            check(process.exitValue() == 0)
            return result
        } finally {
            try {
                killer.cancel()
                if (process.isAlive) process.toHandle().destroyForcibly()
                process.inputStream.close()
            } finally { running.remove(process) }
        }
    }
}

/** Return only fully consumed buffers. Short blocks keep their exact sample count. */
internal class PcmBlockPool(private val samples: Int, capacity: Int) {
    private val free = arrayOfNulls<FloatArray>(capacity)
    private var size = 0
    private var limit = capacity

    // Limit both current and *future* spare blocks. A cancelled producer
    // may still return a whole FIFO after the window has been parked.
    @Synchronized fun retain(count: Int = free.size) {
        limit = count.coerceIn(0, free.size)
        while (size > limit) free[--size] = null
    }

    // Never allocate under the renderer's lock. Bound even a competing
    // prepare to the number requested at entry.
    fun prepare(count: Int) {
        val missing = synchronized(this) { minOf(count, limit) - size }
        repeat(missing.coerceAtLeast(0)) { release(FloatArray(samples)) }
    }

    fun acquire(count: Int): FloatArray {
        if (count == samples) synchronized(this) {
            if (size > 0) {
                val result = checkNotNull(free[--size])
                free[size] = null
                return result
            }
        }
        return FloatArray(count)
    }

    @Synchronized fun release(block: FloatArray) {
        if (block.size == samples && size < limit) free[size++] = block
    }

    @Synchronized fun clear() {
        while (size > 0) free[--size] = null
    }

    internal val available get() = synchronized(this) { size }
}

/** Only the producer writes the bounded FIFO. All sample pointers belong to the renderer. */
internal class Deck(
    val item: QueueItem, val selection: Selection, val start: Long, val refresh: Boolean,
    private val decoder: Decoder, scope: CoroutineScope,
    private val report: (String, Throwable?) -> Unit, val trace: PlaybackTrace? = null,
    val excluded: Set<String> = emptySet(), val preloaded: Boolean = false, val direct: Boolean = false,
    resolve: suspend () -> Stream,
) {
    private val fifo = ArrayBlockingQueue<FloatArray>(if (direct) 1 else DECODE_BLOCKS)
    private val buffers = decoder.buffers
    private var cancelled = false
    @Volatile var source: Stream? = null
        private set
    @Volatile private var done = false
    @Volatile private var failureReason: String? = null
    @Volatile var accessHelp: AccessHelp? = null
        private set
    val failureHint get() = directFailure ?: accessHelp?.issue?.label ?: failureReason?.let(::describeFailure)
    val timedOut get() = failureReason == "timeout"
    val keepCurrentSlot get() = source == null && (timedOut ||
        accessHelp?.let { it.issue != AccessIssue.Membership } == true)
    @Volatile var directFailure: String? = null
        private set
    @Volatile var raw: DirectPcm? = null
        private set
    val failed get() = failureReason != null
    private var block = noSamples
    private var offset = 0
    private var phase = 0.0
    private var cursor = start * (RATE / 1000.0)
    private class Facts(val format: InputFormat, val quality: String, val mixable: Boolean)
    @Volatile private var facts: Facts? = null
    val input get() = facts?.format
    val actualQuality get() = facts?.quality ?: source?.quality.orEmpty()
    val mixable get() = facts?.mixable == true
    val durationMs: Long get() {
        // This is read by every refill, render and clock update. Keep both
        // durations primitive, even with the low-overhead C1 compiler.
        val stream = source?.durationMs ?: 0L
        val declared = if (stream > 0) stream else item.song.durationMs
        val measured = input?.durationMs ?: 0L
        // FFmpeg's diagnostic clock is rounded to centiseconds.
        return if (measured > 0 && (declared <= 0 || abs(measured - declared) > DURATION_TOLERANCE_MS))
            measured else declared
    }
    val format get() = input?.label ?: source?.format.orEmpty()
    // Only drained audio can establish completion. Seeking to the end or
    // failing before the first sample must not turn into a retry loop.
    val reachedMeasuredEnd: Boolean get() {
        val end = input?.durationMs ?: return false
        return end > 0 && position > start && abs(end - position) <= DURATION_TOLERANCE_MS
    }

    val position get() = raw?.let { start + it.elapsedMs } ?: (cursor * 1000 / RATE).toLong()
    // Markers stay on the renderer thread. Owning them here means a new
    // track cannot retain the previous track or its stream.
    private val markers = ArrayDeque<Rendered>(RENDER_BLOCKS).apply {
        repeat(RENDER_BLOCKS) { addLast(Rendered(this@Deck)) }
    }
    fun marker(frames: Int, percent: Int? = null, target: String? = null): Rendered {
        val marker = markers.removeFirstOrNull() ?: Rendered(this)
        marker.frames = frames
        marker.position = position
        marker.through = 0
        marker.mixPercent = percent
        marker.target = target
        return marker
    }

    fun recycle(marker: Rendered) {
        marker.samples = null
        marker.target = null
        if (!cancelled && markers.size < RENDER_BLOCKS) markers.addFirst(marker)
    }
    val seconds get() = cursor / RATE
    // A manually selected LX provider may be waiting for a first-use address decision.
    // Keep the usual resolution budget for other providers and the usual decode watchdog.
    private val resolveTimeoutMs = if (selection.provider.startsWith("lx:")) 120_000L else 30_000L
    @Volatile private var waiting = System.nanoTime()
    private val job = scope.launch {
        try {
            val stream = withTimeout(resolveTimeoutMs) { resolve() }
            require(stream.expiresAtMs > System.currentTimeMillis())
            waiting = System.nanoTime()
            source = stream
            // Prepare 160 ms on the decoder worker, after resolution. A
            // rejected source or a direct stream needs no float buffers.
            if (!direct) buffers.prepare(BACKGROUND_FRAMES / (2 * QUANTUM))
            val original = if (direct) CompletableFuture<InputFormat>() else null
            val hasPcm = decoder.decode(stream, start, direct = direct, inspect = { format ->
                // Diagnostics may arrive after PCM. Publish all immutable facts together,
                // computing classification once on the decoder worker.
                val mixable = !direct && format.layout in listOf("mono", "stereo", "1 channels", "2 channels") &&
                    !stream.preview && stream.quality !in listOf("sky", "spatial") &&
                    item.song.kind !in listOf("radio", "live")
                facts = Facts(format, format.quality(stream.quality), mixable)
                original?.complete(format)
            }) { input ->
                fun first() {
                    ensureActive()
                    stream.onFirstPcm?.invoke()
                    trace?.decoded()
                }
                if (original != null) {
                    // Wait for the independent input diagnostic on the decoder
                    // worker only, after the first bytes arrived on stdout.
                    val pipe = PushbackInputStream(input)
                    val head = pipe.read()
                    if (head < 0) return@decode false
                    pipe.unread(head)
                    val format = try { original.get(3, TimeUnit.SECONDS) }
                    catch (_: TimeoutException) { throw UnsupportedAudio("未能确认原始音频格式，请切换到标准模式") }
                    val exact = DirectPcm(directFormat(pipe, format))
                    raw = exact
                    return@decode exact.read(pipe, ::first)
                }
                val bytes = ByteArray(QUANTUM * 2 * 8)
                val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                var any = false
                while (true) {
                    val count = readPcm(input, bytes, 8)
                    if (count == 0) break
                    val data = buffers.acquire(count / 4)
                    floats.position(0).get(data)
                    check(data.all { it.isFinite() && abs(it) < 128 })
                    if (!any) {
                        any = true
                        first()
                    }
                    fifo.put(data)
                }
                any
            }
            // A seek to the rounded end can land just beyond the last sample.
            // Only accept an empty, successful decode at a measured endpoint,
            // after the format reader and the transfer check have both finished.
            val end = input?.durationMs ?: 0L
            check(hasPcm || start > 0 && end > 0 && abs(end - start) <= DURATION_TOLERANCE_MS)
        } catch (failure: Exception) {
            ensureActive()
            if (failure is UnsupportedAudio) directFailure = failure.hint
            val reason = failure.diagnosticReason()
            val provider = source?.provider?.takeIf { it.isNotBlank() } ?: selection.provider.ifBlank { item.song.sourceId }
            if (provider != "local" && item.song.sourceId != "local") accessHelp = failure.accessHelp(provider)
            failureReason = reason
            val event = when {
                source == null && reason == "timeout" -> "playback.resolve.timeout"
                failure is StreamReadFailure -> "playback.stream.failed"
                source != null -> "playback.decode.failed"
                else -> "playback.resolve.failed"
            }
            if (failure !is kotlinx.coroutines.CancellationException || failure is TimeoutCancellationException)
                report(event, failure)
        } finally {
            done = true
        }
    }
    // The sole consumer is finished. Return queued blocks only after the
    // producer exits, without making the audio thread wait for cancellation.
    fun cancel() {
        if (cancelled) return
        cancelled = true
        job.cancel()
        buffers.release(block)
        block = noSamples
        offset = 0
        job.invokeOnCompletion {
            raw?.clear()
            while (true) buffers.release(fifo.poll() ?: break)
        }
    }

    // Keep only host-owned text. Script messages and decoder diagnostics may
    // contain signed addresses, account data or local paths.
    private fun describeFailure(reason: String): String {
        if (item.song.sourceId == "local" || source?.provider == "local") return "播放失败，请检查本地文件"
        if (reason == "timeout") return "播放失败，音源响应超时"
        return when (reason) {
            "permission-denied", "permission", "access" -> "播放失败，请检查音源权限或手动选源"
            "auth-required", "session-lost", "verification-required", "captcha" -> "播放失败，请重新登录平台"
            "membership-required" -> "播放失败，当前账号无此音质权限"
            "incomplete" -> "音频传输中断，请检查网络后重试"
            "network", "connection", "dns", "tls" -> "暂时连不上音源，请检查网络或「播放与网络」中的代理设置"
            "service-unavailable", "rate-limited" -> "播放失败，音源服务繁忙，请稍后重试"
            "lx-catalog-required" -> "LX 未找到对应版本，请启用目标平台的搜索和自动跨源匹配，或切换音源"
            "no-stream", "not-found" -> "平台没有提供可播放的版本，请换首歌或切换音源"
            else -> if (source != null) "播放失败，音频无法读取，请切换音源" else "播放失败，请检查音源或手动选择"
        }
    }

    private fun pull() {
        if (!cancelled && offset >= block.size) {
            val next = fifo.poll() ?: return
            buffers.release(block)
            block = next
            offset = 0
        }
    }
    // Renderer-side observation only. Unlike ready, this never pulls a block or
    // changes the starvation watchdog when the output buffer is already full.
    val buffered get() = !cancelled && if (direct) raw?.buffered == true else offset < block.size || fifo.isNotEmpty()

    val ready: Boolean get() {
        if (!direct) pull()
        if (if (direct) !cancelled && raw?.buffered == true else offset < block.size) {
            waiting = System.nanoTime()
            return true
        }
        val timeoutMs = when (source?.url?.startsWith("http://")) {
            null -> resolveTimeoutMs + 5_000L
            true -> 85_000L
            false -> 35_000L
        }
        if (!failed && !done && System.nanoTime() - waiting > timeoutMs * 1_000_000L) {
            failureReason = "timeout"
            cancel()
            report("playback.buffer.timeout", null)
        }
        return false
    }
    val exhausted get() = done && !ready

    fun available(speed: Double): Int {
        if (!ready) return 0
        val here = (block.size - offset) / 2
        val next = fifo.peek()
        val frames = here + (next?.size ?: 0) / 2
        val margin = if (done || speed == 1.0 && phase == 0.0) 0 else 2
        return floor((frames - phase - margin) / speed).toInt().coerceAtLeast(if (done) 1 else 0)
    }

    private val filters = Array(if (direct) 0 else 3) { MixFilter() }
    private var previousGain = 1.0
    private val levels = if (direct) null else MixLevels(RATE, true)
    var trim = 0.0
        private set
    private var peak = 0.0
    val peakDb get() = 20 * log10(max(peak, 1e-6))

    fun render(out: FloatArray, count: Int, frame: MixFrame, normalize: Boolean) {
        val levels = checkNotNull(levels)
        val db = frame.gain + if (normalize) trim else 0.0
        val gain = if (db == 0.0) frame.level else frame.level * 10.0.pow(db / 20)
        val slope = (gain - previousGain) / count
        val hasEq = frame.low != 0.0 || frame.mid != 0.0 || frame.high != 0.0
        if (frame.low != 0.0) filters[0].configure(RATE, 120.0, frame.low)
        if (frame.mid != 0.0) filters[1].configure(RATE, 1500.0, frame.mid)
        if (frame.high != 0.0) filters[2].configure(RATE, 7000.0, frame.high)
        peak *= exp(-count.toDouble() / RATE)
        if (frame.speed == 1.0 && phase == 0.0 && !hasEq) {
            var i = 0
            while (i < count) {
                pull()
                val buf = block
                var at = offset
                val avail = minOf(count - i, (buf.size - at) / 2)
                if (avail <= 0) break
                val needMeasure = normalize && !levels.complete
                var outIdx = i * 2
                for (step in 0 until avail) {
                    val l = buf[at].toDouble()
                    val r = buf[at + 1].toDouble()
                    if (needMeasure && !levels.complete) {
                        levels.feed((l + r) / 2, (l - r) / 2)
                        if (levels.complete) trim = levels.finish().trim(true)
                    }
                    previousGain += slope
                    peak = max(peak, max(abs(l), abs(r)))
                    out[outIdx] += (l * previousGain).toFloat()
                    out[outIdx + 1] += (r * previousGain).toFloat()
                    at += 2
                    outIdx += 2
                }
                offset = at
                cursor += avail
                i += avail
            }
            previousGain = gain
            return
        }
        for (i in 0 until count) {
            pull()
            val at = offset
            val ahead = if (at + 2 < block.size) block else fifo.peek()
            val next = if (ahead === block) at + 2 else 0
            if (normalize && !levels.complete) {
                val l = block[at].toDouble()
                val r = block[at + 1].toDouble()
                levels.feed((l + r) / 2, (l - r) / 2)
                if (levels.complete) trim = levels.finish().trim(true)
            }
            previousGain += slope
            for (ch in 0..1) {
                var x = block[at + ch].toDouble()
                if (ahead != null) x += phase * (ahead[next + ch] - x)
                if (frame.low != 0.0) x = filters[0].sample(x, ch)
                if (frame.mid != 0.0) x = filters[1].sample(x, ch)
                if (frame.high != 0.0) x = filters[2].sample(x, ch)
                peak = max(peak, abs(x))
                out[i * 2 + ch] += (x * previousGain).toFloat()
            }
            phase += frame.speed
            val step = phase.toInt()
            phase -= step
            cursor += frame.speed
            offset += step * 2
            if (offset > block.size && fifo.isNotEmpty()) {
                val remainder = offset - block.size
                pull()
                offset = remainder
            }
        }
        previousGain = gain
    }

    fun primeFade() { previousGain = 0.0 }
}

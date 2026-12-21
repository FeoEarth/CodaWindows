// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import java.util.concurrent.atomic.AtomicInteger
import javax.sound.sampled.*
import kotlin.math.roundToInt

internal const val RATE = 48000
internal const val QUANTUM = 480 // 10 ms, stereo interleaved float
internal const val BACKGROUND_FRAMES = 16 * QUANTUM
internal const val BACKGROUND_RESERVE_FRAMES = 20 * QUANTUM
internal const val BACKGROUND_POLL_MS = 8L

// The first decoded block may be the only one available during a cold
// start. Allow a few pump intervals for the rest without waiting for a
// full buffer on a slow stream, an undersized device or a short clip.
internal class OutputPrime {
    private var since: Long? = null
    fun reset() { since = null }

    fun ready(padding: Int, target: Int, rate: Int, exhausted: Boolean, now: Long): Boolean {
        val wanted = minOf(target, 60 * rate / 1000)
        if (exhausted || padding + rate / 100 > wanted) return true
        val start = since ?: now.also { since = it }
        return now - start >= 32_000_000L
    }
}

internal enum class OutputBuffer(private val frames: Int) {
    Interactive(6 * QUANTUM),
    Reserve(9 * QUANTUM),
    // Cover a 100 ms scheduler stall plus a partial write quantum when
    // idle or recovering. Never enlarge a device buffer or change its clock.
    Quiet(12 * QUANTUM),
    RenderBurst(15 * QUANTUM),
    Background(BACKGROUND_FRAMES),
    BackgroundReserve(BACKGROUND_RESERVE_FRAMES);

    // Check short exclusive endpoints more often instead of requesting a
    // larger device period. Don't spin on an empty decoder.
    fun pollMs(queued: Long, capacity: Int, rate: Int, recovering: Boolean = false): Long = when {
        queued > 0 && capacity * 100L <= 3L * rate -> 2L
        this == Background && !recovering && capacity >= rate * 15L / 100 && queued >= rate * 12L / 100 -> BACKGROUND_POLL_MS
        else -> 4L
    }

    @JvmOverloads
    fun target(capacity: Int, rate: Int = RATE) = minOf(capacity, (frames.toLong() * rate / RATE).toInt())
}

// Reducing the write target lets queued frames drain naturally. Never
// discard samples, change the device clock or shorten a protective reserve.
internal class OutputPacing {
    private var previous: OutputBuffer? = null
    private var since = 0L
    private var quickUntil = 0L
    var quick = false
        private set
    var trimmed = false
        private set

    fun reset() {
        previous = null
        quick = false
        trimmed = false
    }

    // Leave the trimmed queue in place until the next refill can top it up.
    // A pending wake never flushes the endpoint or raises its normal target.
    fun prepareWorker(consumed: Long): Boolean {
        since = consumed
        return !trimmed
    }

    fun target(mode: OutputBuffer, requested: OutputBuffer, capacity: Int, rate: Int,
               consumed: Long, elapsed: Long, healthy: Boolean): Int {
        if (previous != mode) {
            previous = mode
            since = consumed
            quickUntil = consumed
        }
        // Respond to a 40 ms scheduling delay before the 80 ms emergency
        // reserve or the memory monitor has to intervene.
        if (elapsed * 25 >= rate) quickUntil = consumed + rate
        quick = consumed < quickUntil
        val normal = requested.target(Int.MAX_VALUE, rate)
        if (!healthy || requested != mode || elapsed * 50 > rate || capacity < normal) since = consumed
        val steady = consumed - since
        val reduction = when {
            mode == OutputBuffer.Background && steady >= 12L * rate -> 2
            (mode == OutputBuffer.Background || mode == OutputBuffer.Interactive) && steady >= 6L * rate -> 1
            else -> 0
        }
        trimmed = reduction > 0
        return minOf(capacity, normal - reduction * rate / 100)
    }
}

/** Track output headroom in consumed device frames, independent of wall time. */
internal class OutputReserve {
    private companion object {
        const val WINDOW = 1
        const val FIRST_PLAYBACK = 2
        const val FIRST_PLAYER = 4
    }
    private val transitions = AtomicInteger()
    private var windowUntil = 0L
    private var firstPlayerUntil = 0L
    private var renderStallThrough = -1L
    private var repeatedRenderStall = false
    private var until = 0L
    private var recentStallUntil = 0L
    private var recoveryUntil = 0L
    private var backgroundUntil = 0L

    // Coalesce requests between two refills. Only the audio thread touches
    // deadlines, and only consumed frames can advance the playback clock.
    fun prepareForWindowChange(firstPlayer: Boolean = false) {
        if (firstPlayer) transitions.getAndUpdate { it or FIRST_PLAYER }
        else transitions.compareAndSet(0, WINDOW)
    }

    fun prepareForFirstPlayback() {
        transitions.getAndUpdate { it or FIRST_PLAYBACK }
    }

    @JvmOverloads
    fun target(mode: OutputBuffer, active: Boolean, consumed: Long, lateFrames: Long,
               emptied: Boolean = false, rate: Int = RATE): OutputBuffer {
        if (transitions.get() != 0) {
            val changes = transitions.getAndSet(0)
            // First-time software rendering can stall again several seconds
            // after opening. Start with 90 ms after the transition.
            if (changes and FIRST_PLAYER != 0) {
                firstPlayerUntil = consumed + 8L * rate
                renderStallThrough = -1L
                repeatedRenderStall = false
            }
            // The first track updates the bar and cover before the full
            // player opens. Never make initial playback wait for this fill.
            val frames = if (changes and FIRST_PLAYBACK != 0) 3L * rate / 4 else rate / 2L
            windowUntil = maxOf(windowUntil, consumed + frames)
        }
        if (!active) recoveryUntil = 0L
        if (!active || mode != OutputBuffer.Background) backgroundUntil = 0L
        if (!active || mode != OutputBuffer.Interactive) {
            windowUntil = 0L
            firstPlayerUntil = 0L
            until = 0L
            recentStallUntil = 0L
            // Slow refills can cluster while Windows pages resources in.
            // Use the extra device space for just one second after a stall
            // consumed at least half the normal background queue.
            if (active && mode == OutputBuffer.Background) {
                if (lateFrames * 25 >= rate * 2L) backgroundUntil = consumed + rate
                if (consumed < backgroundUntil) return OutputBuffer.BackgroundReserve
            }
            return mode
        }
        // A fully drained healthy queue gives only a lower bound on the
        // delay. Keep protection through UI wakeups on this same device.
        if (emptied && lateFrames > 0) recoveryUntil = consumed + 60L * rate
        if (consumed < recoveryUntil) return OutputBuffer.Quiet
        if (lateFrames > 0) {
            // A slow initial frame can precede a much longer pause when the
            // rest of the scene loads. Protect only the remaining warm-up.
            if (consumed < firstPlayerUntil && lateFrames * 25 >= rate) {
                windowUntil = maxOf(windowUntil, firstPlayerUntil)
                // Two slow refills within a second can precede a longer
                // stall. Hold one more 30 ms step only until warm-up ends.
                if (consumed <= renderStallThrough) repeatedRenderStall = true
                renderStallThrough = consumed + rate
            }
            // Stalls eating half the normal queue can recur several seconds
            // apart. Hold the same extra 30 ms longer only for repeated stalls.
            val stalled = lateFrames >= 3L * rate / 100
            val seconds = if (stalled && consumed < recentStallUntil) 12L else 2L
            if (stalled) recentStallUntil = consumed + 60L * rate
            until = maxOf(until, consumed + seconds * rate)
        }
        // Keep learning from late refills even while the first frames of a
        // new window are protected. A real stall may outlast the transition.
        if (repeatedRenderStall && consumed < firstPlayerUntil) return OutputBuffer.RenderBurst
        if (consumed < windowUntil) return OutputBuffer.Quiet
        return if (consumed < firstPlayerUntil || consumed < until) OutputBuffer.Reserve else mode
    }
}

internal val windows = System.getProperty("os.name").startsWith("Windows")

internal object Wasapi {
    init { System.loadLibrary("coda-playback") }
    external fun open(endpoint: String?, exclusive: Boolean, rate: Int, channels: Int, mask: Int, encoding: Int): Int
    external fun endpoints(): Array<String?>?
    external fun activeEndpoint(): String?
    external fun padding(probe: Boolean): Int
    external fun write(samples: FloatArray, frames: Int): Int
    external fun writeBytes(samples: ByteArray, frames: Int): Int
    external fun play(run: Boolean): Int
    external fun close(): Int
}

internal interface Output : AutoCloseable {
    val capacity: Int
    fun pending(): Int
    fun write(pcm: FloatArray, frames: Int)
    fun play(run: Boolean)
}

internal class WindowsOutput(
    id: String?, private val mode: OutputMode = OutputMode.Standard, requested: PcmFormat = PcmFormat.mixer,
) : ExclusiveOutput {
    override val capacity: Int
    override val format: PcmFormat
    override val activeEndpoint get() = checkNotNull(Wasapi.activeEndpoint())
    private val converted = if (mode == OutputMode.Exclusive) ByteArray(QUANTUM * 8) else null

    init {
        require(mode == OutputMode.Direct || requested == PcmFormat.mixer)
        var opened = 0
        var selected = requested
        for (type in requested.encodings(mode)) {
            selected = requested.copy(encoding = type)
            opened = Wasapi.open(id, mode.exclusive, selected.rate, selected.channels, selected.mask, type.code)
            if (opened != -2) break
        }
        if (opened <= 0) {
            if (!mode.exclusive) error("WASAPI")
            throw UnsupportedAudio(when (opened) {
                -2 -> "设备不支持独占输出 ${requested.label}，请更换设备或切换输出模式"
                -3 -> "音频设备正被占用，请关闭其他播放器或切换到标准模式"
                -4 -> "设备禁用了独占模式，请在 Windows 声音设置中允许应用独占设备"
                else -> "无法打开独占设备，请检查连接或切换到标准模式"
            })
        }
        capacity = opened
        format = selected
    }
    private var nextProbe = 0L
    override fun pending(): Int {
        val now = System.nanoTime()
        val probe = now >= nextProbe
        if (probe) nextProbe = now + 500_000_000
        return Wasapi.padding(probe).also { check(it in 0..capacity) }
    }
    override fun write(pcm: FloatArray, frames: Int) {
        check(mode != OutputMode.Direct)
        if (format.encoding == PcmEncoding.Float32) check(Wasapi.write(pcm, frames) == frames)
        else {
            val dst = checkNotNull(converted)
            encodeProcessed(pcm, frames * 2, format.encoding, dst)
            check(Wasapi.writeBytes(dst, frames) == frames)
        }
    }
    override fun writeDirect(bytes: ByteArray, frames: Int) {
        check(mode == OutputMode.Direct && Wasapi.writeBytes(bytes, frames) == frames)
    }
    override fun play(run: Boolean) { check(Wasapi.play(run) == 0) }
    override fun close() { Wasapi.close() }
}

/** Linux development only. The Windows distribution always requires WASAPI. */
internal class JavaSoundOutput : Output {
    private val format = AudioFormat(RATE.toFloat(), 16, 2, true, false)
    private val line = AudioSystem.getSourceDataLine(format).apply { open(format, QUANTUM * 4 * 6) }
    override val capacity = line.bufferSize / 4
    private val bytes = ByteArray(QUANTUM * 4)
    override fun pending() = capacity - line.available() / 4
    override fun write(pcm: FloatArray, frames: Int) {
        for (i in 0 until frames * 2) {
            val sample = (pcm[i].coerceIn(-1f, 1f) * 32767).roundToInt()
            bytes[2 * i] = sample.toByte()
            bytes[2 * i + 1] = (sample shr 8).toByte()
        }
        check(line.write(bytes, 0, frames * 4) == frames * 4)
    }
    override fun play(run: Boolean) {
        if (run && !line.isRunning) line.start()
        if (!run) line.stop()
    }
    override fun close() { line.close() }
}

internal data class Endpoint(val id: String, val name: String, val system: Boolean)

internal fun endpoints() = outputDevices(checkNotNull(Wasapi.endpoints()))

// Two DACs of the same model can have identical friendly names. Keep the
// device order and binding, but number duplicates by ID so a changed default
// or enumeration order cannot silently interchange their labels.
internal fun outputDevices(entries: Array<out String?>): List<Endpoint> {
    val devices = (1 until entries.lastIndex step 2).mapNotNull { i ->
        val id = entries[i]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = entries[i+1]?.trim()?.takeIf { it.isNotEmpty() && it != id } ?: "音频设备"
        Endpoint(id, name, entries[0] == id)
    }.distinctBy { it.id }
    if (devices.size < 2) return devices
    val groups = devices.groupBy { it.name.lowercase() }
    if (groups.size == devices.size) return devices
    val labels = mutableMapOf<String, Endpoint>()
    for ((name, group) in groups) {
        if (group.size == 1) continue
        var number = 1
        for (device in group.sortedBy { it.id }) {
            // Avoid matching a user-assigned name. Put the number first so
            // that it survives ellipsis in the compact picker.
            while ("$number · $name" in groups) number++
            labels[device.id] = device.copy(name = "$number · ${device.name}")
            number++
        }
    }
    return devices.map { labels[it.id] ?: it }
}

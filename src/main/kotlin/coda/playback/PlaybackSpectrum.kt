// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid.
package coda.playback

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln1p
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

internal const val PLAYBACK_BANDS = 6
private const val FftSize = 1024
private const val Hop = FftSize / 2
private const val SpectrumLifetime = 150_000_000L

internal data class SpectrumFrame(val bands: FloatArray, val received: Long, val generation: Int)
internal data class SpectrumPeaks(
    override val bass: Float, override val melody: Float, val received: Long, val generation: Int,
) : SpectrumReader.Peaks

internal class PlaybackSpectrumSource(private val onIdle: () -> Unit = {}) {
    private val readers = AtomicInteger()
    val hasReaders get() = readers.get() > 0

    fun openReader(): SpectrumReader {
        readers.incrementAndGet()
        return object : SpectrumReader {
            private val closed = AtomicBoolean()

            override fun levels(now: Long, id: String?) =
                if (closed.get()) null else this@PlaybackSpectrumSource.levels(now, id)?.copyOf()

            override fun levelsInto(now: Long, id: String?, out: FloatArray): Boolean {
                if (closed.get()) return false
                val values = this@PlaybackSpectrumSource.levels(now, id) ?: return false
                values.copyInto(out, endIndex = minOf(values.size, out.size))
                return true
            }

            override fun takePeaks(now: Long, id: String?) =
                if (closed.get()) null else this@PlaybackSpectrumSource.takePeaks(now, id)

            override fun close() {
                if (closed.compareAndSet(false, true) && readers.decrementAndGet() == 0) {
                    invalidate()
                    onIdle()
                }
            }
        }
    }

    val generation = AtomicInteger()
    @Volatile var trackId: String? = null
        private set

    fun selectTrack(id: String?) {
        trackId = id
        invalidate()
    }

    private val latest = AtomicReference<SpectrumFrame>()
    private val peaks = AtomicReference<SpectrumPeaks>()

    fun invalidate() { generation.incrementAndGet() }

    fun publish(frame: SpectrumFrame, bass: Float, melody: Float) {
        if (frame.generation != generation.get()) return
        latest.set(frame)
        if (bass > 0f || melody > 0f) {
            peaks.updateAndGet { old ->
                val valid = old != null && old.generation == frame.generation &&
                    frame.received - old.received <= SpectrumLifetime
                SpectrumPeaks(maxOf(bass, if (valid) old.bass else 0f),
                    maxOf(melody, if (valid) old.melody else 0f), frame.received, frame.generation)
            }
        }
    }

    fun levels(now: Long, id: String?): FloatArray? = latest.get()?.takeIf {
        id != null && id == trackId &&
        it.generation == generation.get() && now - it.received <= SpectrumLifetime
    }?.bands

    fun takePeaks(now: Long, id: String?): SpectrumPeaks? = peaks.getAndSet(null)?.takeIf {
        id != null && id == trackId &&
        it.generation == generation.get() && now - it.received <= SpectrumLifetime
    }
}

/** Copies bounded PCM hops. FFT, normalization and publication run on a lower-priority worker. */
internal class PlaybackSpectrum(val source: PlaybackSpectrumSource) : AutoCloseable {
    private class Block {
        val pcm = FloatArray(Hop)
        var generation = 0
        var number = 0L
        var rate = 0
        var received = 0L
    }

    private val input = Array(8) { Block() }
    private val read = AtomicInteger()
    private val written = AtomicInteger()
    private var fill = 0
    private var epoch = -1
    private var number = 0L
    @Volatile private var closed = false
    private val worker = Thread(::consume, "Coda spectrum").apply {
        isDaemon = true
        priority = Thread.NORM_PRIORITY - 1
        start()
    }

    fun accept(pcm: FloatArray) {
        if (closed || !source.hasReaders) {
            fill = 0
            return
        }
        val generation = source.generation.get()
        if (epoch != generation) {
            fill = 0
            epoch = generation
        }
        var i = 0
        while (i < pcm.size) {
            val write = written.get()
            val block = input[write and (input.size - 1)]
            if (write - read.get() >= input.size) {
                number++
                fill = 0
                return
            }
            // Only this producer can advance written. Check capacity once per hop.
            val end = minOf(pcm.size, i + (Hop - fill) * 2)
            while (i < end) {
                block.pcm[fill++] = (pcm[i] + pcm[i + 1]) * .5f
                i += 2
            }
            if (fill == Hop) {
                fill = 0
                block.number = number++
                block.generation = generation
                block.rate = RATE
                block.received = System.nanoTime()
                written.lazySet(write + 1)
                LockSupport.unpark(worker)
            }
        }
    }

    private fun consume() {
        val analyzer = SpectrumAnalyzer(FftSize)
        val window = FloatArray(FftSize)
        var epoch = -1
        var number = -2L
        var filled = false
        while (!closed) {
            val index = read.get()
            if (index == written.get()) {
                LockSupport.park()
                continue
            }
            val block = input[index and (input.size - 1)]
            if (epoch != block.generation || block.number != number + 1) {
                epoch = block.generation
                analyzer.reset(block.rate)
                filled = false
            }
            number = block.number
            block.pcm.copyInto(window, if (filled) Hop else 0)
            if (filled && epoch == source.generation.get() &&
                System.nanoTime() - block.received <= SpectrumLifetime) {
                val bands = analyzer.analyze(window, Hop)
                source.publish(SpectrumFrame(bands, block.received, epoch), analyzer.bass, analyzer.melody)
            }
            if (filled) window.copyInto(window, 0, Hop, FftSize)
            filled = true
            read.lazySet(index + 1)
        }
    }

    override fun close() {
        closed = true
        source.invalidate()
        LockSupport.unpark(worker)
    }
}

internal class SpectrumOnsetDetector {
    private var average = 0f
    private var deviation = 0f
    private var cooldown = 0f
    private var primed = false

    fun reset() { average = 0f; deviation = 0f; cooldown = 0f; primed = false }

    fun advance(flux: Float, audible: Boolean, dt: Float): Float {
        cooldown = (cooldown - dt).coerceAtLeast(0f)
        if (!primed) {
            primed = true
            average = flux
            return 0f
        }
        val threshold = maxOf(.012f, average + deviation * 1.5f)
        val onset = if (audible && cooldown == 0f && flux > threshold) {
            ((flux - threshold) / maxOf(.05f, threshold * 2)).coerceAtMost(1f)
        } else 0f
        val blend = fluidResponse(dt, .45f)
        deviation += (abs(flux - average) - deviation) * blend
        average += (flux - average) * blend
        if (onset > 0f) cooldown = .08f
        return onset
    }
}

internal class SpectrumAnalyzer(private val size: Int) {
    private val halfSize = size ushr 1
    private val quarterSize = size ushr 2
    private val real = FloatArray(halfSize)
    private val imaginary = FloatArray(halfSize)
    private val window = FloatArray(size) { .5f - .5f * cos(2 * PI * it / size).toFloat() }
    private val cosine = FloatArray(halfSize) { cos(-2 * PI * it / size).toFloat() }
    private val sine = FloatArray(halfSize) { sin(-2 * PI * it / size).toFloat() }
    private val halfBitCount = Integer.numberOfTrailingZeros(halfSize)
    private val bitReversed = IntArray(halfSize) { Integer.reverse(it) ushr (Int.SIZE_BITS - halfBitCount) }
    private val magnitudes = FloatArray(halfSize)
    private val compressed = FloatArray(halfSize)
    private val last = FloatArray(halfSize)
    private val bands = arrayOf(
        Band(60, 250, -44, -20), Band(250, 800, -46, -26),
        Band(800, 2500, -62, -36), Band(2500, 8000, -72, -50),
        Band(40, 120, -44, -18), Band(120, 300, -44, -20), Band(300, 800, -46, -26),
        Band(800, 2000, -60, -34), Band(2000, 5000, -68, -44), Band(5000, 12000, -76, -54),
    )
    private val onset = Array(4) { SpectrumOnsetDetector() }
    private var rate = 44100
    private var maxUsedBin = halfSize - 1
    private var onsetMinBin = 1
    private var onsetMaxBin = halfSize - 1
    private var cachedHop = -1
    private var cachedRate = -1
    private var cachedDt = 0f
    private var cachedAttack = 0f
    private var cachedRelease = 0f
    private var cachedRise = 0f
    private var cachedFall = 0f
    var bass = 0f
        private set
    var melody = 0f
        private set

    private class Band(val low: Int, val high: Int, val floor: Int, val ceiling: Int) {
        var first = 0
        var end = 0
        var lower = 0f
        var upper = 0f
        var level = 0f
    }

    fun reset(sampleRate: Int) {
        rate = sampleRate.coerceAtLeast(1)
        val width = rate.toFloat() / size
        var maxBin = 0
        var oMin = halfSize
        var oMax = 0
        for ((i, band) in bands.withIndex()) {
            band.first = (band.low / width).toInt().coerceAtLeast(1)
            band.end = (band.high / width).toInt().coerceAtMost(halfSize - 1)
            band.lower = band.floor.toFloat()
            band.upper = band.ceiling.toFloat()
            band.level = 0f
            if (band.first <= band.end) {
                if (band.end > maxBin) maxBin = band.end
                if (i < onset.size) {
                    if (band.first < oMin) oMin = band.first
                    if (band.end > oMax) oMax = band.end
                }
            }
        }
        maxUsedBin = maxBin
        onsetMinBin = oMin
        onsetMaxBin = oMax
        cachedRate = -1
        last.fill(0f)
        onset.forEach { it.reset() }
        bass = 0f
        melody = 0f
    }

    fun analyze(samples: FloatArray, hop: Int): FloatArray {
        packAndFftHalf(samples)
        unpackActiveBins()

        if (cachedHop != hop || cachedRate != rate) {
            cachedHop = hop
            cachedRate = rate
            val dt = hop.toFloat() / rate
            cachedDt = dt
            cachedAttack = fluidResponse(dt, .03f)
            cachedRelease = fluidResponse(dt, .16f)
            cachedRise = fluidResponse(dt, .15f)
            cachedFall = fluidResponse(dt, .5f)
        }
        val dt = cachedDt
        val attack = cachedAttack
        val release = cachedRelease
        val rise = cachedRise
        val fall = cachedFall
        bass = 0f
        melody = 0f
        val magArr = magnitudes
        val compArr = compressed
        val lastArr = last
        for ((i, band) in bands.withIndex()) {
            if (band.first > band.end) continue
            var mean = 0f
            var flux = 0f
            if (i < onset.size) {
                for (bin in band.first..band.end) {
                    mean += magArr[bin]
                    val diff = compArr[bin] - lastArr[bin]
                    if (diff > 0f) flux += diff
                }
            } else {
                for (bin in band.first..band.end) {
                    mean += magArr[bin]
                }
            }
            val bins = band.end - band.first + 1
            val db = 20f * log10((mean / bins).coerceAtLeast(1e-9f))
            if (i < onset.size) {
                val peak = onset[i].advance(flux / bins, db > -70f, dt)
                if (i == 0) bass = peak
                if (i == 1 || i == 2) melody = maxOf(melody, peak)
            }
            if (db > -95f) {
                band.upper += if (db > band.upper) (db - band.upper) * rise else -dt
                band.lower += if (db < band.lower) (db - band.lower) * fall else dt
                if (band.upper - band.lower > 42f) band.lower = band.upper - 42f
                if (band.upper - band.lower < 6f) {
                    val center = (band.upper + band.lower) * .5f
                    band.upper = center + 3f
                    band.lower = center - 3f
                }
            }
            val target = if (band.upper > -70f) ((db - band.lower) / (band.upper - band.lower)).coerceIn(0f, 1f) else 0f
            band.level += (target - band.level) * if (target > band.level) attack else release
        }
        val oMin = onsetMinBin
        val oMax = onsetMaxBin
        if (oMin <= oMax) {
            compArr.copyInto(lastArr, destinationOffset = oMin, startIndex = oMin, endIndex = oMax + 1)
        }
        return FloatArray(PLAYBACK_BANDS) { bands[it + onset.size].level }
    }

    private fun packAndFftHalf(samples: FloatArray) {
        val m = halfSize
        val rev = bitReversed
        val win = window
        val reArr = real
        val imArr = imaginary
        val cosArr = cosine
        val sinArr = sine

        for (k in 0 until m) {
            val reversed = rev[k]
            val idx = k shl 1
            reArr[reversed] = samples[idx] * win[idx]
            imArr[reversed] = samples[idx + 1] * win[idx + 1]
        }

        // Stage 1 (width = 2): twiddle = (1, 0)
        var s = 0
        while (s < m) {
            val lRe = reArr[s]; val lIm = imArr[s]
            val rRe = reArr[s + 1]; val rIm = imArr[s + 1]
            reArr[s] = lRe + rRe; imArr[s] = lIm + rIm
            reArr[s + 1] = lRe - rRe; imArr[s + 1] = lIm - rIm
            s += 2
        }

        // Stage 2 (width = 4): twiddles = (1, 0) and (0, -1)
        s = 0
        while (s < m) {
            val a0r = reArr[s]; val a0i = imArr[s]
            val a1r = reArr[s + 1]; val a1i = imArr[s + 1]
            val a2r = reArr[s + 2]; val a2i = imArr[s + 2]
            val a3r = reArr[s + 3]; val a3i = imArr[s + 3]
            reArr[s] = a0r + a2r; imArr[s] = a0i + a2i
            reArr[s + 2] = a0r - a2r; imArr[s + 2] = a0i - a2i
            reArr[s + 1] = a1r + a3i; imArr[s + 1] = a1i - a3r
            reArr[s + 3] = a1r - a3i; imArr[s + 3] = a1i + a3r
            s += 4
        }

        var width = 8
        while (width <= m) {
            val half = width ushr 1
            val phaseStep = size / width
            var start = 0
            while (start < m) {
                val l0r = reArr[start]; val l0i = imArr[start]
                val r0r = reArr[start + half]; val r0i = imArr[start + half]
                reArr[start] = l0r + r0r; imArr[start] = l0i + r0i
                reArr[start + half] = l0r - r0r; imArr[start + half] = l0i - r0i
                var phase = phaseStep
                for (offset in 1 until half) {
                    val left = start + offset
                    val right = left + half
                    val c = cosArr[phase]
                    val sn = sinArr[phase]
                    phase += phaseStep
                    val rRe = reArr[right]
                    val rIm = imArr[right]
                    val re = rRe * c - rIm * sn
                    val im = rRe * sn + rIm * c
                    val lRe = reArr[left]
                    val lIm = imArr[left]
                    reArr[right] = lRe - re
                    imArr[right] = lIm - im
                    reArr[left] = lRe + re
                    imArr[left] = lIm + im
                }
                start += width
            }
            width = width shl 1
        }
    }

    private fun unpackActiveBins() {
        val m = halfSize
        val q = quarterSize
        val invSize = 1f / size
        val maxBin = maxUsedBin
        val oMin = onsetMinBin
        val oMax = onsetMaxBin
        val reArr = real
        val imArr = imaginary
        val cosArr = cosine
        val sinArr = sine
        val magArr = magnitudes
        val compArr = compressed
        for (k in 1 until q) {
            val mk = m - k
            val needK = k <= maxBin
            val needMk = mk <= maxBin
            if (!needK && !needMk) continue
            val zkr = reArr[k]; val zki = imArr[k]
            val zmkr = reArr[mk]; val zmki = imArr[mk]
            val er = (zkr + zmkr) * .5f
            val ei = (zki - zmki) * .5f
            val or_ = (zki + zmki) * .5f
            val oi = (zmkr - zkr) * .5f
            val c = cosArr[k]; val sn = sinArr[k]
            val tr = or_ * c - oi * sn
            val ti = or_ * sn + oi * c
            if (needK) {
                val xr = er + tr; val xi = ei + ti
                val mag = sqrt(xr * xr + xi * xi) * invSize
                magArr[k] = mag
                if (k in oMin..oMax) compArr[k] = ln1p(mag * 1000f)
            }
            if (needMk) {
                val xr = er - tr; val xi = ti - ei
                val mag = sqrt(xr * xr + xi * xi) * invSize
                magArr[mk] = mag
                if (mk in oMin..oMax) compArr[mk] = ln1p(mag * 1000f)
            }
        }
        if (q <= maxBin) {
            val xr = reArr[q]; val xi = -imArr[q]
            val mag = sqrt(xr * xr + xi * xi) * invSize
            magArr[q] = mag
            if (q in oMin..oMax) compArr[q] = ln1p(mag * 1000f)
        }
    }
}

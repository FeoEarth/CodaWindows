// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import kotlin.math.*

internal const val MIX_RATE = 22050

internal data class Loudness(val duration: Double, val lufs: Double?, val peak: Double?) {
    fun trim(enabled: Boolean): Double {
        if (!enabled || lufs == null) return 0.0
        return min((-11 - lufs).coerceIn(-12.0, 3.0), max(0.0, -4 - (peak ?: 0.0)))
    }
}

private class KFilter(shelf: Boolean, rate: Int) {
    private val k = tan(PI * (if (shelf) 1681.974450955533 else 38.13547087602444) / rate)
    private val d = k / (if (shelf) .7071752369554196 else .5003270373238773)
    private val v = 10.0.pow(3.999843853973347 / 20)
    private val z = 1 + d + k * k
    private val b0 = if (shelf) (v + v.pow(.4996667741545416) * d + k * k) / z else 1.0
    private val b1 = if (shelf) 2 * (k * k - v) / z else -2.0
    private val b2 = if (shelf) (v - v.pow(.4996667741545416) * d + k * k) / z else 1.0
    private val a1 = 2 * (k * k - 1) / z
    private val a2 = (1 - d + k * k) / z
    private var u = 0.0
    private var w = 0.0

    fun feed(x: Double): Double {
        val y = b0 * x + u
        u = b1 * x - a1 * y + w
        w = b2 * x - a2 * y
        return y
    }
}

// K-weight and meter the original samples. Decimation can cancel the highest bands
// and hide peaks, even when the two channels are identical.
internal class MixLevels(private val rate: Int, private val stereo: Boolean) {
    private val shelf = KFilter(true, rate)
    private val hp = KFilter(false, rate)
    private val sideShelf = KFilter(true, rate)
    private val sideHp = KFilter(false, rate)
    // The live meter consumes at most 14 seconds, in 100 ms windows.
    // Do not box powers or build intermediate lists on the audio thread.
    private val power = DoubleArray(140)
    private var measured = 0
    val complete get() = measured == power.size
    private var samples = 0
    private var block = 0
    private var phase = 0
    private var weighted = 0.0
    var peak = 0.0
        private set

    fun feed(x: Double, difference: Double = 0.0) {
        if (complete) return
        val y = hp.feed(shelf.feed(x))
        val z = if (stereo) sideHp.feed(sideShelf.feed(difference)) else 0.0
        weighted += y * y + z * z
        peak = max(peak, abs(x) + abs(difference))
        block++
        phase += 10
        if (phase >= rate) {
            power[measured++] = weighted / block
            weighted = 0.0
            block = 0
            phase -= rate
        }
        samples++
    }

    fun finish() = Loudness(samples.toDouble() / rate, loudness(), peak.takeIf { it > 0 }?.let { 20 * log10(it) })

    fun loudness(): Double? {
        fun db(p: Double) = -.691 + 10 * log10(2 * p)
        fun gated(threshold: Double): Double {
            var sum = 0.0
            var count = 0
            for (i in 3 until measured) {
                val p = (power[i] + power[i - 1] + power[i - 2] + power[i - 3]) / 4
                if (p > threshold && db(p) > -70) {
                    sum += p
                    count++
                }
            }
            return if (count == 0) 0.0 else sum / count
        }
        val absolute = gated(0.0)
        return if (absolute == 0.0) null else db(gated(absolute / 10))
    }
}

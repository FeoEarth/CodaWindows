// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import kotlin.math.*

internal data class MixFrame(
    val level: Double = 1.0,
    val speed: Double = 1.0,
    val gain: Double = 0.0,
    val low: Double = 0.0,
    val mid: Double = 0.0,
    val high: Double = 0.0,
)

// RBJ parametric EQ, bandwidth 1.4 octaves as in Coda AudioPlaybackDeck. State is confined to the audio renderer.
internal class MixFilter {
    private val u = DoubleArray(2)
    private val v = DoubleArray(2)
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0

    fun configure(rate: Int, hz: Double, db: Double) {
        val w = 2 * PI * min(rate * .45, hz) / rate
        val c = cos(w)
        val s = sin(w)
        val a = 10.0.pow(db / 40)
        val alpha = s * sinh(ln(2.0) * .7 * w / s)
        val scale = 1 + alpha / a
        b0 = (1 + alpha * a) / scale
        b1 = -2 * c / scale
        b2 = (1 - alpha * a) / scale
        a1 = b1
        a2 = (1 - alpha / a) / scale
    }

    fun sample(x: Double, ch: Int): Double {
        val y = b0 * x + u[ch]
        u[ch] = b1 * x - a1 * y + v[ch]
        v[ch] = b2 * x - a2 * y
        return y
    }
}

internal fun mixHeadroom(
    a: MixFrame,
    b: MixFrame,
    peakA: Double?,
    peakB: Double?,
    trimA: Double,
    trimB: Double,
): Double {
    // The per-deck PCM limiter remains active. Don't attenuate the entire
    // equal-power envelope based on a hypothetical full-scale source.
    if (peakA == null || peakB == null) return 0.0
    fun peak(f: MixFrame, db: Double, trim: Double) =
        f.level * 10.0.pow((db + trim + f.gain) / 20)
    val sum = peak(a, peakA, trimA) + peak(b, peakB, trimB)
    return if (sum > 0) min(0.0, -1 - 20 * log10(sum)) else 0.0
}

/** Shared linked-stereo limiter at the final summing point. */
internal class Limiter {
    private var gain = 1.0
    private val ceiling = 10.0.pow(-1.0 / 20)
    private val release = exp(-1.0 / (RATE * .050))

    fun apply(pcm: FloatArray, frames: Int, volume: Float) {
        var i = 0
        while (i < frames * 2) {
            val end = min(frames * 2, i + 2 * RATE / 1000)
            var peak = ceiling
            for (j in i until end) peak = max(peak, abs(pcm[j].toDouble()))
            val target = ceiling / peak
            val slope = min(0.0, 2 * (target - gain) / (end - i))
            while (i < end) {
                val now = max(ceiling, max(abs(pcm[i]), abs(pcm[i+1])).toDouble())
                gain = min(ceiling / now, if (slope < 0) max(target, gain + slope)
                    else min(target, 1 - (1 - gain) * release))
                pcm[i] *= (gain * volume).toFloat()
                pcm[i+1] *= (gain * volume).toFloat()
                i += 2
            }
        }
    }
}

// SPDX-License-Identifier: GPL-3.0-only
// MeloX 8dc11423 / Coda v0.1.6. See native/playback/licenses/BeatNet.md.
package coda.playback

import kotlin.math.*

/** The JNI entry is lazy: fixed fades and loudness never load the network. */
internal object BeatNetNative {
    init {
        System.loadLibrary("coda-playback")
    }

    external fun window(weights: ByteArray, samples: FloatArray, output: FloatArray)
}

internal class BeatNet {
    private val weights by lazy { requireNotNull(javaClass.getResourceAsStream("/playback/beatnet.fp16")).use { it.readBytes() } }

    fun analyze(samples: FloatArray, start: Double): MixAnalysis {
        if (Thread.interrupted()) throw InterruptedException()
        val offset = 1600 * 8
        val output = FloatArray(offset + 5)
        try {
            BeatNetNative.window(weights, samples, output)
        } catch (e: LinkageError) {
            throw java.io.IOException("BeatNet unavailable", e)
        }
        if (Thread.interrupted()) throw InterruptedException()
        require(output.all { it.isFinite() })
        fun plane(index: Int) = output.copyOfRange(index * 1600, (index + 1) * 1600)
        val beat = plane(6)
        val down = plane(7)
        val grid = BeatNetTemporalDecoder.decode(beat, down, start)
        val empty = beat.none { it > 0 } && down.none { it > 0 }
        return MixAnalysis(32.0, grid.bpm, grid.confidence, grid.beats, grid.downbeats,
            plane(0), plane(1), plane(2), plane(3), plane(4), plane(5), start,
            zeroSegments = if (empty) 1 else 0, beatActivations = beat, downbeatActivations = down,
            statistics = BeatNetStatistics(output[offset], output[offset + 1], output[offset + 2].toInt(),
                output[offset + 3].toInt(), output[offset + 4].toInt()))
    }
}

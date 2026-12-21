// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import java.io.File
import java.io.InputStream
import java.nio.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlin.math.*

/** Keep the native model's 32-second window, converting one second of PCM at a time. */
internal class AnalysisWindow {
    val samples = FloatArray(MIX_RATE * 32)
    private val bytes = ByteArray(MIX_RATE * Float.SIZE_BYTES)
    private val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

    fun read(input: InputStream): Int {
        var size = 0
        while (size < samples.size) {
            val n = readPcm(input, bytes, Float.SIZE_BYTES) / Float.SIZE_BYTES
            view.position(0).get(samples, size, n)
            size += n
            if (n < view.capacity()) break
        }
        if (size > 0) samples.fill(0f, size)
        return size
    }
}

/** One model worker per player. Cache only complete, revision-bound results. */
internal class Analysis(private val decoder: Decoder) {
    private val lock = Mutex()
    private val model = BeatNet()
    private val cache = LinkedHashMap<List<Any>, MixAnalysis>(16, .75f, true)

    suspend fun analyze(deck: Deck, stream: Stream, scratch: Lazy<AnalysisWindow>): MixAnalysis = lock.withLock {
        val duration = deck.durationMs / 1000.0
        require(duration in 1.0..3600.0)
        val key = if (stream.url.startsWith("http://")) {
            listOf(deck.item.song.key, deck.selection, stream.provider, stream.quality, stream.format, stream.preview, stream.durationMs)
        } else {
            val path = File(stream.url)
            listOf(deck.item.song.key, deck.selection, stream.url, path.length(), path.lastModified())
        }
        cache[key]?.let { return it }
        val analysis = decoder.decode(stream, 0, analysis = true) { input ->
            val window = scratch.value
            val windows = ArrayList<MixAnalysis>()
            var frames = 0
            while (true) {
                val n = window.read(input)
                if (n == 0) break
                frames += n
                require(frames <= MIX_RATE * 3600)
                windows += model.analyze(window.samples, windows.size * 32.0)
            }
            val measured = frames.toDouble() / MIX_RATE
            require(abs(measured - duration) <= max(1.5, .01 * duration))
            mergeBeatNet(windows, measured)
        }
        val limit = 4 * 1024 * 1024
        if (analysis.energy.size * 40 <= limit) {
            cache[key] = analysis
            while (cache.values.sumOf { it.energy.size * 40 } > limit)
                cache.remove(cache.keys.first())
        }
        analysis
    }
}

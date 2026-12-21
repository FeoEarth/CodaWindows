// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import java.io.InputStream

/** Like Android PlaybackMediaEvidence, this describes the demuxed input, never the output PCM. */
internal data class InputFormat(
    val codec: String, val rate: Int, val layout: String, val bits: Int?,
    val kbps: Int?, val estimated: Boolean, val durationMs: Long,
) {
    val label = listOfNotNull(
        if (codec.startsWith("pcm_")) "PCM" else codec.uppercase(),
        bits?.let { "${it}bit" },
        (rate / 1000.0).toString().removeSuffix(".0") + "kHz",
        kbps?.let { (if (estimated) "≈" else "") + "${it}kb/s" },
    ).joinToString(" · ")
}

private val audio = Regex("""^  Stream #0:[0-9]+[^:]{0,80}: Audio: ([a-zA-Z0-9_]{1,32})[^\n]*?, ([0-9]{3,7}) Hz, ([^,]{1,48}), (.*)$""")
private val bitrate = Regex("""\b([0-9]{1,7}) kb/s""")
private val time = Regex("""^  Duration: (\d{2,3}):(\d{2}):(\d{2})\.(\d{2})""")
private val depth = Regex("""\((\d{1,2}) bit\)""")
private val integer = Regex("""^s(16|32)(p?)(?:,|$)""")
private val pcm = Regex("""pcm_[sfu](8|16|24|32|64)""")

/**
 * FFmpeg probes the actual media during the same open used for playback. Avoid a second
 * authorized request. Drain stderr throughout, retaining no free-form text or URLs.
 */
internal fun inspectInput(input: InputStream, emit: (InputFormat) -> Unit) {
    val line = StringBuilder()
    var reading = false
    var ms = 0L
    var overall: Int? = null
    fun kbps(text: String) = bitrate.find(text)?.groupValues?.get(1)?.toInt()?.takeIf { it > 0 }
    fun consume(value: String): Boolean {
        if (value.startsWith("Input #0,")) reading = true
        if (!reading) return false
        if (value.startsWith("Stream mapping:") || value.startsWith("Output #")) return true
        if (value.startsWith("  Duration:")) {
            overall = kbps(value)
            time.find(value)?.destructured?.let { (h, m, s, f) ->
                ms = ((h.toLong() * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + f.toLong() * 10
            }
        }
        val (codec, rate, layout, info) = audio.matchEntire(value)?.destructured ?: return false
        val bits = pcm.find(codec)?.groupValues?.get(1)?.toInt()
            ?: depth.find(info)?.groupValues?.get(1)?.toInt()
            ?: integer.find(info)?.groupValues?.get(1)?.toInt()?.takeIf { codec in listOf("alac", "flac", "ape", "tak", "wavpack") }
        val reported = kbps(info)
        emit(InputFormat(codec, rate.toInt(), layout, bits, reported ?: overall, reported == null, ms))
        return true
    }

    val bytes = ByteArray(4096)
    while (true) {
        val count = input.read(bytes)
        if (count < 0) return
        for (i in 0 until count) {
            val c = bytes[i].toInt().toChar()
            if (c == '\n' || c == '\r') {
                val finished = consume(line.toString())
                line.setLength(0)
                if (finished) {
                    while (input.read(bytes) >= 0) { /* discard remaining diagnostics */ }
                    return
                }
            } else if (line.length < 1024) line.append(c)
        }
    }
}

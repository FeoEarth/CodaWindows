// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import kotlin.math.roundToInt

enum class OutputMode {
    Standard, Exclusive, Direct;

    internal val exclusive get() = this != Standard
}

/** Mode is a preference. A device format is present only while a sink is actually open. */
data class AudioRoute(val mode: OutputMode = OutputMode.Standard, val deviceFormat: String? = null)

// The codes are shared with native/playback/wasapi.cpp. In a wider PCM
// container the valid bits are always most significant (WAVEFORMATEXTENSIBLE).
internal enum class PcmEncoding(val code: Int, val bytes: Int, val label: String) {
    Float32(-32, 4, "Float32"),
    Pcm32(32, 4, "PCM 32 bit"),
    Pcm24In32(2432, 4, "PCM 24/32 bit"),
    Pcm24(24, 3, "PCM 24 bit"),
    Pcm16(16, 2, "PCM 16 bit"),
}

internal data class PcmFormat(
    val rate: Int, val channels: Int, val mask: Int, val encoding: PcmEncoding,
) {
    init {
        require(rate in 8000..768000 && channels in 1..8)
        require(mask in 1..0x3ffff && mask.countOneBits() == channels)
    }

    val stride = channels * encoding.bytes
    val label = (rate / 1000.0).toString().removeSuffix(".0") +
        " kHz · ${encoding.label} · $channels 声道"

    /** Reject any loss of precision. No fallback between float and integer PCM. */
    fun encodings(mode: OutputMode): List<PcmEncoding> = when (mode) {
        OutputMode.Standard -> listOf(PcmEncoding.Float32)
        OutputMode.Exclusive -> PcmEncoding.entries
        OutputMode.Direct -> when (encoding) {
            PcmEncoding.Float32, PcmEncoding.Pcm32 -> listOf(encoding)
            PcmEncoding.Pcm24, PcmEncoding.Pcm24In32 ->
                listOf(PcmEncoding.Pcm24, PcmEncoding.Pcm24In32, PcmEncoding.Pcm32)
            PcmEncoding.Pcm16 -> listOf(PcmEncoding.Pcm16, PcmEncoding.Pcm24, PcmEncoding.Pcm24In32, PcmEncoding.Pcm32)
        }
    }

    companion object {
        val mixer = PcmFormat(RATE, 2, 3, PcmEncoding.Float32)
    }
}

internal interface ExclusiveOutput : Output {
    val format: PcmFormat
    val activeEndpoint: String
    fun writeDirect(bytes: ByteArray, frames: Int)
}

internal class UnsupportedAudio(val hint: String) : Exception(hint)

internal fun openExclusive(endpoint: String?, mode: OutputMode, format: PcmFormat): ExclusiveOutput {
    if (!windows) throw UnsupportedAudio("独占输出需要 Windows WASAPI，请切回标准模式")
    return WindowsOutput(endpoint, mode, format)
}

// Quantization is used only for the processed exclusive path. Never feed the
// direct path through a gain, limiter, float conversion or a dither stage.
internal fun encodeProcessed(samples: FloatArray, size: Int, encoding: PcmEncoding, target: ByteArray) {
    val shift = when (encoding) {
        PcmEncoding.Pcm16 -> 16
        PcmEncoding.Pcm24, PcmEncoding.Pcm24In32 -> 8
        PcmEncoding.Pcm32 -> 0
        PcmEncoding.Float32 -> error("Float32 uses the float writer")
    }
    val scale = (1L shl (31 - shift)).toDouble()
    val max = ((1L shl (31 - shift)) - 1).toInt()
    var at = 0
    for (i in 0 until size) {
        val sample = (samples[i].coerceIn(-1f, 1f) * scale).roundToInt().coerceAtMost(max) shl shift
        at = target.putPcm(at, sample, encoding.bytes)
    }
}

/** Copy the high bytes of a left-aligned PCM sample in little-endian order. */
internal fun ByteArray.putPcm(offset: Int, value: Int, bytes: Int): Int {
    var at = offset
    if (bytes == 4) this[at++] = value.toByte()
    if (bytes >= 3) this[at++] = (value ushr 8).toByte()
    this[at++] = (value ushr 16).toByte()
    this[at++] = (value ushr 24).toByte()
    return at
}

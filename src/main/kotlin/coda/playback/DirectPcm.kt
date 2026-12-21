// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue

private const val UNSUPPORTED = "无法保证这首歌的原始精度，请切换到标准或高品质独占模式"
private fun exact(condition: Boolean) {
    if (!condition) throw UnsupportedAudio(UNSUPPORTED)
}

/** Parse only the bounded, metadata-free F64 WAV produced by our own FFmpeg.
 * The binary header is independent of the input diagnostic and must agree with it.
 * No path, URL, tag or diagnostic text is retained here. */
internal fun directFormat(input: InputStream, source: InputFormat): PcmFormat {
    val header = DataInputStream(input)
    fun short() = java.lang.Short.reverseBytes(header.readShort()).toInt() and 0xffff
    fun int() = Integer.reverseBytes(header.readInt())
    exact(header.readInt() == 0x52494646 && int() == -1) // RIFF, unknown pipe size
    exact(header.readInt() == 0x57415645 && header.readInt() == 0x666d7420) // WAVE, fmt
    val length = int()
    val tag = short()
    val channels = short()
    val rate = int()
    exact(rate == source.rate && rate in 8000..768000 && channels in 1..8)
    exact(int() == rate * channels * 8 && short() == channels * 8 && short() == 64)
    val mask = when {
        length == 40 && tag == 0xfffe -> {
            exact(short() == 22 && short() == 64)
            val speakers = int()
            // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT
            exact(int() == 3 && header.readInt() == 0x00001000 && header.readLong() == 0x800000aa00389b71UL.toLong())
            speakers
        }
        (length == 16 || length == 18) && tag == 3 && channels <= 2 -> {
            if (length == 18) exact(short() == 0)
            if (channels == 1) 4 else 3
        }
        else -> throw UnsupportedAudio(UNSUPPORTED)
    }
    exact(mask in 1..0x3ffff && mask.countOneBits() == channels)
    exact(header.readInt() == 0x64617461 && int() == -1) // data
    exact(mask == speakerMask(source.layout, channels))
    val encoding = when {
        source.codec.startsWith("dsd") || source.bits != null && source.bits > 32 -> throw UnsupportedAudio(UNSUPPORTED)
        source.codec.startsWith("pcm_f32") -> PcmEncoding.Float32
        source.bits == null -> PcmEncoding.Float32
        source.bits in 1..16 -> PcmEncoding.Pcm16
        source.bits in 17..24 -> PcmEncoding.Pcm24
        source.bits in 25..32 -> PcmEncoding.Pcm32
        else -> throw UnsupportedAudio(UNSUPPORTED)
    }
    return PcmFormat(rate, channels, mask, encoding)
}

// Named layouts from the bundled FFmpeg 9.1. Equal channel counts alone
// cannot distinguish rear, side, wide or height speakers.
private fun speakerMask(layout: String, channels: Int): Int =
    when (layout) {
        "mono" -> 0x4
        "stereo" -> 0x3
        "2.1" -> 0xb
        "3.0" -> 0x7
        "3.0(back)" -> 0x103
        "3.1" -> 0xf
        "4.0" -> 0x107
        "quad" -> 0x33
        "quad(side)" -> 0x603
        "4.1" -> 0x10f
        "5.0" -> 0x37
        "5.0(side)" -> 0x607
        "5.1" -> 0x3f
        "5.1(side)" -> 0x60f
        "6.0" -> 0x707
        "6.0(front)" -> 0x6c3
        "3.1.2" -> 0x500f
        "hexagonal" -> 0x137
        "6.1" -> 0x70f
        "6.1(back)" -> 0x13f
        "6.1(front)" -> 0x6cb
        "7.0" -> 0x637
        "7.0(front)" -> 0x6c7
        "7.1" -> 0x63f
        "7.1(wide)" -> 0xff
        "7.1(wide-side)" -> 0x6cf
        "5.1.2" -> 0x560f
        "5.1.2(back)" -> 0x503f
        "octagonal" -> 0x737
        "cube" -> 0x2d033
        else -> {
            // A custom layout is usable only in WAVEFORMATEXTENSIBLE order.
            val prefix = "$channels channels ("
            exact(layout.startsWith(prefix) && layout.endsWith(')'))
            val order = listOf("FL","FR","FC","LFE","BL","BR","FLC","FRC","BC","SL","SR",
                "TC","TFL","TFC","TFR","TBL","TBC","TBR")
            var result = 0
            for (name in layout.substring(prefix.length, layout.lastIndex).split('+')) {
                val bit = order.indexOf(name)
                exact(bit >= 0 && (1 shl bit) > result)
                result = result or (1 shl bit)
            }
            result
        }
    }

// Double precision represents every signed 32-bit integer divided by 2^31
// and every finite Float32 exactly. Reject any non-reversible conversion.
// Integer PCM remains left-aligned so a wider device only adds zero padding.
internal fun exactSample(value: Double, encoding: PcmEncoding): Int {
    if (encoding == PcmEncoding.Float32) {
        val single = value.toFloat()
        exact(single.isFinite() && single.toDouble() == value)
        return single.toRawBits()
    }
    val scaled = value * 2147483648.0
    val integer = scaled.toInt()
    exact(scaled == integer.toDouble())
    if (encoding == PcmEncoding.Pcm16) exact(integer and 0xffff == 0)
    if (encoding == PcmEncoding.Pcm24 || encoding == PcmEncoding.Pcm24In32) exact(integer and 0xff == 0)
    return integer
}

/** One producer, one device thread. The producer allocates the two scratch
 * buffers and recycles full blocks. Constrain the FIFO by time AND bytes. */
internal class DirectPcm(val format: PcmFormat) {
    private val channels = format.channels
    private val blockSamples = minOf(format.rate / 50, 32768 / channels) * channels
    private val depth = minOf(60, (2 * 1024 * 1024) / (blockSamples * Int.SIZE_BYTES))
    private val fifo = ArrayBlockingQueue<IntArray>(depth)
    private val free = ArrayBlockingQueue<IntArray>(depth + 2)
    private var block: IntArray? = null
    private var offset = 0
    private val bytes = ByteArray(minOf(format.rate / 100 * channels, blockSamples) * 4)
    private var clockFrames = 0L
    val elapsedMs get() = clockFrames * 1000L / format.rate
    val buffered get() = block != null || fifo.isNotEmpty()

    fun read(input: InputStream, first: () -> Unit): Boolean {
        // The current format is known only now. Prepare up to 80 ms, with
        // a 128 KiB cap even for high-rate multichannel material.
        repeat(minOf(4, 32768 / blockSamples)) { free.offer(IntArray(blockSamples)) }
        val raw = ByteArray(blockSamples * 8)
        val doubles = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer()
        var started = false
        while (true) {
            val count = readPcm(input, raw, channels * 8) / 8
            if (count == 0) return started
            val pcm = if (count == blockSamples) free.poll() ?: IntArray(count) else IntArray(count)
            for (i in 0 until count) pcm[i] = exactSample(doubles.get(i), format.encoding)
            if (!started) {
                first()
                started = true
            }
            fifo.put(pcm)
        }
    }

    fun write(sink: ExclusiveOutput, limit: Int): Int {
        val src = block ?: fifo.poll()?.also { block = it } ?: return 0
        val count = minOf(limit, (src.size - offset) / channels)
        val width = sink.format.encoding.bytes
        var at = 0
        val end = offset + count * channels
        for (i in offset until end) at = bytes.putPcm(at, src[i], width)
        sink.writeDirect(bytes, count)
        clockFrames += count
        if (end == src.size) {
            block = null
            offset = 0
            if (src.size == blockSamples) free.offer(src)
        } else offset = end
        return count
    }

    fun clear() {
        block = null
        fifo.clear()
        free.clear()
    }
}

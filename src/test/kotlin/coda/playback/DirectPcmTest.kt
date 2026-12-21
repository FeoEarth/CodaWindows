// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class DirectPcmTest {
    private val source = InputFormat("flac", 96000, "stereo", 24, null, false, 10000)

    private fun header() = ByteBuffer.allocate(68).order(LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(-1).put("WAVEfmt ".toByteArray()).putInt(40)
        .putShort(-2).putShort(2).putInt(96000).putInt(1536000).putShort(16).putShort(64)
        .putShort(22).putShort(64).putInt(3)
        .put(byteArrayOf(3,0,0,0,0,0,16,0,-128,0,0,-86,0,56,-101,113))
        .put("data".toByteArray()).putInt(-1).array()

    @Test fun requiresAgreementWithTheDecodedFormat() {
        val original = header()
        val wave = directFormat(original.inputStream(), source)
        assertEquals(96000, wave.rate)
        assertEquals(2, wave.channels)
        assertEquals(PcmEncoding.Pcm24, wave.encoding)
        assertEquals(listOf(PcmEncoding.Pcm24, PcmEncoding.Pcm24In32, PcmEncoding.Pcm32),
            wave.encodings(OutputMode.Direct))
        for (bad in listOf(source.copy(rate = 48000), source.copy(bits = 64), source.copy(layout = "mono"),
            source.copy(codec = "dsd_lsbf"), source.copy(layout = "5.1"))) {
            assertThrows(UnsupportedAudio::class.java) { directFormat(original.inputStream(), bad) }
        }
        for (at in listOf(0, 4, 8, 12, 16, 20, 22, 24, 28, 32, 34, 36, 38, 40, 44, 51, 59, 60, 64)) {
            val broken = original.copyOf()
            broken[at] = (broken[at].toInt() xor 1).toByte()
            assertThrows(UnsupportedAudio::class.java) { directFormat(broken.inputStream(), source) }
        }
        assertThrows(java.io.EOFException::class.java) { directFormat(ByteArrayInputStream(original,0,61), source) }
    }

    @Test fun matchingCountsDoNotAllowChangingTheSpeakerAssignment() {
        val stereo = header()
        ByteBuffer.wrap(stereo).order(LITTLE_ENDIAN).putInt(40,5)
        assertThrows(UnsupportedAudio::class.java) { directFormat(stereo.inputStream(),source) }
        val surround = ByteBuffer.wrap(header()).order(LITTLE_ENDIAN)
            .putShort(22,6).putInt(28,96000 * 48).putShort(32,48).putInt(40,0x60f).array()
        val side = directFormat(surround.inputStream(),source.copy(layout = "5.1(side)"))
        assertEquals(6,side.channels)
        assertEquals(0x60f,side.mask)
        assertThrows(UnsupportedAudio::class.java) { directFormat(surround.inputStream(), source.copy(layout = "5.1")) }
    }

    @Test fun wideHeightAndCustomLayoutsRequireTheExactSpeakerOrder() {
        fun read(layout: String, mask: Int): PcmFormat {
            val count = mask.countOneBits()
            val data = ByteBuffer.wrap(header()).order(LITTLE_ENDIAN)
                .putShort(22,count.toShort()).putInt(28,96000 * count * 8).putShort(32,(8 * count).toShort())
                .putInt(40,mask).array()
            return directFormat(data.inputStream(),source.copy(layout = layout))
        }
        val layouts = mapOf("7.1" to 0x63f, "7.1(wide)" to 0xff, "7.1(wide-side)" to 0x6cf,
            "5.1.2" to 0x560f, "5.1.2(back)" to 0x503f, "octagonal" to 0x737, "cube" to 0x2d033)
        for ((name, expected) in layouts) for (mask in layouts.values) {
            if (mask == expected) assertEquals(mask, read(name,mask).mask)
            else assertThrows(UnsupportedAudio::class.java) { read(name,mask) }
        }
        assertEquals(0x207,read("4 channels (FL+FR+FC+SL)",0x207).mask)
        for (name in listOf("4 channels (FR+FL+FC+SL)", "4 channels (FL+FR+FC+SL+SL)", "4 channels",
            "3 channels (FL+FR+FC+SL)", "4.0(unknown)", "4 channels (FL+FR+FC+XX)")) {
            assertThrows(UnsupportedAudio::class.java) { read(name,0x207) }
        }
    }

    @Test fun exactIntegerAndFloatTransportPreservesLowBitsAndSignedZero() {
        val random = Random(542)
        val target = ByteArray(4)
        val expected = ByteBuffer.allocate(4).order(LITTLE_ENDIAN)
        for (type in PcmEncoding.entries) {
            val shift = when (type) {
                PcmEncoding.Pcm16 -> 16
                PcmEncoding.Pcm24, PcmEncoding.Pcm24In32 -> 8
                else -> 0
            }
            val fixed = intArrayOf(Int.MIN_VALUE, Int.MAX_VALUE, -1, 0, 1, 0x00800001)
            repeat(5000) { i ->
                val sample = ((fixed.getOrNull(i) ?: random.nextInt()) shr shift) shl shift
                val value = if (type == PcmEncoding.Float32) Float.fromBits(sample).toDouble() else sample / 2147483648.0
                if (value.isFinite()) {
                    assertEquals(sample, exactSample(value, type))
                    assertEquals(type.bytes, target.putPcm(0, sample, type.bytes))
                    expected.putInt(0, sample)
                    for (at in 0 until type.bytes) assertEquals(expected.get(at + 4 - type.bytes), target[at])
                }
            }
            assertThrows(UnsupportedAudio::class.java) { exactSample(Double.NaN, type) }
            assertThrows(UnsupportedAudio::class.java) { exactSample(Double.POSITIVE_INFINITY, type) }
        }
        assertThrows(UnsupportedAudio::class.java) { exactSample(1.0 / 2147483648, PcmEncoding.Pcm24) }
        assertThrows(UnsupportedAudio::class.java) { exactSample(1.0 / 8388608, PcmEncoding.Pcm16) }
        assertThrows(UnsupportedAudio::class.java) { exactSample(1.0, PcmEncoding.Pcm32) }
        assertThrows(UnsupportedAudio::class.java) { exactSample(0.1, PcmEncoding.Float32) }
    }

    @Test fun exclusiveDspClipsOnlyAtTheIntegerBoundary() {
        val data = floatArrayOf(-1.25f,-1f,-.5f,0f,.5f,1f,1.25f)
        for (e in PcmEncoding.entries.filter { it != PcmEncoding.Float32 }) {
            val bytes = ByteArray(data.size * e.bytes)
            encodeProcessed(data, data.size, e, bytes)
            val values = intArrayOf(Int.MIN_VALUE,Int.MIN_VALUE,-1073741824,0,1073741824,
                if (e == PcmEncoding.Pcm24In32) 0x7fffff00 else Int.MAX_VALUE,
                if (e == PcmEncoding.Pcm24In32) 0x7fffff00 else Int.MAX_VALUE)
            for ((i, value) in values.withIndex()) {
                for (j in 0 until e.bytes) assertEquals((value shr (8 * (4 - e.bytes + j))).toByte(),bytes[i*e.bytes+j])
            }
        }
    }

    @Test fun outputReservesTrackTheDeviceRate() {
        for (rate in listOf(8000,22050,44100,48000,88200,96000,176400,192000,384000,768000)) {
            val reserve = OutputReserve()
            val interactive = OutputBuffer.Interactive
            assertEquals(rate * 60 / 1000, interactive.target(rate, rate))
            assertEquals(rate * 160 / 1000, OutputBuffer.Background.target(rate, rate))
            reserve.prepareForWindowChange()
            assertEquals(OutputBuffer.Quiet, reserve.target(interactive, true, 9, 0, rate = rate))
            assertEquals(OutputBuffer.Quiet, reserve.target(interactive, true, 8L + rate / 2, 0, rate = rate))
            assertEquals(interactive, reserve.target(interactive, true, 9L + rate / 2, 0, rate = rate))
            assertEquals(69, interactive.target(69, rate))
        }
    }

    @Test fun initialPaddingHasAnIndependentBoundAndDoesNotDelayShortClips() {
        val prime = OutputPrime()
        val rate = 44100
        assertFalse(prime.ready(882,2646,rate,false,10))
        assertFalse(prime.ready(882,2646,rate,false,32_000_009L))
        assertTrue(prime.ready(882,2646,rate,false,32_000_010L))
        prime.reset()
        assertFalse(prime.ready(882,2646,rate,false,90_000_010L))
        assertTrue(prime.ready(1,2646,rate,true,90_000_011L))
        assertTrue(prime.ready(280,280,rate,false,0))
        assertTrue(prime.ready(2646,7056,rate,false,0))
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmbeddedLyricTagsTest {
    private class Measured(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var fetched = 0
        override fun read(b: ByteArray, off: Int, len: Int) =
            super.read(b, off, minOf(len, 31)).also { if (it > 0) fetched += it }
        override fun read() = super.read().also { if (it >= 0) fetched++ }
    }

    private fun be(num: Int, size: Int = 4, shift: Int = 8) =
        ByteArray(size) { (num ushr (size - it - 1) * shift and ((1 shl shift) - 1)).toByte() }
    private fun id3(version: Int, body: ByteArray, flags: Int = 0) =
        "ID3".toByteArray() + byteArrayOf(version.toByte(), 0, flags.toByte()) + be(body.size, shift = 7) + body
    private fun frame(name: String, data: ByteArray, version: Int = 3): ByteArray {
        val size = if (version == 2) be(data.size, 3) else be(data.size, shift = if (version == 4) 7 else 8) + ByteArray(2)
        return name.toByteArray() + size + data
    }
    private val lyric = "[00:02.00]雾散了"
    private val uslt = byteArrayOf(3) + "eng\u0000$lyric".toByteArray()

    @Test fun unknownAndMp4SignaturesStopBeforeAudio() {
        for (magic in listOf("RIFF", "ftyp", "\u0000\u0000\u0000 ftyp", "ID3\u0005")) {
            val input = Measured(magic.toByteArray() + ByteArray(200_000))
            assertNull(EmbeddedLyricTags.readPrefix(input).text)
            assertTrue(input.fetched <= 10)
        }
    }

    @Test fun skipsCoverWithoutDroppingTagsOrReadingIntoAudio() {
        for (v in 2..4) {
            val body = frame(if (v == 2) "PIC" else "APIC", ByteArray(1_000_000), v) +
                frame(if (v == 2) "ULT" else "USLT", uslt, v) +
                frame(if (v == 2) "TT2" else "TIT2", byteArrayOf(3) + "乐曲".toByteArray(), v)
            val input = Measured(id3(v, body) + ByteArray(200_000))
            val result = EmbeddedLyricTags.readPrefix(input)
            assertEquals(lyric, result.text)
            assertEquals("乐曲", result.fields[LocalField.Title])
            assertTrue(input.fetched < 128)
        }
    }

    @Test fun honorsExtendedHeadersUnsynchronizationAndSyncText() {
        val sync = byteArrayOf(3, 101, 110, 103, 2, 1, 0) + "光\u0000".toByteArray() + be(1000)
        val frames = frame("USLT", uslt) + frame("SYLT", sync)
        assertEquals("[00:01.000]光", EmbeddedLyricTags.readPrefix(Measured(id3(3, be(6) + ByteArray(6) + frames, 64))).text)
        val escaped = frame("TIT2", byteArrayOf(0, -1)) + byteArrayOf(0) + frame("USLT", uslt)
        assertEquals(lyric, EmbeddedLyricTags.readPrefix(Measured(id3(3, escaped, 128))).text)
        val v4 = be(6, shift = 7) + ByteArray(2) + frame("USLT", uslt, 4)
        assertEquals(lyric, EmbeddedLyricTags.readPrefix(Measured(id3(4, v4, 64))).text)
    }

    private fun comments(vararg values: String): ByteArray {
        fun le(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
        var data = le(1) + byteArrayOf(97) + le(values.size)
        for (text in values) {
            val value = text.toByteArray()
            data += le(value.size) + value
        }
        return data
    }

    @Test fun flacFindsCommentsAfterLargeArtworkAndSkipsUnknownFields() {
        val tags = comments("METADATA_BLOCK_PICTURE=" + "X".repeat(700_000), "LYRICS=plain", "syncedlyrics=$lyric", "artist=歌手")
        val file = "fLaC".toByteArray() + byteArrayOf(6) + be(800_000, 3) + ByteArray(800_000) +
            byteArrayOf(0x84.toByte()) + be(tags.size, 3) + tags
        val input = Measured(file)
        val result = EmbeddedLyricTags.readPrefix(input)
        assertEquals(lyric, result.text)
        assertEquals("歌手", result.fields[LocalField.Artist])
        assertTrue(input.fetched < 256)
    }

    @Test fun oggCommentsCanSpanMultiplePagesAndPackets() {
        fun page(lengths: ByteArray, body: ByteArray) =
            "OggS".toByteArray() + ByteArray(22) + lengths.size.toByte() + lengths + body
        for (header in listOf("OpusTags", "\u0003vorbis")) {
            val packet = header.toByteArray() + comments("ENCODER=" + "a".repeat(256), "unsyncedlyrics=$lyric")
            val beginning = page(byteArrayOf(2, -1), byteArrayOf(55, 42) + packet.copyOf(255))
            val tail = page(byteArrayOf((packet.size - 255).toByte()), packet.copyOfRange(255, packet.size))
            assertEquals(lyric, EmbeddedLyricTags.readPrefix(Measured(beginning + tail)).text)
            assertNull(EmbeddedLyricTags.readPrefix(Measured(beginning + tail.copyOf(tail.size - 1))).text)
        }
    }

    @Test fun corruptAndOversizedMetadataCannotEscapePrefixOrUseAudioAsLyrics() {
        val oversized = id3(3, frame("APIC", ByteArray(2 * 1024 * 1024)) + frame("USLT", uslt))
        val truncated = id3(3, frame("USLT", uslt).dropLast(1).toByteArray())
        val afterTag = id3(3, byteArrayOf()) + frame("USLT", uslt)
        val badSize = id3(3, "USLT".toByteArray() + be(Int.MAX_VALUE) + ByteArray(12))
        for (file in listOf(oversized, truncated, afterTag, badSize)) {
            val input = Measured(file)
            assertNull(EmbeddedLyricTags.readPrefix(input).text)
            assertTrue(input.fetched <= 20)
        }
    }
}

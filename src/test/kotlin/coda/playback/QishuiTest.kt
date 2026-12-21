// SPDX-License-Identifier: AGPL-3.0-or-later
// Synthetic sample tables from FeoEarth/CodaAndroid QishuiStreamDecryptionTest.
package coda.playback

import java.io.*
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class QishuiTest {
    private val key = ByteArray(16) { (it * 17 + 3).toByte() }
    private class Fixture(val file: ByteArray, val header: ByteArray, val sampleCount: Int, val entryTypeAt: Int)
    private fun auth(): String {
        val text = "0" + key.joinToString("") { "%02x".format(it) }
        val data = ByteArray(text.length + 1)
        text.forEachIndexed { i, c ->
            val prior = when (i) { 0 -> 0xfa; 1 -> 0x55; else -> data[i - 1].toInt() }
            data[i+1] = ((c.code + 21 + i.countOneBits()) xor prior).toByte()
        }
        data[0] = (48 xor data[1].toInt() xor data[2].toInt()).toByte()
        return Base64.getEncoder().encodeToString(data)
    }

    @Test fun authorizedMp4KeepsOffsetsAndRejectsInvalidLayouts() {
        val folder = kotlin.io.path.createTempDirectory().toFile()
        try {
            val input = folder.resolve("file")
            val output = folder.resolve("decoded")
            val samples = plainSamples(8) + ByteArray(180001) { it.toByte() }
            for (iv in listOf(8, 16)) for (parts in listOf(false, true)) {
                val fixture = encryptedMp4(samples, iv, parts, mediaBeforeMovie = parts)
                input.writeBytes(fixture.file)
                decryptQishui(input, output, auth())
                val bytes = output.readBytes()
                assertEquals(fixture.file.size, bytes.size)
                assertEquals("mp4a", String(bytes, fixture.entryTypeAt, 4))
                var offset = indexOfAscii(bytes, "mdat") + 4
                for (sample in samples) {
                    assertArrayEquals(sample, bytes.copyOfRange(offset, offset + sample.size))
                    offset += sample.size
                }
            }
            val original = output.readBytes()
            input.writeBytes(encryptedMp4(samples, extraPayload = 1).file)
            assertThrows(IOException::class.java) { decryptQishui(input, output, auth()) }
            assertThrows(IOException::class.java) { decryptQishui(input, output, "?") }
            assertArrayEquals(original, output.readBytes())
            assertEquals(2, folder.listFiles()!!.size)
        } finally { folder.deleteRecursively() }
    }

    private fun plainSamples(count: Int): List<ByteArray> = List(count) { sample ->
        ByteArray(900 + (sample * 37) % 1_300) { index -> ((sample * 131 + index * 17) and 0xff).toByte() }
    }

    private fun encryptedMp4(
        samples: List<ByteArray>,
        ivLength: Int = 8,
        subsamples: Boolean = false,
        fixedSize: Boolean = false,
        extraPayload: Int = 0,
        boxBetweenMovieAndMedia: Boolean = false,
        mediaBeforeMovie: Boolean = false,
    ): Fixture {
        val entry = box("enca", ByteArray(28).apply {
            this[17] = 2
            this[19] = 16
        } + esdsBox() + box("sinf", box("frma", "mp4a".toByteArray()) + box("schi", box("tenc", ByteArray(24).apply {
            this[7] = ivLength.toByte()
        }))))
        val stsd = box("stsd", u32(0) + u32(1) + entry)
        val sizes = ByteArrayOutputStream().apply {
            write(u32(0))
            write(u32(if (fixedSize) samples.first().size else 0))
            write(u32(samples.size))
            if (!fixedSize) samples.forEach { write(u32(it.size)) }
        }.toByteArray()
        val sencPayload = ByteArrayOutputStream().apply {
            write(u32(if (subsamples) 2 else 0))
            write(u32(samples.size))
            samples.forEachIndexed { index, sample ->
                // `senc` stores only the declared IV bytes; the cipher counter block pads the rest.
                write(ivFor(index, ivLength).copyOf(ivLength))
                if (!subsamples) return@forEachIndexed
                write(u16(1))
                write(u16(4))
                write(u32(sample.size - 8))
            }
        }.toByteArray()
        val stbl = box("stbl", stsd + box("stsz", sizes) + box("senc", sencPayload))
        val mvhd = box("mvhd", ByteArray(24).apply {
            u32Into(this, 12, 1_000)
            u32Into(this, 16, 200_000)
        })
        val moov = box("moov", mvhd + box("trak", box("mdia", box("minf", stbl))))
        val payload = ByteArrayOutputStream().apply {
            samples.forEachIndexed { index, sample -> write(encryptSample(sample, index, ivLength, subsamples)) }
            write(ByteArray(extraPayload))
        }.toByteArray()
        val media = box("mdat", payload)
        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.US_ASCII))
        val spacer = if (boxBetweenMovieAndMedia) box("free", ByteArray(8)) else ByteArray(0)
        val file = if (mediaBeforeMovie) ftyp + media + moov + box("free", ByteArray(16))
        else ftyp + moov + spacer + media + box("free", ByteArray(16))
        val moovEnd = if (mediaBeforeMovie) file.size - 16 else ftyp.size + moov.size
        return Fixture(
            file = file,
            header = file.copyOfRange(0, minOf(file.size, moovEnd + 16)),
            sampleCount = samples.size,
            entryTypeAt = indexOfAscii(file, "enca"),
        )
    }

    private fun encryptSample(sample: ByteArray, index: Int, ivLength: Int, subsamples: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivFor(index, ivLength)))
        if (!subsamples) return cipher.doFinal(sample)
        // One declared run: four clear bytes, the rest protected, then four undeclared clear bytes.
        val cipherText = cipher.doFinal(sample.copyOfRange(4, sample.size - 4))
        return sample.copyOf().also { cipherText.copyInto(it, 4) }
    }

    private fun ivFor(index: Int, ivLength: Int) = ByteArray(16).apply {
        for (offset in 0 until ivLength) this[offset] = ((index * 31 + offset * 7 + 1) and 0xff).toByte()
    }

    private fun indexOfAscii(bytes: ByteArray, text: String): Int {
        val needle = text.toByteArray(Charsets.US_ASCII)
        for (start in 0..bytes.size - needle.size) {
            if ((0 until needle.size).all { bytes[start + it] == needle[it] }) return start
        }
        return -1
    }

    private fun box(type: String, payload: ByteArray): ByteArray =
        u32(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun u32(value: Int) = byteArrayOf(
        ((value ushr 24) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        (value and 0xff).toByte(),
    )

    private fun u16(value: Int) = byteArrayOf(((value ushr 8) and 0xff).toByte(), (value and 0xff).toByte())

    private fun u32Into(target: ByteArray, offset: Int, value: Int) = u32(value).copyInto(target, offset)

    private fun esdsBox(): ByteArray {
        val asc = byteArrayOf(((2 shl 3) or 2).toByte(), (2 shl 3).toByte())
        val dsi = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcd = byteArrayOf(0x04, (13 + dsi.size).toByte()) + ByteArray(13).apply {
            this[0] = 0x40
            this[1] = 0x15
        } + dsi
        val esd = byteArrayOf(0x03, (3 + dcd.size).toByte()) + byteArrayOf(0x00, 0x01, 0x00) + dcd
        return box("esds", ByteArray(4) + esd)
    }
}

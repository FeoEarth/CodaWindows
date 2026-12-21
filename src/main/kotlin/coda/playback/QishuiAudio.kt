// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda's QishuiAudio.swift and libresoda, with attribution in native/playback/licenses.
package coda.playback
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.nio.file.*
import java.nio.file.StandardCopyOption.*

/** Caller supplies an authorized resource and a plugin-issued playAuth for that resource. */
internal fun decryptQishui(input: File, output: File, playAuth: String) {
    require(input.canonicalFile != output.canonicalFile && playAuth.length <= 8192)
    val temp = Files.createTempFile(output.absoluteFile.parentFile.toPath(), "authorized-", ".part")
    try {
        val key = QishuiAudio.key(playAuth)
        try {
            Files.newOutputStream(temp).buffered(65536).use { QishuiAudio.decryptFile(input, it, key) }
        } finally {
            key.fill(0)
        }
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        try {
            Files.move(temp, output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, output.toPath(), REPLACE_EXISTING)
        }
    } finally {
        Files.deleteIfExists(temp)
    }
}

internal object QishuiAudio {
    fun key(playAuth: String): ByteArray {
        val input = runCatching { Base64.getDecoder().decode(playAuth.trim()) }.getOrNull() ?: throw InvalidAudio()
        if (input.size < 3 || input.size > 4096) throw InvalidAudio()
        val padding = (input[0].unsigned() xor input[1].unsigned() xor input[2].unsigned()) - 48
        if (padding !in 0..input.size - 2) throw InvalidAudio()
        val encoded = input.copyOfRange(1, input.size - padding)
        val bytes = encoded.mapIndexed { index, value ->
            val previous = when (index) { 0 -> 0xfa; 1 -> 0x55; else -> encoded[index - 2].unsigned() }
            val decoded = (value.unsigned() xor previous) - Integer.bitCount(index) - 21
            val normalized = if (decoded < 0) decoded + 255 else decoded
            if (normalized !in 0..255) throw InvalidAudio()
            normalized.toChar()
        }
        val skip = bytes.firstOrNull()?.digitToIntOrNull(36) ?: throw InvalidAudio()
        if (bytes.size - skip != 33) throw InvalidAudio()
        return ByteArray(16) { index ->
            val high = bytes[1 + index * 2].digitToIntOrNull(16) ?: throw InvalidAudio()
            val low = bytes[2 + index * 2].digitToIntOrNull(16) ?: throw InvalidAudio()
            ((high shl 4) or low).toByte()
        }
    }
    fun decryptFile(source: File, output: OutputStream, key: ByteArray) {
        if (key.size != 16 || !source.isFile) throw InvalidAudio()
        val fileLength = source.length()
        if (fileLength < 16 || fileLength > MAX_DECRYPT_FILE_BYTES) throw InvalidAudio()
        java.io.RandomAccessFile(source, "r").use { raf ->
            val top = scanTopBoxes(raf, fileLength)
            val movie = top.firstOrNull { it.type == "moov" } ?: throw InvalidAudio()
            val media = top.firstOrNull { it.type == "mdat" } ?: throw InvalidAudio()
            if (movie.length > MAX_MOOV_BYTES) throw InvalidAudio()

            val movieBytes = ByteArray(movie.length.toInt())
            raf.seek(movie.start)
            raf.readFully(movieBytes)

            val movieHeader = (movie.payload - movie.start).toInt()
            val table = listOf("trak", "mdia", "minf", "stbl").fold(Box("moov", 0, movieHeader, movieBytes.size)) { box, type ->
                boxes(movieBytes, box.payload, box.end).require(type)
            }
            val children = boxes(movieBytes, table.payload, table.end)
            val sizes = children.require("stsz")
            val description = children.require("stsd")
            val encryption = (children + boxes(movieBytes, movieHeader, movieBytes.size)).require("senc")
            if (sizes.payloadLength < 12 || description.payloadLength < 8 || encryption.payloadLength < 8) throw InvalidAudio()

            val fixedSize = read(movieBytes, sizes.payload + 4)
            val sampleCount = read(movieBytes, sizes.payload + 8)
            var info = encryption.payload
            val flags = read(movieBytes, info) and 0xff_ffff
            if (flags and 2L.inv() != 0L || sampleCount !in 1..4_194_304 ||
                sampleCount != read(movieBytes, info + 4) ||
                fixedSize == 0L && sampleCount > (sizes.payloadLength - 12) / 4
            ) throw InvalidAudio()
            info += 8

            val entry = boxes(movieBytes, description.payload + 8, description.end).require("enca")
            if (entry.payloadLength < 28) throw InvalidAudio()
            val entryChildren = boxes(movieBytes, entry.payload + 28, entry.end)
            val protection = (entryChildren + children).findType("sinf")
            val protectionChildren = protection?.let { boxes(movieBytes, it.payload, it.end) }.orEmpty()
            val format = (protectionChildren + entryChildren).firstOrNull { it.type == "frma" && it.payloadLength >= 4 }
            val original = format?.let { movieBytes.copyOfRange(it.payload, it.payload + 4) } ?: "mp4a".toByteArray()
            val scheme = protectionChildren.findType("schi")
            val encryptionBox = scheme?.let { boxes(movieBytes, it.payload, it.end).findType("tenc") }
            val ivLength = encryptionBox?.takeIf { it.payloadLength >= 8 }?.let { movieBytes[it.payload + 7].unsigned() } ?: 8
            if (ivLength !in listOf(8, 16) || sampleCount > (encryption.end - info) / ivLength) throw InvalidAudio()

            val entryTypeAbsolute = movie.start + entry.start + 4L
            val copyBuf = ByteArray(64 * 1024)
            fun streamClear(startPos: Long, endPos: Long) {
                var cursor = startPos
                while (cursor < endPos) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("汽水音频解码已取消")
                    if (entryTypeAbsolute in cursor until endPos) {
                        if (entryTypeAbsolute > cursor) {
                            streamRaw(raf, cursor, entryTypeAbsolute - cursor, copyBuf, output)
                        }
                        output.write(original)
                        cursor = entryTypeAbsolute + 4L
                    } else {
                        val count = endPos - cursor
                        streamRaw(raf, cursor, count, copyBuf, output)
                        cursor = endPos
                    }
                }
            }

            streamClear(0L, media.payload)
            raf.seek(media.payload)
            var position = media.payload
            val keySpec = SecretKeySpec(key, "AES")
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val iv = ByteArray(16)
            val sampleBuf = ByteArray(64 * 1024)
            val plainBuf = ByteArray(sampleBuf.size + 16)

            fun streamClearSample(length: Int) {
                var left = length
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("汽水音频解码已取消")
                    val count = minOf(copyBuf.size, left)
                    raf.readFully(copyBuf, 0, count)
                    output.write(copyBuf, 0, count)
                    left -= count
                    position += count
                }
            }

            fun decryptProtectedSample(length: Int) {
                var left = length
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("汽水音频解码已取消")
                    val count = minOf(sampleBuf.size, left)
                    raf.readFully(sampleBuf, 0, count)
                    val written = cipher.update(sampleBuf, 0, count, plainBuf, 0)
                    if (written > 0) output.write(plainBuf, 0, written)
                    left -= count
                    position += count
                }
            }

            for (sample in 0 until sampleCount.toInt()) {
                if (sample % 256 == 0 && Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("汽水音频解码已取消")
                }
                val size = if (fixedSize > 0) fixedSize else read(movieBytes, sizes.payload + 12 + sample * 4)
                if (size !in 1..(media.end - position) || ivLength > encryption.end - info) throw InvalidAudio()
                val sampleSize = size.toInt()

                iv.fill(0)
                movieBytes.copyInto(iv, 0, info, info + ivLength)
                info += ivLength
                cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))

                if (flags and 2 == 0L) {
                    decryptProtectedSample(sampleSize)
                    val finalBytes = cipher.doFinal(plainBuf, 0)
                    if (finalBytes > 0) output.write(plainBuf, 0, finalBytes)
                    continue
                }
                if (encryption.end - info < 2) throw InvalidAudio()
                val parts = read(movieBytes, info, 2).toInt()
                info += 2
                if (parts > (encryption.end - info) / 6) throw InvalidAudio()
                var consumed = 0
                repeat(parts) {
                    val clear = read(movieBytes, info, 2).toInt()
                    val protectedLen = read(movieBytes, info + 2).toInt()
                    info += 6
                    if (clear < 0 || protectedLen < 0 || clear > sampleSize - consumed ||
                        protectedLen > sampleSize - consumed - clear
                    ) {
                        throw InvalidAudio()
                    }
                    if (clear > 0) streamClearSample(clear)
                    if (protectedLen > 0) decryptProtectedSample(protectedLen)
                    consumed += clear + protectedLen
                }
                if (cipher.doFinal(plainBuf, 0) != 0) throw InvalidAudio()
                if (consumed < sampleSize) streamClearSample(sampleSize - consumed)
            }
            if (position != media.end || info != encryption.end) throw InvalidAudio()
            streamClear(media.end, fileLength)
        }
    }

    private data class FileBox(val type: String, val start: Long, val payload: Long, val end: Long) {
        val length: Long get() = end - start
    }

    private fun scanTopBoxes(raf: java.io.RandomAccessFile, fileLength: Long): List<FileBox> {
        val result = mutableListOf<FileBox>()
        var cursor = 0L
        val headerBuf = ByteArray(16)
        while (cursor < fileLength) {
            val remaining = fileLength - cursor
            if (remaining < 8L || result.size >= 8192) throw InvalidAudio()
            raf.seek(cursor)
            raf.readFully(headerBuf, 0, 8)
            var size = read(headerBuf, 0)
            val headerLen = if (size == 1L) 16L else 8L
            if (remaining < headerLen) throw InvalidAudio()
            if (size == 1L) {
                raf.readFully(headerBuf, 8, 8)
                size = read(headerBuf, 8, 8)
            } else if (size == 0L) {
                size = remaining
            }
            if (size < headerLen || size > remaining) throw InvalidAudio()
            val type = String(headerBuf, 4, 4, Charsets.US_ASCII)
            result.add(FileBox(type, cursor, cursor + headerLen, cursor + size))
            cursor += size
        }
        return result
    }

    private fun streamRaw(raf: java.io.RandomAccessFile, start: Long, length: Long, buffer: ByteArray, output: OutputStream) {
        raf.seek(start)
        var remaining = length
        while (remaining > 0L) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read <= 0) throw InvalidAudio()
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private data class Box(val type: String, val start: Int, val payload: Int, val end: Int) {
        val payloadLength get() = end - payload
    }

    private fun boxes(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = mutableListOf<Box>()
        var cursor = start
        while (cursor < end) {
            val remaining = end - cursor
            if (remaining < 8 || boxes.size >= 8192) throw InvalidAudio()
            var size = read(bytes, cursor)
            val header = if (size == 1L) 16 else 8
            if (remaining < header) throw InvalidAudio()
            if (size == 1L) size = read(bytes, cursor + 8, 8) else if (size == 0L) size = remaining.toLong()
            if (size < header || size > remaining) throw InvalidAudio()
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            val next = cursor + size.toInt()
            boxes.add(Box(type, cursor, cursor + header, next))
            cursor = next
        }
        return boxes
    }

    private fun List<Box>.findType(type: String) = firstOrNull { it.type == type }
    private fun List<Box>.require(type: String) = findType(type) ?: throw InvalidAudio()

    private fun read(bytes: ByteArray, start: Int, length: Int = 4): Long {
        var result = 0L
        for (index in start until start + length) result = (result shl 8) or bytes[index].unsigned().toLong()
        return result
    }

    private fun Byte.unsigned() = toInt() and 255

    private const val MAX_DECRYPT_FILE_BYTES = 512L * 1024 * 1024
    private const val MAX_MOOV_BYTES = 32L * 1024 * 1024
    private class InvalidAudio : IOException("无法解码汽水音乐授权音频")
}

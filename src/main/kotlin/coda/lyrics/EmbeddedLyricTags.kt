// SPDX-License-Identifier: AGPL-3.0-or-later
// Android LocalMusic.kt and EmbeddedLyricTags.kt.
package coda.lyrics

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.io.EOFException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.nio.charset.Charset
import java.util.Locale

internal enum class LocalField {
    Title, Artist, Album, AlbumArtist, Disc, Number, Genre, Year, Composer, Author,
    Copyright, Comment, Isrc, Bpm, Gain, Peak, AlbumGain, AlbumPeak
}

internal data class EmbeddedLyricTags(
    val text: String? = null, val isrc: String? = null, val fields: Map<LocalField, String> = emptyMap(),
) {
    companion object {
        private val textFrames = mapOf(
            "TIT2" to "TITLE", "TPE1" to "ARTIST", "TPE2" to "ALBUMARTIST", "TALB" to "ALBUM",
            "TCON" to "GENRE", "TCOM" to "COMPOSER", "TEXT" to "LYRICIST", "TCOP" to "COPYRIGHT",
            "TBPM" to "BPM", "TPOS" to "DISCNUMBER", "TRCK" to "TRACKNUMBER", "TYER" to "DATE", "TDRC" to "DATE",
            "TT2" to "TITLE", "TP1" to "ARTIST", "TP2" to "ALBUMARTIST", "TAL" to "ALBUM",
            "TRK" to "TRACKNUMBER", "TPA" to "DISCNUMBER",
        )
        private val idFrames = setOf("USLT", "ULT", "SYLT", "SLT", "TSRC", "TRC", "TXXX", "TXX", "COMM", "COM")
        private val fieldNames = mapOf(
            "TITLE" to LocalField.Title, "ARTIST" to LocalField.Artist, "ALBUM" to LocalField.Album,
            "ALBUMARTIST" to LocalField.AlbumArtist, "ALBUM ARTIST" to LocalField.AlbumArtist,
            "TRACKNUMBER" to LocalField.Number, "DISCNUMBER" to LocalField.Disc, "DATE" to LocalField.Year,
            "YEAR" to LocalField.Year, "GENRE" to LocalField.Genre, "COMPOSER" to LocalField.Composer,
            "LYRICIST" to LocalField.Author, "COPYRIGHT" to LocalField.Copyright, "COMMENT" to LocalField.Comment,
            "BPM" to LocalField.Bpm, "ISRC" to LocalField.Isrc, "REPLAYGAIN_TRACK_GAIN" to LocalField.Gain, "REPLAYGAIN_TRACK_PEAK" to LocalField.Peak,
            "REPLAYGAIN_ALBUM_GAIN" to LocalField.AlbumGain, "REPLAYGAIN_ALBUM_PEAK" to LocalField.AlbumPeak,
        )

        private fun fields(tags: Map<String, String>) = buildMap {
            for ((key, raw) in tags) {
                val field = fieldNames[key] ?: continue
                val text = raw.trim('\u0000', ' ', '\n', '\r').take(if (field == LocalField.Year) 4 else 512)
                    .replace('\u0000', '/').replace('\n', ' ').replace('\r', ' ')
                if (text.isNotBlank()) put(field, text)
            }
        }

        // Keep a byte budget even on non-seekable streams. A skipped cover
        // counts against the same prefix limit as a decoded text frame.
        private class Prefix(val stream: InputStream, var remaining: Int = 2_097_152) {
            fun read(target: ByteArray, length: Int = target.size, offset: Int = 0): Boolean {
                if (length !in 0..remaining) return false
                var pos = offset
                while (pos < offset + length) {
                    val received = stream.read(target, pos, offset + length - pos)
                    if (received <= 0) return false
                    pos += received
                }
                remaining -= length
                return true
            }

            fun read(length: Int): ByteArray? =
                if (length in 0..remaining) ByteArray(length).takeIf { read(it) } else null

            fun skip(length: Int): Boolean {
                if (length !in 0..remaining) return false
                try { stream.skipNBytes(length.toLong()) } catch (_: EOFException) { return false }
                remaining -= length
                return true
            }
        }

        fun readPrefix(stream: InputStream): EmbeddedLyricTags {
            val input = Prefix(stream)
            val magic = input.read(4) ?: return EmbeddedLyricTags()
            return when {
                magic.tag(0, 3) == "ID3" -> id3(input, magic.u8(3))
                magic.tag(0, 4) == "fLaC" -> flac(input)
                magic.tag(0, 4) == "OggS" -> ogg(input)
                else -> EmbeddedLyricTags()
            }
        }

        private fun id3(input: Prefix, version: Int): EmbeddedLyricTags {
            if (version !in 2..4) return EmbeddedLyricTags()
            val tag = input.read(6) ?: return EmbeddedLyricTags()
            val flags = tag.u8(1)
            input.remaining = minOf(input.remaining, tag.synchsafe(2))
            // In v2.2/3 unsynchronization spans frame boundaries. Only those
            // tags need a contiguous copy before the frame sizes can be used.
            val body = if (flags and 0x80 != 0 && version < 4) {
                val bytes = unsync(input.stream.readNBytes(input.remaining))
                Prefix(bytes.inputStream(), bytes.size)
            } else input
            if (flags and 0x40 != 0) {
                val extended = body.read(4) ?: return EmbeddedLyricTags()
                val length = when (version) {
                    3 -> extended.number(0, 4)
                    4 -> extended.synchsafe(0) - 4
                    else -> return EmbeddedLyricTags()
                }
                if (!body.skip(length)) return EmbeddedLyricTags()
            }
            var plain: String? = null
            var synchronized: String? = null
            val tags = mutableMapOf<String, String>()
            val header = ByteArray(if (version == 2) 6 else 10)
            while (body.read(header)) {
                val key = header.tag(0, if (version == 2) 3 else 4)
                val size = when (version) {
                    2 -> header.number(3, 3)
                    3 -> header.number(4, 4)
                    else -> header.synchsafe(4)
                }
                if (size <= 0 || size > body.remaining) break
                val format = if (version != 2) header.u8(9) else 0
                val unsupported = (version == 3 && format and 0xe0 != 0) ||
                    (version == 4 && format and 0x4d != 0)
                if (unsupported || key !in idFrames && key !in textFrames) {
                    if (!body.skip(size)) break
                } else {
                    val bytes = body.read(size) ?: break
                    val value = if (version == 4 && (flags and 0x80 != 0 || format and 0x02 != 0)) unsync(bytes) else bytes
                    val encoding = encoding(value.u8(0))
                    when (key) {
                        "TSRC", "TRC" -> tags["ISRC"] = String(value, 1, value.size - 1, encoding).trim('\u0000', ' ')
                        "TXXX", "TXX", "COMM", "COM" -> {
                            val comment = key == "COMM" || key == "COM"
                            val start = if (comment) 4 else 1
                            val split = terminator(value, start, encoding)
                            val offset = split + delimiter(encoding)
                            if (offset < value.size) {
                                val name = if (comment) "COMMENT" else String(value, start, split - start, encoding)
                                    .uppercase(Locale.ROOT)
                                if (name in fieldNames) tags[name] = String(value, offset, value.size - offset, encoding)
                            }
                        }
                        in textFrames -> tags[textFrames.getValue(key)] = String(value, 1, value.size - 1, encoding)
                        "USLT", "ULT" -> if (value.size > 4) {
                            val offset = terminator(value, 4, encoding) + delimiter(encoding)
                            if (offset < value.size) plain = String(value, offset, value.size - offset, encoding).trim('\u0000', ' ')
                        }
                        else -> synchronized = syncText(value, encoding)
                    }
                }
            }
            return EmbeddedLyricTags(synchronized ?: plain, tags["ISRC"], fields(tags))
        }

        private fun syncText(data: ByteArray, encoding: Charset): String? {
            // MPEG frame counts have no absolute millisecond mapping here.
            if (data.size < 7 || data.u8(4) != 2 || data.u8(5) !in 0..1) return null
            val rows = mutableListOf<String>()
            val width = delimiter(encoding)
            var cursor = terminator(data, 6, encoding) + width
            while (cursor < data.size - 4 && rows.size < 4_000) {
                val end = terminator(data, cursor, encoding)
                if (end > data.size - 4 - width) break
                val text = String(data, cursor, end - cursor, encoding).trim()
                val stamp = data.number(end + width, 4).toLong() and 0xffff_ffffL
                if (text.isNotEmpty() && stamp <= 86_400_000) rows += formatLyricTime(stamp) + text
                cursor = end + width + 4
            }
            return rows.joinToString("\n").takeIf(String::isNotBlank)
        }

        private fun flac(input: Prefix): EmbeddedLyricTags {
            val header = ByteArray(4)
            while (input.read(header)) {
                val type = header.u8(0)
                val length = header.number(1, 3)
                if (length > input.remaining) break
                if (type and 0x7f == 4) {
                    input.remaining = length
                    return comments(input)
                }
                if (type and 0x80 != 0 || !input.skip(length)) break
            }
            return EmbeddedLyricTags()
        }

        private fun ogg(input: Prefix): EmbeddedLyricTags {
            val lace = ByteArray(255)
            val bytes = ByteArray(255)
            var packet: ByteArrayOutputStream? = null
            var start = true
            do {
                if (!input.skip(22)) break
                val count = input.read(1)?.u8(0) ?: break
                if (!input.read(lace, count)) break
                for (segment in 0 until count) {
                    val length = lace.u8(segment)
                    if (start || packet != null) {
                        if (!input.read(bytes, length)) return EmbeddedLyricTags()
                        val header = when {
                            !start -> 0
                            length >= 8 && bytes.tag(0, 8) == "OpusTags" -> 8
                            length >= 7 && bytes.tag(0, 7) == "\u0003vorbis" -> 7
                            else -> 0
                        }
                        if (header > 0) packet = ByteArrayOutputStream()
                        packet?.write(bytes, header, length - header)
                    } else if (!input.skip(length)) return EmbeddedLyricTags()
                    start = length < 255
                    if (start && packet != null) {
                        val payload = packet.toByteArray()
                        return comments(Prefix(payload.inputStream(), payload.size))
                    }
                }
            } while (input.read(4)?.tag(0, 4) == "OggS")
            return EmbeddedLyricTags()
        }

        private val lyricFields = setOf("LYRICS", "SYNCEDLYRICS", "UNSYNCEDLYRICS")

        private fun comments(input: Prefix): EmbeddedLyricTags {
            val prefix = ByteArray(24)
            fun number() = if (input.read(prefix, 4)) Integer.reverseBytes(prefix.number(0, 4)) else -1
            if (!input.skip(number())) return EmbeddedLyricTags()
            val count = number().coerceIn(0, 2_000)
            val tags = mutableMapOf<String, String>()
            for (i in 0 until count) {
                val length = number()
                if (length !in 0..input.remaining) break
                // Vorbis comments can contain base64 artwork. Read just the
                // key before deciding whether to allocate or decode a value.
                val head = minOf(length, prefix.size)
                if (!input.read(prefix, head)) break
                val key = prefix.tag(0, head).substringBefore('=').uppercase(Locale.ROOT)
                if ((key !in fieldNames && key !in lyricFields) || key in tags) {
                    if (!input.skip(length - head)) break
                    continue
                }
                val value = ByteArray(length)
                prefix.copyInto(value, endIndex = head)
                if (!input.read(value, length - head, head)) break
                tags[key] = value.toString(Charsets.UTF_8).substringAfter('=', "")
            }
            return EmbeddedLyricTags(tags["SYNCEDLYRICS"] ?: tags["LYRICS"] ?: tags["UNSYNCEDLYRICS"], tags["ISRC"], fields(tags))
        }

        fun readMp4(channel: SeekableByteChannel): EmbeddedLyricTags {
            val header = ByteBuffer.allocate(8)
            fun read(position: Long, target: ByteBuffer): Boolean {
                channel.position(position)
                target.clear()
                while (target.hasRemaining()) if (channel.read(target) <= 0) return false
                target.flip()
                return true
            }
            val containers = setOf("moov", "udta", "meta", "ilst")
            val names = mapOf("©lyr" to "LYRICS", "aART" to "ALBUMARTIST", "©nam" to "TITLE", "©ART" to "ARTIST",
                "©alb" to "ALBUM", "©wrt" to "COMPOSER", "©gen" to "GENRE", "©day" to "DATE",
                "©cmt" to "COMMENT", "cprt" to "COPYRIGHT", "tmpo" to "BPM", "trkn" to "TRACKNUMBER", "disk" to "DISCNUMBER")
            val tags = mutableMapOf<String, String>()
            var scanned = 0
            var budget = 524_288
            fun find(start: Long, end: Long, depth: Int, parent: String) {
                var offset = start
                var name = names[parent]
                if (depth > 6) return
                while (offset <= end - 8 && scanned++ < 1_024 && read(offset, header)) {
                    val shortSize = header.int.toLong() and 0xffff_ffffL
                    val type = ByteArray(4).also(header::get).toString(Charsets.ISO_8859_1)
                    val extended = shortSize == 1L
                    val size = when {
                        shortSize == 0L -> end - offset
                        extended -> if (read(offset + 8, header)) header.long else return
                        else -> shortSize
                    }
                    val bytes = if (extended) 16 else 8
                    if (size < bytes || size > end - offset) return
                    val payload = offset + bytes
                    if (type in containers || type in names || type == "----") {
                        find(payload + if (type == "meta") 4 else 0, offset + size, depth + 1, type)
                    } else if (type == "name" && parent == "----" || type == "data" && name != null) {
                        val skip = if (type == "name") 4 else 8
                        val length = size - bytes - skip
                        if (length in 1..minOf(budget, if (name == "LYRICS") 524_288 else 4096)) {
                            val data = ByteBuffer.allocate(length.toInt())
                            if (read(payload + skip, data)) {
                                budget -= length.toInt()
                                val text = data.array().toString(Charsets.UTF_8).trim('\u0000')
                                if (type == "name") name = text.uppercase(Locale.ROOT)
                                else if (name != null && (name in fieldNames || name == "LYRICS")) {
                                    tags[name] = if ((parent == "trkn" || parent == "disk") && length >= 6) {
                                        val total = data.getShort(4).toInt() and 65535
                                        (data.getShort(2).toInt() and 65535).toString() + if (total > 0) "/$total" else ""
                                    } else if (parent == "tmpo" && length >= 2) {
                                        (data.getShort(0).toInt() and 65535).toString()
                                    } else text
                                }
                            }
                        }
                    }
                    offset += size
                }
            }
            find(0, channel.size(), 0, "")
            return EmbeddedLyricTags(tags["LYRICS"], tags["ISRC"], fields(tags))
        }

        private fun encoding(byte: Int): Charset = when (byte) {
            1 -> Charsets.UTF_16
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }

        private fun delimiter(encoding: Charset): Int =
            if (encoding == Charsets.UTF_16 || encoding == Charsets.UTF_16BE) 2 else 1

        private fun terminator(bytes: ByteArray, start: Int, encoding: Charset): Int {
            val width = delimiter(encoding)
            var index = start
            while (index <= bytes.size - width) {
                if (bytes[index] == 0.toByte() && (width == 1 || bytes[index + 1] == 0.toByte())) return index
                index += width
            }
            return bytes.size
        }

        private fun unsync(bytes: ByteArray): ByteArray {
            var offset = 0
            var used = 0
            while (offset < bytes.size) {
                val value = bytes[offset++]
                bytes[used++] = value
                if (value == (-1).toByte() && bytes.getOrNull(offset) == 0.toByte()) offset++
            }
            return if (used == bytes.size) bytes else bytes.copyOf(used)
        }

        private fun ByteArray.u8(offset: Int) = this[offset].toInt() and 255
        private fun ByteArray.tag(offset: Int, count: Int): String =
            if (size >= offset + count) String(this, offset, count, Charsets.ISO_8859_1) else ""
        private fun ByteArray.number(offset: Int, count: Int): Int =
            (offset until offset + count).fold(0) { value, i -> (value shl 8) or u8(i) }
        private fun ByteArray.synchsafe(offset: Int): Int =
            (offset until offset + 4).fold(0) { value, i -> (value shl 7) or (u8(i) and 127) }
    }
}

internal fun formatLyricTime(time: Long) =
    "[%02d:%02d.%03d]".format(Locale.ROOT, time / 60_000, time / 1_000 % 60, time % 1_000)

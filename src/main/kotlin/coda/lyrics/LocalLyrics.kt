// SPDX-License-Identifier: AGPL-3.0-or-later
// File decoder extracted from Coda Android LocalLyrics.kt.
package coda.lyrics

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Base64
import java.util.Locale

internal object LocalLyrics {
    internal fun decodeFile(bytes: ByteArray, filename: String, duration: Long): LyricDocument {
        val extension = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (bytes.size >= 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "krc1") {
            return Lyrics.document(KugouLyrics.decode(Base64.getEncoder().encodeToString(bytes)), duration)
        }
        val text = when {
            bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> bytes.toString(Charsets.UTF_16)
            bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> bytes.toString(Charsets.UTF_16)
            else -> runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { bytes.toString(Charset.forName("GB18030")) }
        }.trimStart('\uFEFF')
        return decodeText(text, extension, duration)
    }

    private fun decodeText(text: String, extension: String, duration: Long): LyricDocument {
        val payload = when {
            extension == "ttml" || TtmlLyrics.matches(text) -> TrackLyrics("", "", text, "")
            extension == "lrcx" || text.contains("[kuwo:") -> TimedLyricFormats.decodeLyrics(text)
            extension == "qrc" || text.contains("<Lyric_1") -> QQMusicQrc.parse(
                org.json.JSONObject().put("lyric", text), encoded = true)
            extension == "krc" || text.contains("[language:") -> TimedLyricFormats.adaptLyrics(text, "")
            else -> TrackLyrics(text, "", text, "")
        }
        return Lyrics.document(payload, duration, allowPlain = true)
    }
}

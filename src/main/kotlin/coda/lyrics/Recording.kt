// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda Android MusicContent, SongComments and LyricResponses.
package coda.lyrics

import coda.core.RecordingCredits
import coda.core.Song
import coda.library.publicCredits
import org.json.JSONArray
import org.json.JSONObject
import java.util.logging.Logger

internal typealias TrackArtist = coda.core.RecordingArtist
internal data class Track(
    val id: String, val title: String, val artist: String, val album: String, val duration: Long = 0,
    val isrc: String? = null, val aliases: List<String> = emptyList(), val artists: List<TrackArtist> = emptyList(),
    val sourceId: String? = null, val remoteKey: String = "", val opaqueData: String? = null,
    val providerSongID: String? = null, val local: Boolean = false, val cloud: Boolean = false,
)
private fun JSONObject.credits(): RecordingCredits {
    fun JSONArray?.strings(): List<String> {
        if (this == null || isEmpty) return emptyList()
        return buildList(length()) { for (index in 0 until length()) (opt(index) as? String)?.let(::add) }
    }
    // Keep the same order as Wire.credits, including lists that mix
    // structured artist objects with plain-text guest credits.
    val people = optJSONArray("artists")?.let { artists ->
        buildList(artists.length()) {
            for (index in 0 until artists.length()) {
                when (val row = artists.opt(index)) {
                    is JSONObject -> row.displayText("name")?.let {
                        add(TrackArtist(it, row.optLong("id", 0), row.optJSONArray("aliases").strings()))
                    }
                    is String -> row.safeDisplayText()?.let { add(TrackArtist(it)) }
                }
            }
        }
    }.orEmpty()
    val isrc = displayText("isrc") ?: optJSONObject("data")?.displayText("isrc")
    val aliases = optJSONArray("aliases").strings()
    if (isrc == null && people.isEmpty() && aliases.isEmpty()) return RecordingCredits.Empty
    return RecordingCredits(isrc, aliases, people)
}

private fun Song.track(credits: RecordingCredits, data: JSONObject? = null) =
    Track(key, title, artist, album, durationMs, credits.isrc, credits.aliases, credits.artists,
        sourceId, id, data?.toString(), data?.displayText("qqSongId"), sourceId == "local", kind == "cloud")

internal fun Song.recording(): Track {
    val info = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
    return track(info?.credits() ?: RecordingCredits.Empty, info?.optJSONObject("data"))
}

internal fun Song.matchingRecording(): Track? = publicCredits(JSONObject::credits)?.let { track(it) }

internal data class LyricSource(val name: String) {
    companion object { val Amll = LyricSource("AMLL") }
}
internal data class LyricHit(val source: LyricSource, val track: Track, val song: Song? = null)
internal enum class LyricFailure { Parse, Decrypt }
internal class LyricException(val failure: LyricFailure) : java.io.IOException("无法解读歌词")
internal fun lyricEvent(source: LyricSource, phase: String, value: Long? = null) {
    Logger.getLogger("coda.lyrics").fine { "${source.name.hashCode()} $phase $value" }
}
internal fun LyricQuality.log(source: LyricSource, phase: String) = lyricEvent(source, phase, measuredUnits.toLong())
internal fun readLyricBytes(input: java.io.InputStream, limit: Int = 2097152): ByteArray =
    input.readNBytes(limit + 1).also { if (it.size > limit) throw java.io.IOException("歌词文件过大") }
internal fun JSONArray?.objects() = this?.let { (0 until length()).mapNotNull { optJSONObject(it) } }.orEmpty()
internal fun JSONObject.displayText(vararg keys: String): String? = keys.firstNotNullOfOrNull { (opt(it) as? String).safeDisplayText() }
internal fun String?.safeDisplayText(): String? {
    val value = this?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.any { it.isISOControl() && it != '\n' && it != '\r' && it != '\t' }) return null
    if (value.startsWith('{') && value.endsWith('}') && runCatching { JSONObject(value) }.isSuccess) return null
    if (value.startsWith('[') && value.endsWith(']') && runCatching { JSONArray(value) }.isSuccess) return null
    return value
}
internal data class TrackLyrics(
    val original: String,
    val translation: String,
    val timed: String,
    val romanization: String,
    val instrumental: Boolean = false,
    val additionalTiming: List<String> = emptyList(),
    val timedTranslation: String = "",
    val timedRomanization: String = "",
)

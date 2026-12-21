// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda Android SongSharing.kt.
package coda.online

import coda.network.SourceAddresses
import coda.core.Song
import coda.library.publicRecording
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Public catalog links only. Never borrow a stream, artwork URL, login URI or playback provider override. */
internal object SongLinks {
    private val numeric = Regex("[1-9][0-9]{0,21}")
    private val spotify = Regex("[a-zA-Z0-9]{22}")
    private val qq = Regex("[a-zA-Z0-9]{10,20}")
    private val hash = Regex("[a-fA-F0-9]{32}")
    private val identifier = Regex("[a-zA-Z0-9._~-]{1,128}")
    private val allowedKeys = setOf("id", "songid", "song_id", "track", "track_id", "mid", "hash", "v", "i")
    private val hashRoute = Regex("(?:/song\\?id=|hash=)[a-zA-Z0-9_-]{1,64}")
    private val forbidden = Regex("(?i)(?:^|/)(?:oauth|authorize|login|token|session|callback|download|stream)(?:/|$)|\\.(?:m3u8|mp3|m4a|flac|aac|wav|ogg|mp4)$")

    fun publicUrl(raw: String?): String? {
        if (raw == null || raw.length !in 1..1024 || raw.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val url = raw.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || !SourceAddresses.domain(url.host) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.host == "localhost") return null
        if (url.fragment?.let { !hashRoute.matches(it) } == true ||
            forbidden.containsMatchIn(url.pathSegments.joinToString("/"))) return null
        if (url.encodedPath == "/" && url.fragment == null && url.querySize == 0) return null
        for (i in 0 until url.querySize) {
            if (url.queryParameterName(i).lowercase() !in allowedKeys ||
                !identifier.matches(url.queryParameterValue(i).orEmpty())) return null
        }
        return url.toString()
    }

    fun declared(song: JSONObject): String? {
        val data = song.optJSONObject("data")
        for (key in arrayOf("shareUrl", "shareURL", "publicUrl", "webUrl")) {
            publicUrl(song.opt(key) as? String)?.let { return it }
            publicUrl(data?.opt(key) as? String)?.let { return it }
        }
        return null
    }

    fun forTrack(track: Song): String? {
        if (!track.publicRecording()) return null
        val info = track.wire()
        declared(info)?.let { return it }
        val data = info.optJSONObject("data")
        val id = track.id
        return when (track.sourceId) {
            "netease" -> id.takeIf(numeric::matches)?.let { "https://music.163.com/#/song?id=$it" }
            "spotify" -> id.removePrefix("spotify:track:").takeIf(spotify::matches)?.let { "https://open.spotify.com/track/$it" }
            "qq" -> (data?.text("qqMid") ?: id).takeIf { qq.matches(it) && it.any(Char::isLetter) }
                ?.let { "https://y.qq.com/n/ryqq/songDetail/$it" }
            "kugou" -> (data?.text("kugouHash") ?: id).takeIf(hash::matches)?.let { "https://www.kugou.com/song/#hash=$it" }
            "qishui" -> id.takeIf(numeric::matches)?.let { "https://music.douyin.com/qishui/share/track?track_id=$it" }
            "bodian" -> id.takeIf(numeric::matches)?.let { "https://www.kuwo.cn/play_detail/$it" }
            else -> null
        }
    }
}

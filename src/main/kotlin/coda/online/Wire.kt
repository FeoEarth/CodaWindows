// SPDX-License-Identifier: AGPL-3.0-or-later
// Format 1. Adapted from Coda Android ScriptDomain and ScriptPlatformAdapter.
package coda.online

import coda.core.*
import coda.library.publicRecording
import org.json.JSONArray
import org.json.JSONObject

internal fun Any?.array(): JSONArray = (this as? JSONArray)
    ?: (this as? JSONObject)?.optJSONArray("items") ?: error("插件未返回列表")
internal fun JSONArray?.rows() = this?.let { (0 until length()).mapNotNull(::optJSONObject) }.orEmpty()
internal fun JSONArray?.texts() = this?.let { (0 until length()).mapNotNull { opt(it) as? String } }.orEmpty()
internal fun JSONObject.text(vararg keys: String) = keys.firstNotNullOfOrNull { key ->
    when (val v = opt(key)) {
        is String, is Number -> v.toString().trim().takeIf { it.isNotEmpty() && it != "null" }
        else -> null
    }
}
internal fun JSONObject.obj(key: String) = optJSONObject(key) ?: JSONObject()
private fun JSONObject.image(vararg fields: String) =
    fields.firstNotNullOfOrNull { artworkUrl(text(it))?.toString() }

internal fun JSONObject.art() = image("coverUrl", "coverURL", "coverImgUrl", "picUrl", "cover")
    ?: optJSONObject("album")?.image("coverUrl", "picUrl")
    ?: optJSONObject("al")?.image("picUrl")

private fun JSONObject.previewArtwork(): String? = sequenceOf("preview","tracks","songs")
    .mapNotNull { optJSONArray(it)?.optJSONObject(0)?.art() }.firstOrNull()
private fun JSONObject.credits() = optJSONArray("artists")?.let { people ->
    (0 until people.length()).mapNotNull { people.optJSONObject(it)?.text("name") ?: people.opt(it) as? String }
        .joinToString(" / ")
} ?: text("artists", "artist").orEmpty()

internal fun JSONObject.song(source: String, account: String, installation: String = ""): Song {
    val track = optJSONObject("song") ?: this
    val id = track.text("id") ?: error("歌曲缺少标识")
    // Cloud IDs belong to the drive row, and are not catalog song IDs.
    val original = if (has("cloudId")) JSONObject(track.toString()).put("_drive", opt("cloudId")) else track
    return with(track) {
        Song(source, id, text("title", "name").orEmpty(), credits(),
            optJSONObject("album")?.text("name", "title") ?: text("album").orEmpty(),
            optLong("durationMs", 0).coerceIn(0, 86_400_000), art() ?: this@song.art(), raw = original.toString(),
            kind = if (original.has("_drive") || text("kind") == "cloud") "cloud" else "song", accountId = account, installation = installation)
    }
}
internal fun JSONObject.entry(source: String, account: String, kind: Category, installation: String = "") = Entry(
    source, kind, text("id", "mode") ?: error("目录缺少标识"), text("title","name").orEmpty(),
    text("creatorName", "subtitle", "copywriter") ?: credits(), art() ?: when (kind) {
        Category.ARTIST -> image("avatarUrl", "img1v1Url")
        Category.PLAYLIST, Category.SHELF -> previewArtwork()
        else -> null
    }, toString(), account, installation,
)
// Binding is host-side object state. It is neither parsed from plugin fields nor serialized
// into JSON. Keep it on nested items too (reports, scene requests and multi-song mutations).
private class CatalogPayload(
    val source: String, val account: String, val installation: String, raw: String,
    val legacy: Song? = null,
) : JSONObject(raw) {
    init {
        remove("_drive")
        remove("installation")
        remove("_installation")
    }
}

internal fun Song.wire(): JSONObject = CatalogPayload(sourceId,accountId,installation,
    raw ?: JSONObject().put("id", id).put("title", title).put("artists", artist)
        .put("album", album).put("durationMs", durationMs).put("kind", kind).toString(),
    takeIf { installation.isBlank() })

internal fun Entry.wire(): JSONObject = CatalogPayload(sourceId,accountId,installation,raw)

internal fun validateCatalogPayload(value: Any?, source: String, account: String, installation: String) {
    when (value) {
        is CatalogPayload -> {
            require(value.source == source) { "来源不匹配" }
            val legacy = value.legacy
            if (legacy == null) {
                require(value.installation == installation && value.account == account) { "来源或账号已变更，请重新打开" }
            } else {
                // Old libraries / handoff have no proof of origin. Recover public songs by
                // identifier only, never transmit provider data or a private drive handle.
                require(legacy.publicRecording() && publicId.matches(legacy.id) &&
                    (legacy.accountId.isEmpty() || legacy.accountId == account)) { "请从当前来源重新打开歌曲" }
                value.clear()
                value.put("id",legacy.id).put("title",legacy.title).put("artists",legacy.artist)
                    .put("album",legacy.album).put("durationMs",legacy.durationMs)
            }
        }
        is JSONObject -> value.keySet().forEach { validateCatalogPayload(value.opt(it),source,account,installation) }
        is JSONArray -> value.forEach { validateCatalogPayload(it,source,account,installation) }
    }
}

// Android ScriptDomain.legacyData / foreignSong. Only public identifiers used by
// playback adapters survive this boundary. Never relay provider-owned opaque data.
private val publicId = Regex("[a-zA-Z0-9_.:-]{1,128}")

internal fun Song.audioReference(): Song {
    require(publicRecording() && publicId.matches(id)) { "仅支持公开的在线歌曲标识" }
    val source = wire()
    val data = source.obj("data")
    val ids = JSONObject()
    for (key in listOf("qqMediaMid", "qqSongId", "kugouAlbumAudioId", "isrc")) {
        val value = data.opt(key)
        if ((value is Number || value is String) && publicId.matches(value.toString())) ids.put(key,value)
    }
    val raw = JSONObject().put("data",ids)
    source.obj("album").text("id")?.takeIf(publicId::matches)?.let { raw.put("album",JSONObject().put("id",it)) }
    return copy(raw = raw.toString(),accountId = "",cover = null)
}

internal fun Song.foreign(): JSONObject {
    require(publicRecording() && publicId.matches(id)) { "仅支持公开的在线歌曲标识" }
    val rawData = wire().obj("data")
    val data = JSONObject()
    for (key in listOf("qqMediaMid", "qqSongId", "kugouAlbumAudioId", "isrc")) {
        val value = rawData.opt(key)
        if ((value is Number || value is String) && publicId.matches(value.toString())) data.put(key, value)
    }
    // ForeignSong.songId is an optional JS number. Large handles (e.g.
    // Qishui) must travel only in the exact string ID, never rounded.
    val numeric = data.text("qqSongId")?.toLongOrNull() ?: id.toLongOrNull()
    return JSONObject().put("source", sourceId).put("id", id)
        .put("songId", numeric?.takeIf { it in -9_007_199_254_740_991L..9_007_199_254_740_991L })
        .put("title", title).put("artists", JSONArray(artist.split(" / ")))
        .put("album", album).put("durationMs", durationMs).put("data", data)
}
internal fun Any?.checkedWrite() {
    val obj = this as? JSONObject
    check(this != false && obj?.opt("success") != false && obj?.opt("ok") != false) { "平台拒绝了本次修改" }
}

/** Permissions apply to a specific account's own regular playlist. An absent owner
 * flag never grants a write, and a known different owner overrides a stale flag. */
internal fun Entry.editablePlaylist(): Boolean {
    if (category != Category.PLAYLIST || accountId.isBlank()) return false
    val record = runCatching { JSONObject(raw) }.getOrNull() ?: return false
    if (record.optBoolean("isDaily") || record.optBoolean("isLiked") || record.optBoolean("isSubscribed")) return false
    // A detail response can revoke edit rights even when a list entry still
    // names this account as its original creator.
    if (!record.isNull("isOwned") && record.opt("isOwned") != true) return false
    val owner = record.text("ownerId")
    return if (owner != null) owner == accountId else record.opt("isOwned") == true
}

internal fun Entry.resolvedPlaylist(result: JSONObject): Entry {
    val row = JSONObject(raw)
    val info = result.optJSONObject("playlist")
    if (info != null) {
        require(info.text("id")?.let { it == id } != false) { "歌单身份已变更" }
        info.keySet().forEach { row.put(it,info.get(it)) }
    }
    for (name in listOf("isLiked","isOwned","isSubscribed")) {
        if (result.opt(name) is Boolean) row.put(name,result.get(name))
    }
    return copy(raw = row.toString(),title = row.text("name","title") ?: title,
        cover = info?.art() ?: cover ?: result.previewArtwork())
}

/** Coda 0.1.7 PluginModels.album / ScriptPlatform.artist. Adopt display fields
 * and credits without replacing the host identity or the album's opaque data. */
internal fun Entry.resolvedHeader(result: JSONObject): Entry {
    val album = category == Category.ALBUM
    if (!album && category != Category.ARTIST) return this
    val value = result.optJSONObject(if (album) "album" else "artist") ?: return this
    require(value.text("id")?.let { it == id } != false) { "详情与所选项目不匹配" }
    val row = JSONObject(raw)
    val fields = if (album) listOf("releaseDate", "trackCount") else listOf("songCount", "albumCount")
    for (field in fields) {
        val number = value.optLong(field, -1)
        if (number >= 0) row.put(field, number)
    }
    val credit = if (album) value.credits().ifBlank { value.optJSONObject("artist")?.text("name", "title").orEmpty() } else ""
    if (credit.isNotBlank()) {
        // Both representations refer to the same album credit. Replacing just
        // one could leave a stale summary ID ahead of the verified detail.
        val previous = row.optJSONArray("artists")?.optJSONObject(0) ?: row.optJSONObject("artist")
        val artists = value.optJSONArray("artists")
        val artist = value.optJSONObject("artist")
        val named = credit.substringBefore(" / ").trim()
        val destination = listOfNotNull(artists?.optJSONObject(0), artist, previous).firstOrNull {
            it.text("id")?.let { id -> id != "0" } == true && it.text("name", "title") == named
        }
        row.remove("artist")
        row.remove("artists")
        if (artists != null) row.put("artists", artists)
        row.put("artist", destination ?: artist?.takeIf { it.text("name", "title") == named } ?: named)
    }
    return copy(title = value.text("title", "name") ?: title, subtitle = credit.ifBlank { subtitle },
        cover = value.art() ?: (if (album) result.previewArtwork() else value.image("avatarUrl", "img1v1Url")) ?: cover, raw = row.toString())
}

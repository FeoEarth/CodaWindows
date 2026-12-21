// SPDX-License-Identifier: AGPL-3.0-or-later
// Swift v1 records and Android slot extension, adapted from FeoEarth/CodaAndroid.
package coda.library

import coda.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToLong

private const val legacySource = "netease" // wire format for original unqualified numeric IDs only
private fun identifier(source: String, kind: String, value: String): Long {
    if (source == legacySource) value.toLongOrNull()?.takeIf { it > 0 }?.let { return it }
    return -(sha256("$source:$kind:$value").take(14).toLong(16) + 1)
}

internal data class HandoffIdentity(val account: Long, val binding: String?)

internal fun identity(user: Pair<String, String>?): HandoffIdentity? {
    val (source, id) = user ?: return null
    if (source.isBlank() || id.isBlank() || id.length > 512 || id == "0") return null
    val catalog = identifier(source, "account", id)
    return if (catalog > 0) HandoffIdentity(catalog, null)
        else HandoffIdentity(-catalog, sha256("$source:$id"))
}

internal fun JSONObject.integer(key: String): Long? = (opt(key) as? Number)?.toString()?.toLongOrNull()
private fun JSONObject.matches(user: HandoffIdentity) = integer("accountID") == user.account &&
    if (user.binding == null) !has("androidAccountBinding") else opt("androidAccountBinding") == user.binding

internal object HandoffCodec {
    fun uuid(text: String) = text.length == 36 && runCatching {
        UUID.fromString(text).toString().equals(text, true)
    }.getOrDefault(false)

    private val reserved = setOf("file", "content", "local", "media", "cloud", "http", "https", "collection")
    private val validSourcePattern = Regex("[a-z0-9._-]{1,64}")
    private fun valid(source: String, id: String) = source.matches(validSourcePattern) &&
        source !in reserved && id.isNotBlank() && id.length <= 512 &&
        id.none { it.isISOControl() || it in "/\\?#&=" } && id.substringBefore(':').lowercase() !in reserved

    private fun handle(text: String?) = text?.takeIf { valid("catalog", it) }
    private val referenceKeys = listOf("qqMid", "qqAlbumMID", "qqMediaMid", "kugouHash",
        "kugouAlbumAudioId", "kugouMixSongID", "kugouAlbumId")

    fun tryTrackRecord(song: Song): JSONObject? {
        val source = song.sourceId
        val id = song.id
        if (!valid(source, id) || song.title.isBlank() || song.path != null || song.kind != "song" ||
            song.privateMetadata() ||
            source == legacySource && (id.toLongOrNull() ?: 0L) <= 0)
            return null
        val art = song.cover.publicArt()
        val artists = song.artist.split(" / ").filter(String::isNotBlank)
        val credits = JSONArray(artists.map { JSONObject().put("id", 0).put("name", it) })
        val data = JSONObject().put("_id", id).put("_artists", JSONArray(artists.map { JSONObject().put("name", it) }))
        val raw = song.toDisk().optJSONObject("raw")
        val previous = raw?.optJSONObject("data")
        val albumID = handle(raw?.optJSONObject("album")?.optString("id"))
        if (albumID != null) data.put("_album", JSONObject().put("id", albumID).put("name", song.album))
        val refs = raw?.optJSONArray("artists")?.filterIsInstance<JSONObject>().orEmpty()
        if (refs.isNotEmpty()) data.put("_artists", JSONArray(refs.map {
            JSONObject().put("id", handle(it.optString("id"))).put("name", it.optString("name"))
        }))
        val platform = JSONObject().put("source", source).put("id", id.toLongOrNull() ?: 0)
            .put("name", song.title).put("artists", song.artist).put("album", song.album).put("coverURL", art)
            .put("duration", song.durationMs / 1000.0).put("fee", 0).put("pluginData", data)
        for (key in referenceKeys) handle(previous?.optString(key))?.let { platform.put(key, it) }
        // Codable legacy provider references are wire compatibility only. Resolution stays plugin-owned.
        when (source) {
            "qq" -> platform.put("qqMid", id)
            "qishui" -> platform.put("qishui", JSONObject().put("trackID", id).put("albumID", albumID))
            "bodian" -> platform.put("bodian", JSONObject().put("musicID", id).put("albumID", albumID))
        }
        return JSONObject().put("id", identifier(source, "song", id)).put("name", song.title)
            .put("ar", credits).put("al", JSONObject().put("name", song.album).put("picUrl", art).put("id", 0))
            .put("dt", song.durationMs).put("fee", 0).put("alia", JSONArray()).put("platformSong", platform)
    }

    fun trackRecord(song: Song): JSONObject = tryTrackRecord(song) ?: throw IOException("歌曲缺少公开目录标识")

    fun readTrack(raw: JSONObject): Song? {
        val catalog = raw.integer("id") ?: return null
        val platform = raw.optJSONObject("platformSong")
        val data = platform?.optJSONObject("pluginData")
        if (raw.privateTrack() || platform?.privateTrack() == true || data?.privateTrack() == true) return null
        val source = platform?.optString("source", legacySource) ?: legacySource
        // Older Swift catalog rows used typed references before pluginData._id existed.
        val legacyHandle = platform?.let {
            sequenceOf(it.opt("qqMid"), (it.opt("kugouHash") as? String)?.lowercase(), it.opt("kugouAlbumAudioId"),
                it.optJSONObject("qishui")?.opt("trackID"), it.optJSONObject("bodian")?.opt("musicID"))
                .filterIsInstance<String>().firstOrNull(String::isNotBlank)
        }
        val id = data?.optString("_id")?.takeIf(String::isNotBlank)
            ?: legacyHandle ?: platform?.integer("id")?.takeIf { it > 0 }?.toString()
            ?: catalog.takeIf { platform == null && it > 0 }?.toString() ?: return null
        if (catalog == 0L || !valid(source, id) || source == legacySource && id.toLongOrNull() != catalog) return null
        val title = raw.optString("name").ifBlank { platform?.optString("name").orEmpty() }
        if (title.isBlank()) return null
        val artist = platform?.optString("artists").orEmpty().ifBlank {
            (raw.optJSONArray("ar") ?: raw.optJSONArray("artists"))?.filterIsInstance<JSONObject>()?.joinToString(" / ") { it.optString("name") }.orEmpty()
        }
        val album = raw.optJSONObject("al") ?: raw.optJSONObject("album")
        val albumName = album?.optString("name") ?: platform?.optString("album").orEmpty()
        val duration = raw.optLong("dt", raw.optLong("duration")).coerceIn(0, 172800000)
        val art = album?.optString("picUrl").publicArt() ?: platform?.optString("coverURL").publicArt()
        val safe = JSONObject()
        for (key in referenceKeys) handle(platform?.optString(key))?.let { safe.put(key, it) }
        val artistRefs = data?.optJSONArray("_artists")?.filterIsInstance<JSONObject>().orEmpty()
        val albumID = handle(data?.optJSONObject("_album")?.optString("id"))
        val wire = if (safe.length() == 0 && artistRefs.isEmpty() && albumID == null) null else
            JSONObject().put("id", id).put("title", title).put("durationMs", duration).put("kind", "song")
                .put("artists", if (artistRefs.isEmpty()) artist else JSONArray(artistRefs.map {
                    JSONObject().put("id", handle(it.optString("id"))).put("name", it.optString("name"))
                })).put("album", JSONObject().put("id", albumID).put("name", albumName)).put("data", safe)
        return Song(source, id, title, artist, albumName, duration, art, raw = wire?.toString())
    }

    fun offer(record: JSONObject, user: HandoffIdentity): JSONObject? =
        record.optJSONObject("payload")?.takeIf {
            it.matches(user) && uuid(it.optString("queueRevision")) && it.optInt("currentIndex", -2) in -1 until 5000 &&
                it.optDouble("progress") in 0.0..172800.0 && it.optString("repeatMode") in setOf("off","all","one") &&
                it.optJSONObject("currentTrack")?.let(::readTrack) != null
        }

    fun publish(files: SyncRepository, user: HandoffIdentity, state: Playback) {
        val index = state.queue.indexOfFirst { it.id == state.currentId }
        if (index < 0) return
        require(state.queue.size <= 5000)
        val keys = linkedMapOf<Song, Int>()
        val order = state.queue.map { keys.getOrPut(it.song) { keys.size } }
        val tracks = JSONArray(keys.keys.map(::trackRecord))
        val slots = JSONArray(state.queue.map { JSONObject().put("id", it.id).put("source", 0).put("intent", "Normal") })
        fun bound() = JSONObject().put("accountID", user.account).put("androidAccountBinding", user.binding)
        val queue = bound().put("tracks", tracks).put("queue", JSONArray(order)).put("orderedQueue", JSONArray(order))
            .put("playNext", JSONArray()).put("source", JSONObject().put("none", JSONObject()))
            .put("shuffled", state.shuffle).put("automaticOrder", false).put("isFM", false)
            .put("androidSlots", JSONObject().put("version", 1).put("order", JSONArray(order.indices.toList())).put("slots", slots))
        val old = files.ownRecord(SyncDomain.Playback)?.let { offer(it, user) }
        val prior = old?.getString("queueRevision")
        val revision = if (prior != null && files.hasQueue(prior) && files.queue(files.deviceID, prior).similar(queue))
            prior else coda.library.uuid().also { files.writeQueue(it, queue, prior) }
        val payload = bound().put("queueRevision", revision).put("currentIndex", index)
            .put("currentTrack", tracks.getJSONObject(order[index])).put("progress", state.positionMs.coerceAtLeast(0) / 1000.0)
            .put("repeatMode", state.repeat.name.lowercase())
        if (old?.similar(payload) != true) files.publish(SyncDomain.Playback, payload)
    }

    fun receive(files: SyncRepository, id: String, user: HandoffIdentity): Playback {
        val payload = files.pointer(id)?.let { offer(it, user) } ?: throw IOException("接续需要登录同一账号")
        val queue = files.queue(id, payload.getString("queueRevision"))
        require(queue.matches(user))
        require(!queue.optBoolean("shuffled") || !queue.optBoolean("automaticOrder"))
        val table = queue.getJSONArray("tracks")
        val order = queue.getJSONArray("orderedQueue")
        val next = queue.getJSONArray("playNext")
        val base = queue.getJSONArray("queue")
        require(table.length() <= 5000 && order.length() + next.length() <= 5000 && base.length() == order.length())
        val songs = table.map { readTrack(it as JSONObject) ?: throw IOException("不支持的歌曲记录") }
        fun resolve(items: JSONArray) = items.map { songs[(it as Number).toString().toInt()] }
        val ordered = resolve(order).toMutableList()
        require(ordered.groupingBy { it.key }.eachCount() == resolve(base).groupingBy { it.key }.eachCount())
        val current = requireNotNull(readTrack(payload.getJSONObject("currentTrack")))
        var index = payload.getInt("currentIndex")
        require(index in -1 until order.length())
        if (ordered.getOrNull(index)?.key != current.key) {
            require(ordered.size + next.length() < 5000)
            ordered.add(++index, current)
        }
        ordered.addAll(index + 1, resolve(next))
        val entries = ordered.map { QueueItem(it) }
        return Playback(entries, entries[index].id, positionMs = (payload.getDouble("progress") * 1000).roundToLong(),
            repeat = Repeat.valueOf(payload.getString("repeatMode").uppercase()), shuffle = queue.optBoolean("shuffled"))
    }
}

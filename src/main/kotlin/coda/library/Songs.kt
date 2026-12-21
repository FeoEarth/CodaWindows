// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.RecordingCredits
import coda.core.Song
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONString
import java.io.Writer
import java.net.URI
import java.nio.file.InvalidPathException
import java.nio.file.Path

private val sensitive = Regex("cookie|token|password|authorization|credential|secret|signature|headers|session|playurl|audioUrl|streamUrl|accessKey|apiKey", RegexOption.IGNORE_CASE)
private val privateKinds = setOf("cloud", "local")
private const val MAX_RAW_BYTES = 131072

internal class AnalyzedRaw(
    val isPrivate: Boolean, val cleanJson: String?, val credits: RecordingCredits? = null,
) {
    // A populated credits object also consumes an entry, so many tiny
    // responses cannot double the number of resident records. Add a
    // conservative allowance for each list and string in the text budget.
    val slots get() = if (credits == null || credits === RecordingCredits.Empty) 1 else 2
    val chars = cleanJson.orEmpty().length + if (credits == null || slots == 1) 0 else {
        fun List<String>.cost() = sumOf { name -> name.length + 32 }
        96 + credits.isrc.orEmpty().length + credits.aliases.cost() +
            credits.artists.sumOf { person -> 96 + person.name.length + person.aliases.cost() }
    }
}

// Bound the original plugin payloads, cleaned JSON and recording credits together.
// Parsing stays outside the lock. Racing inserts for the same text replace its weight.
internal class RawAnalysisCache(private val maxChars: Int = 4 * 1024 * 1024, private val maxEntries: Int = 4096) {
    private val entries = LinkedHashMap<String, AnalyzedRaw>(128, .75f, true)
    private var chars = 0
    private var slots = 0

    @Synchronized fun clear() {
        entries.clear()
        chars = 0
        slots = 0
    }

    @Synchronized operator fun get(text: String) = entries[text]

    @Synchronized operator fun set(text: String, value: AnalyzedRaw) {
        val previous = entries.put(text, value)
        if (previous == null) chars += text.length
        chars += value.chars - (previous?.chars ?: 0)
        slots += value.slots - (previous?.slots ?: 0)
        while (chars > maxChars || slots > maxEntries) {
            val oldest = entries.pollFirstEntry() ?: break
            chars -= oldest.key.length + oldest.value.chars
            slots -= oldest.value.slots
        }
    }
}

private val rawAnalysisCache = RawAnalysisCache()

internal fun releaseRawAnalysis() = rawAnalysisCache.clear()

internal fun String?.publicArt(): String? = this?.takeIf {
    runCatching {
        val uri = URI(it)
        uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null
    }.getOrDefault(false)
}

internal fun JSONObject.privateTrack() = !isNull("_drive") || !isNull("pc") || !isNull("kugouCloud") ||
    !isNull("cloudId") || optString("_kind") in privateKinds ||
    optString("kind") in privateKinds || optBoolean("privateCloud") || !isNull("localUri")

// Use the same privacy rules for matching, playback, lyrics, links and handoff.
private fun Song.publicCandidate() = kind == "song" && path == null && sourceId != "local" &&
    id.isNotBlank() && title.isNotBlank()

internal fun Song.publicRecording() = publicCandidate() && !privateMetadata()

// On a cache miss, let the matching layer read credits from the same object
// already checked for privacy. No mutable JSON tree or Song survives the call.
internal fun Song.publicCredits(decode: (JSONObject) -> RecordingCredits): RecordingCredits? {
    if (!publicCandidate()) return null
    if (raw == null) return RecordingCredits.Empty
    return analyzeRaw(decode)?.credits
}

private fun Song.analyzeRaw(decode: ((JSONObject) -> RecordingCredits)? = null): AnalyzedRaw? {
    val text = raw ?: return null
    if (text.length > MAX_RAW_BYTES) return AnalyzedRaw(isPrivate = true, cleanJson = null)
    val old = rawAnalysisCache[text]
    if (old != null && (decode == null || old.isPrivate || old.credits != null)) return old
    val obj = runCatching { JSONObject(text) }.getOrNull()
    val priv = obj == null || obj.privateTrack() || obj.optJSONObject("data")?.privateTrack() == true ||
        obj.optJSONObject("pluginData")?.privateTrack() == true
    val cleaned = old?.cleanJson ?: obj?.let { runCatching { (clean(it) as? JSONObject)?.toString() }.getOrNull() }
    // A failed parser must never replace a usable disk payload. A failed
    // privacy/sanitization check must never expose provider data to matching.
    val analyzed = if (priv || cleaned == null) AnalyzedRaw(true, cleaned)
        else AnalyzedRaw(false, cleaned, decode?.invoke(obj))
    rawAnalysisCache[text] = analyzed
    return analyzed
}

internal fun Song.privateMetadata(): Boolean = analyzeRaw()?.isPrivate ?: false

private fun clean(node: Any, depth: Int = 0): Any? {
    if (depth > 20) return null
    return when (node) {
        is JSONObject -> JSONObject().also { result ->
            for (key in node.keySet()) if (!sensitive.containsMatchIn(key))
                result.put(key, clean(node.get(key), depth + 1))
        }
        is JSONArray -> JSONArray().also { result -> node.forEach { result.put(clean(it, depth + 1)) } }
        is String -> node.takeUnless { it.contains("://") || it.startsWith("//") || it.startsWith("Bearer ", true) }
        else -> node
    }
}

private class PreformattedJson(private val value: String) : JSONString {
    override fun toJSONString(): String = value
}

// Both the object API (backup, sync) and streamed files use the same
// sanitization and string fields. Never emit a plugin's original JSON.
internal fun Song.sanitizeForCatalog(): Song {
    val analyzed = analyzeRaw()
    val nextKind = if (kind == "song" && analyzed?.isPrivate == true) "cloud" else kind
    val nextCover = if (sourceId == "local") cover else cover.publicArt()
    val nextPath = path.takeIf { sourceId == "local" }
    val clean = analyzed?.cleanJson
    if (nextKind == kind && nextCover === cover && nextPath === path && clean === raw) return this
    return copy(cover = nextCover, path = nextPath, raw = clean, kind = nextKind)
}

private inline fun Song.diskStrings(add: (String, String) -> Unit) {
    add("source", sourceId)
    if (installation.isNotEmpty()) add("installation", installation)
    add("id", id)
    add("title", title)
    add("artist", artist)
    add("album", album)
    albumArtist?.let { add("albumArtist", it) }
    cover?.let { add("cover", it) }
    path?.let { add("path", it) }
    add("kind", kind)
    add("account", accountId)
}

private inline fun Song.diskObject(format: (String) -> Any): JSONObject {
    val track = sanitizeForCatalog()
    val row = JSONObject().put("duration", track.durationMs)
    track.diskStrings { key, value -> row.put(key, value) }
    track.raw?.let { row.put("raw", format(it)) }
    return row
}

internal fun Song.toDisk(): JSONObject = diskObject(::JSONObject)
internal fun Song.toDiskForJson(): JSONObject = diskObject(::PreformattedJson)

// Keep a complete queue or catalog write independent of the number of
// per-song JSON objects. All field names are literals from diskStrings.
internal fun Writer.songRow(song: Song, extra: (Writer.() -> Unit)? = null) {
    val track = song.sanitizeForCatalog()
    write("{\"duration\":")
    write(track.durationMs.toString())
    track.diskStrings { key, value ->
        write(",\"")
        write(key)
        write("\":")
        JSONObject.quote(value, this)
    }
    track.raw?.let {
        write(",\"raw\":")
        write(it)
    }
    extra?.invoke(this)
    write("}")
}

internal fun JSONObject.fromDisk() = DiskSongReader().read(this)

// Scope reuse to a single file read. Never share by song ID alone: local paths,
// account, installation and metadata may differ between lists or history events.
internal class DiskSongReader {
    private val labels = HashMap<String, String>()
    private val songs = HashMap<Song, Song>()

    private fun label(text: String): String =
        if (text.length > 256 || labels.size >= 16_384) text else labels.getOrPut(text) { text }

    fun read(row: JSONObject): Song = with(row) {
        val track = Song(
            label(getString("source")), getString("id"), getString("title"), label(optString("artist")),
            label(optString("album")), optLong("duration"), opt("cover") as? String, opt("path") as? String,
            optJSONObject("raw")?.toString(), label(optString("kind", "song")), label(optString("account")),
            label(optString("installation")), (opt("albumArtist") as? String)?.let(::label)
        )
        if (songs.size >= 65_536) songs[track] ?: track else songs.getOrPut(track) { track }
    }
}

/** Local library rows may be unmatched backups. A missing or illegal path is not a filesystem location. */
internal fun Song.localFile(): Path? = path?.storedPathOrNull()

internal fun String.storedPathOrNull(): Path? {
    if (isBlank()) return null
    return try {
        Path.of(this)
    } catch (_: InvalidPathException) {
        null
    }
}

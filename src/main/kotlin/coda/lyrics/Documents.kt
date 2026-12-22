// SPDX-License-Identifier: AGPL-3.0-or-later
// Line and word encoding adapted from Coda Android LyricCache.kt.
package coda.lyrics

import coda.library.atomicWrite
import org.json.*
import java.io.File

internal object LyricCodec {
    private const val PARSER = 3
    private fun legacy(json: JSONObject) = json.optInt("parser",0) < PARSER
    private fun words(parts: List<LyricSyllable>) = JSONArray(parts.map { word ->
        JSONArray(listOf(word.time, word.duration, word.text, word.timing.name, word.authoredOnset))
    })

    private fun words(parts: JSONArray?): List<LyricSyllable> = (0 until (parts?.length() ?: 0)).mapNotNull { index ->
        parts?.optJSONArray(index)?.let { word ->
            val origin = LyricTimingOrigin.entries.firstOrNull { it.name == word.optString(3) } ?: LyricTimingOrigin.Original
            LyricSyllable(word.getLong(0), word.getLong(1), word.getString(2), origin,
                word.optBoolean(4, origin == LyricTimingOrigin.Original))
        }
    }

    fun encodeDocument(document: LyricDocument) = JSONObject().put("parser", PARSER).put("plain", document.plain)
        .put("instrumental", document.instrumental).put("rows", JSONArray(document.lines.map { row ->
            JSONObject().put("at", row.time).put("text", row.text).put("duration", row.duration)
                .put("translation", row.translation).put("reading", row.romanization)
                .put("words", words(row.syllables)).apply {
                    if (row.background) put("background", true)
                    row.agent?.let { put("agent", JSONArray(listOf(it.id, it.name, it.group, it.flipped))) }
                    if (row.romanizationSyllables.isNotEmpty()) put("ruby", words(row.romanizationSyllables))
                }
        }))

    fun decodeDocument(json: JSONObject, recording: Track? = null): LyricDocument = LyricDocument(
        json.optJSONArray("rows").objects().map { row ->
            val agent = row.optJSONArray("agent")?.let { LyricAgent(it.getString(0), it.getString(1), it.getBoolean(2), it.getBoolean(3)) }
            LyricLine(row.getLong("at"), row.getString("text"), row.displayText("translation"), row.displayText("reading"),
                words(row.optJSONArray("words")), row.optLong("duration").takeUnless { row.isNull("duration") },
                agent, row.optBoolean("background"), words(row.optJSONArray("ruby")))
        },
        json.displayText("plain"), json.optBoolean("instrumental"),
    ).let { if (legacy(json)) LyricRepair.clean(it, legacy = true, track = recording) else it }
}

// Approximate retained text and row/word objects, including the parallel
// pronunciation track. File size alone misses the cost of parsed karaoke data.
internal fun LyricSelection.cacheWeight(): Long {
    fun words(values: List<LyricSyllable>) = values.sumOf { 96L + 2L * it.text.length }
    return 512L + 2L * (document.plain.orEmpty().length + recording?.opaqueData.orEmpty().length) +
        document.lines.sumOf { line ->
            192L + 2L * (line.text.length + line.translation.orEmpty().length + line.romanization.orEmpty().length) +
                words(line.syllables) + words(line.romanizationSyllables)
        }
}

internal class Documents(private val folder: File, private val storage: coda.library.StoragePaths? = null) {
    private data class CachedDocument(val lastModified: Long, val size: Long, val selection: LyricSelection)
    private val resolved = FastLruCache<Pair<String, Boolean>, CachedDocument>(24, 3L * 1024 * 1024) { it.selection.cacheWeight() }

    private val area = coda.library.StorageArea.Lyrics
    private fun path(id: String, pinned: Boolean): File {
        val parent = if (pinned) folder else storage?.managed(area)?.checked()?.toFile() ?: folder
        return File(parent, (if (pinned) "chosen-" else "auto-") + id + ".json")
    }

    // Keep previously cached lyrics available offline after changing drives.
    private fun lookup(id: String, pinned: Boolean, allowStale: Boolean): File? {
        fun File.regular() = java.nio.file.Files.isRegularFile(toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS)
        val file = runCatching { path(id,pinned) }.getOrNull()
        if (file != null && file.regular()) return file
        if (pinned || !allowStale || storage == null) return null
        val name = "auto-$id.json"
        File(folder,name).takeIf { it.regular() }?.let { return it }
        return storage.folders.asReversed().firstNotNullOfOrNull { dir ->
            if (dir.area != area || dir.path == storage.current(area)) null
            else runCatching { dir.checked().resolve(name).toFile().takeIf { it.regular() } }.getOrNull()
        }
    }

    fun existsValid(id: String, pinned: Boolean, allowStale: Boolean): Boolean {
        val file = lookup(id,pinned,allowStale) ?: return false
        val size = file.length()
        if (size !in 1..8_388_608) return false
        if (!pinned && !allowStale && System.currentTimeMillis() - file.lastModified() !in 0..86_400_000L) return false
        val key = id to pinned
        resolved[key]?.takeIf { it.lastModified == file.lastModified() && it.size == size }?.let { return true }
        return read(id, pinned, allowStale) != null
    }

    fun read(id: String, pinned: Boolean, allowStale: Boolean): LyricSelection? = runCatching {
        val file = lookup(id,pinned,allowStale) ?: return null
        val size = file.length()
        if (size !in 1..8_388_608) return null
        val mtime = file.lastModified()
        if (!pinned && !allowStale && System.currentTimeMillis() - mtime !in 0..86_400_000L) return null
        val key = id to pinned
        resolved[key]?.takeIf { it.lastModified == mtime && it.size == size }?.let { return it.selection }
        val row = file.bufferedReader().use { JSONObject(JSONTokener(it)) }
        val document = LyricCodec.decodeDocument(row)
        LyricSelection(LyricSource(row.getString("source")), null, document,
            LyricMatch(104.0, if (pinned) LyricConfidence.Manual else LyricConfidence.Direct),
            LyricQuality.evaluate(document, 0)).also {
            resolved[key] = CachedDocument(file.lastModified(), size, it)
        }
    }.getOrNull()

    fun write(id: String, value: LyricSelection, pinned: Boolean) {
        val names = (listOf(value.source) + value.supplementalSources).joinToString(" + ") { it.name }
        val row = LyricCodec.encodeDocument(value.document).put("source", names + value.contributor?.let { " · $it" }.orEmpty())
        val bytes = row.toString().toByteArray()
        require(bytes.size <= 8_388_608)
        val target = path(id, pinned)
        target.toPath().toAbsolutePath().atomicWrite(bytes)
        resolved[id to pinned] = CachedDocument(target.lastModified(), target.length(), value)
    }

    fun delete(id: String, pinned: Boolean): Boolean {
        resolved.remove(id to pinned)
        return runCatching { path(id, pinned).delete() }.getOrDefault(false)
    }

    fun clearCache() { resolved.clear() }
}

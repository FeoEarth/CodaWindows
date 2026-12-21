// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import org.json.JSONObject
import java.nio.file.Path

private val hashFormat = Regex("[0-9a-f]{64}")

internal fun JSONObject.digests(name: String): Map<String, String> {
    val obj = optJSONObject(name) ?: return emptyMap()
    return buildMap {
        for (key in obj.keySet()) {
            val digest = obj.optString(key)
            if (hashFormat.matches(digest)) put(key, digest)
        }
    }
}

private fun CollectionState.localRefs() =
    (favorites.asSequence() + history.asSequence() + playlists.asSequence().flatMap { it.songs })
        .filter { it.sourceId == "local" }.associateBy { it.key }

/** Only reference tracks used in the backup. Never use a backup as a source of filesystem paths. */
internal fun Catalog.backupJson(): JSONObject {
    val hashes = JSONObject()
    val refs = view.localRefs()
    for ((key, digest) in pendingDigests) if (key in refs) hashes.put(key, digest)
    for (entry in entries) if (entry.song.key in refs) hashes.put(entry.song.key, entry.digest)
    return view.collection(portable = true).put("localDigests", hashes)
}

internal fun Catalog.writeBackup(file: Path) {
    val bytes = backupJson().toString().toByteArray()
    require(bytes.size <= 128 * 1024 * 1024) { "备份文件过大" }
    file.toAbsolutePath().atomicWrite(bytes)
}

// A digest is a fallback for a new library, not permission to collapse copies.
// Keep unresolved rows without paths or artwork so they remain visible and safe.
internal fun Catalog.resolvePending(): Catalog {
    if (pendingDigests.isEmpty()) return this
    val refs = view.localRefs()
    val wanted = pendingDigests.filterKeys { refs[it]?.path == null && it in refs }
    if (wanted.isEmpty()) return copy(pendingDigests = emptyMap())
    val unique = wanted.values.groupingBy { it }.eachCount()
    val candidates = entries.filter { !it.missing && it.digest in unique }.groupBy { it.digest }
    val matches = buildMap {
        for ((key, digest) in wanted) {
            val song = candidates[digest]?.singleOrNull()?.song ?: continue
            if (unique[digest] == 1 && song.key !in refs) put(key, song)
        }
    }
    return copy(pendingDigests = wanted).bind(matches)
}

internal fun Catalog.linkLocal(pending: Song, song: Song): Catalog {
    val refs = view.localRefs()
    // The scan may already have resolved this item by its unique digest.
    if (refs[pending.key] != pending && refs[song.key] == song) return this
    require(refs[pending.key] == pending && entries.any { !it.missing && it.song == song }) {
        "本地歌曲已变更，请重新选择"
    }
    return bind(mapOf(pending.key to song))
}

private fun Catalog.bind(matches: Map<String, Song>): Catalog {
    if (matches.isEmpty()) return this
    fun List<Song>.bound() = map { matches[it.key] ?: it }.distinctBy { it.key }
    return copy(pendingDigests = pendingDigests - matches.keys, view = view.copy(
        favorites = view.favorites.bound(), history = view.history.bound(),
        playlists = view.playlists.map { it.copy(songs = it.songs.bound()) }))
}

internal data class RestorePlan(val next: Catalog, val preview: RestorePreview)

internal fun Catalog.planRestore(json: JSONObject): RestorePlan {
    val local = activeByKey
    val imported = view.importCollection(json) { track ->
        if (track.sourceId == "local") {
            require(track.kind == "song" && track.accountId.isEmpty() && track.id.isNotBlank()) { "本地歌曲编号无效" }
            local[track.key]?.song ?: track.copy(path = null, cover = null, raw = null, installation = "")
        } else track.copy(path = null).sanitizeForCatalog()
    }
    val next = copy(view = imported, pendingDigests = json.digests("localDigests")).resolvePending()
    val refs = next.view.localRefs()
    val matched = refs.values.count { it.path != null && it.key in local }
    // Recheck both sides under the writer lock. Exclude unrelated download progress
    // and listening events so they cannot invalidate a reviewed restore.
    val fingerprint = sha256(sha256(json.toString()) + sha256(view.collection().toString()) +
        sha256(next.view.collection().toString()))
    return RestorePlan(next, RestorePreview(next.view.favorites.size, next.view.history.size,
        next.view.playlists.size, matched, refs.size - matched, fingerprint))
}

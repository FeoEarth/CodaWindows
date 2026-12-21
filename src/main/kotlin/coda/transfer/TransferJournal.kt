// SPDX-License-Identifier: AGPL-3.0-or-later
// Based on FeoEarth/CodaAndroid transfer/TransferJournal.kt.
package coda.transfer

import coda.core.Song
import coda.plugins.PluginCipher
import coda.plugins.atomicWrite
import coda.system.dataRoot
import org.json.JSONArray
import coda.core.Entry
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

private val digestSha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
private val digestHex = java.util.HexFormat.of()

internal fun digest(vararg values: Any): String {
    val md = digestSha256.get()
    md.reset()
    return digestHex.formatHex(md.digest(JSONArray(values.toList()).toString().toByteArray()))
}
internal fun Song.fingerprint() = digest(id,title,artist,album,durationMs,identityCode())
private fun Song.identityCode() = raw?.let { text ->
    if (!text.contains("\"isrc\"")) return@let ""
    JSONObject(text).let {
        it.optString("isrc").ifBlank { it.optJSONObject("data")?.optString("isrc").orEmpty() }
    }
}.orEmpty()

/** Persist only identities of proposed/confirmed writes. Never persist wire data or credentials. */
internal class TransferJournal(
    route: String, root: File = dataRoot.resolve("transfer").toFile(), private val cipher: PluginCipher = PluginCipher(),
) {
    private val scope = "playlist-v1/$route"
    private val file = File(root,digest(scope) + ".bin")
    private var cachedSnapshot: JSONObject? = null
    private var cachedMtime = -1L
    private var cachedLength = -1L
    init { require(root.isDirectory || root.mkdirs()) }
    @Synchronized private fun load(): JSONObject {
        if (!file.exists()) {
            cachedSnapshot = null
            cachedMtime = -1L
            cachedLength = -1L
            return JSONObject()
        }
        val length = file.length()
        require(length in 1..8_388_608)
        val mtime = file.lastModified()
        cachedSnapshot?.takeIf { cachedMtime == mtime && cachedLength == length }?.let { return it }
        val loaded = cipher.openPlugin(scope,file.readBytes())
        cachedSnapshot = loaded
        cachedMtime = mtime
        cachedLength = length
        return loaded
    }
    @Synchronized fun read(id: String, target: String? = null) = decode(load(),id,target)
    @Synchronized fun readAll(sources: List<Entry>): Map<String,Link> {
        val snapshot = load()
        return sources.associate { it.id to decode(snapshot,it.id) }
    }
    private fun archiveKey(id: String, target: String) = "target-" + digest(id,target)
    private fun decode(snapshot: JSONObject,id: String,target: String? = null): Link {
        val current = snapshot.optJSONObject(digest(id)) ?: return Link()
        val record = if (target == null || current.getString("target") == target) current
            else snapshot.optJSONObject(archiveKey(id,target)) ?: current
        fun ids(field: String) = record.getJSONArray(field).map { it as String }.toSet()
        return Link(record.getString("target"),record.getString("creating"),record.getLong("sent"),
            ids("pending"),ids("confirmed"))
    }
    // Save a manual decision as a fingerprint. A new search must produce the same song
    // before it can be selected again. Never replay old wire payloads under another login.
    @Synchronized fun corrections(id: String) = load().optJSONObject("choices-"+digest(id)) ?: JSONObject()
    @Synchronized fun correct(id: String, row: RowMatch, query: String?) {
        val root = load()
        val key = "choices-"+digest(id)
        val choices = root.optJSONObject(key) ?: JSONObject()
        val track = row.song.fingerprint()
        when {
            row.skip -> choices.put(track,JSONObject().put("skip",true))
            row.manual != null -> choices.put(track,JSONObject().put("hit",row.manual.fingerprint()).put("query",query))
            else -> choices.remove(track)
        }
        store(root.put(key,choices))
    }
    // Keep the last target at the original key for existing installations and the default selection.
    // Switching playlists must not turn unconfirmed or manually removed songs into fresh additions.
    @Synchronized fun save(id: String, state: Link, archive: Boolean = true): Link {
        val root = load()
        val previous = decode(root,id)
        if (archive && previous.target.isNotBlank() && previous.target != state.target)
            root.put(archiveKey(id,previous.target),root.getJSONObject(digest(id)))
        val record = JSONObject().put("target",state.target).put("creating",state.creating).put("sent",state.sent)
            .put("pending",JSONArray(state.pending)).put("confirmed",JSONArray(state.confirmed))
        store(root.put(digest(id),record))
        return previous
    }
    private fun store(root: JSONObject) {
        val bytes = cipher.sealPlugin(scope,root)
        require(bytes.size <= 8_388_608)
        atomicWrite(file,bytes)
        cachedSnapshot = root
        cachedMtime = file.lastModified()
        cachedLength = file.length()
    }
}

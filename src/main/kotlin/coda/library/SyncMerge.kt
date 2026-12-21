// SPDX-License-Identifier: AGPL-3.0-or-later
// Device revision semantics adapted from FeoEarth/CodaAndroid.
package coda.library

import coda.network.SourceAddresses
import coda.core.*
import org.json.JSONObject
import java.util.concurrent.CancellationException

private fun JSONObject.revision() = requireNotNull(SettingRevision.decode(optJSONObject("revision")))
private fun Song.record(): JSONObject? = HandoffCodec.tryTrackRecord(this)
private val accountSourcePattern = Regex("[a-z0-9._-]{1,64}")

private fun CollectionState.fields(): JSONObject {
    val fields = JSONObject()
    fun add(prefix: String, songs: List<Song>) {
        for (song in songs) song.record()?.let { fields.put("$prefix/${sha256(song.copy(accountId = "").key)}", it) }
    }
    add("favorite", favorites.reversed())
    for (list in playlists) {
        fields.put("name/${list.id}", JSONObject().put("name", list.name))
        add("member/${list.id}", list.songs)
    }
    return fields
}

private fun CollectionState.applyFields(merged: JSONObject): CollectionState {
    val rows = merged.keySet().filter { !merged.getJSONObject(it).isNull("value") }
        .sortedWith(compareBy<String> { merged.getJSONObject(it).revision() }.thenBy { it })
    val rowsByPrefix = HashMap<String, ArrayList<String>>()
    for (key in rows) {
        val prefix = if (key.startsWith("member/")) {
            val slash = key.indexOf('/', 7)
            if (slash > 0) key.substring(0, slash) else ""
        } else key.substringBefore('/')
        rowsByPrefix.getOrPut(prefix) { arrayListOf() }.add(key)
    }
    val playlistsById = playlists.associateBy { it.id }
    fun value(key: String) = merged.getJSONObject(key).getJSONObject("value")
    fun songs(prefix: String, existing: List<Song>, reverse: Boolean = false): List<Song> {
        val (exportable, privateOnly) = existing.partition { it.record() != null }
        val byKey = exportable.groupBy { it.copy(accountId = "").key }
        val group = rowsByPrefix[prefix].orEmpty()
        val imported = group.flatMap {
            val song = requireNotNull(HandoffCodec.readTrack(value(it)))
            require(it == "$prefix/${sha256(song.copy(accountId = "").key)}")
            byKey[song.key] ?: listOf(song)
        }
        return privateOnly + if (reverse) imported.reversed() else imported
    }
    val lists = rowsByPrefix["name"].orEmpty().map { key ->
        val id = key.substringAfter('/')
        require(HandoffCodec.uuid(id))
        val old = playlistsById[id]
        val name = value(key).getString("name")
        require(name.isNotBlank() && name.length <= 200)
        Playlist(id, name, songs("member/$id", old?.songs.orEmpty()))
    }
    return copy(favorites = songs("favorite", favorites, true), playlists = lists)
}

internal class SyncMerge(private val files: SyncRepository, private val data: Catalog) {
    private val ledger = JSONObject(data.ledger.toString())
    private val pending = mutableMapOf<SyncDomain, JSONObject>()
    private val codec = PortableSettingsCodec

    private fun merge(domain: SyncDomain, current: JSONObject): JSONObject {
        val library = domain == SyncDomain.Library
        val prior = data.ledger.optJSONObject(domain.file) ?: JSONObject()
        val merged = JSONObject()
        var own: JSONObject? = null
        fun include(fields: JSONObject) {
            for (key in fields.keySet()) {
                val row = fields.getJSONObject(key)
                val stamp = row.revision()
                files.observe(stamp)
                require((library && row.has("value") && row.isNull("value")) || row.optJSONObject("value") != null)
                val old = merged.optJSONObject(key)
                if (old == null || old.revision() < stamp) merged.put(key, row)
                else if (old.revision() == stamp) require(old.similar(row)) { "同步记录存在冲突" }
            }
        }
        include(prior)
        for (record in files.records(domain)) {
            if (record.isNull("payload")) continue
            val fields = record.getJSONObject("payload").getJSONObject("fields")
            include(fields)
            if (record.revision().deviceID == files.deviceID) own = fields
        }
        // Wi-Fi (Swift) and legacy quality (Android) describe the same single desktop setting.
        // Compare against the actual applied value so a second pass cannot echo the other alias.
        val applied = ledger.optString("lastQuality")
        val qualityChanged = if (applied.isNotBlank()) applied != current.optString(codec.QUALITY, current.optString(codec.WIFI))
            else !merged.has(codec.QUALITY) && !merged.has(codec.WIFI)
        // Imported rows retain their original author. Only locally changed fields get a new stamp.
        for (key in current.keySet() + prior.keySet()) {
            val previous = prior.optJSONObject(key)
            if (library) {
                val value = current.optJSONObject(key)
                if (value == null && previous?.isNull("value") != false) continue
                if (value != null && previous?.optJSONObject("value")?.similar(value) == true) continue
                if (previous == null && merged.has(key)) continue
                merged.put(key, JSONObject().put("value", value ?: JSONObject.NULL).put("revision", files.nextRevision().encode()))
            } else {
                val value = current.opt(key) ?: continue
                if (key == codec.WIFI || key == codec.QUALITY) {
                    if (!qualityChanged) continue
                } else {
                    if (previous == null && merged.has(key)) continue
                    if (codec.decode(key, previous)?.second == value) continue
                }
                val row = codec.encode(value, files.nextRevision())
                if (codec.decode(key, row) != null) merged.put(key, row)
            }
        }
        ledger.put(domain.file, merged)
        if (own?.similar(merged) != true) pending[domain] = JSONObject().put("fields", merged)
        return merged
    }

    fun collect(preferences: Map<String, Any>, apply: (Map<String, Any>) -> Unit): Catalog {
        val view = if ("library" in data.disabled) data.view else data.view.applyFields(merge(SyncDomain.Library, data.view.fields()))
        val values = JSONObject(preferences)
        val quality = preferences[codec.QUALITY] as? String
        if (quality != null) {
            // Swift represents "highest" per network. Older Android builds use a separate flag.
            if (quality == "highest") values.remove(codec.QUALITY)
            values.put(codec.WIFI, if (quality == "jymaster") "master" else quality)
        }
        val settings = if ("preferences" in data.disabled) JSONObject() else merge(SyncDomain.Preferences, values)
        val remote = if ("listening" in data.disabled) data.remote else listening()
        val projection = settings.keySet().mapNotNull { key ->
            codec.decode(key, settings.getJSONObject(key))?.let { key to it.second }
        }.toMap().toMutableMap()
        val wifi = codec.decode(codec.WIFI, settings.optJSONObject(codec.WIFI))
        val legacy = codec.decode(codec.QUALITY, settings.optJSONObject(codec.QUALITY))
        if (wifi != null && (legacy == null || wifi.first > legacy.first)) {
            projection[codec.QUALITY] = if (wifi.second == "master") "jymaster" else wifi.second
        }
        projection.remove(codec.WIFI)
        if ("preferences" !in data.disabled && quality != null)
            ledger.put("lastQuality", projection[codec.QUALITY] ?: quality)
        files.checkActive()
        if (projection.isNotEmpty()) apply(projection)
        return data.copy(view = view, ledger = ledger, remote = remote)
    }

    fun publish() {
        for ((domain, payload) in pending) files.publish(domain, payload)
    }

    private fun listening(): List<ListeningEvent> {
        val codec = ListeningSnapshotCodec
        val own = codec.fileName(files.deviceID)
        val names = files.listeningNames()
        val stamp = data.events.maxOfOrNull { it.startedAt + it.heardMs } ?: data.clearedAt
        val snapshot = codec.encode(files.deviceID, files.deviceName, stamp, data.events.asSequence())
        if (own in names) {
            val old = files.readListening(own)
            require(old.getJSONObject("device").getString("id") == files.deviceID)
            if (!old.similar(snapshot)) files.writeListening(own, snapshot)
        } else if (snapshot.getJSONArray("events").length() > 0) files.writeListening(own, snapshot)
        val events = mutableListOf<ListeningEvent>()
        for (name in names) {
            val device = codec.fileDevice(name) ?: continue
            if (device.equals(files.deviceID, true)) continue
            try {
                val remote = codec.decode(files.readListening(name), device, files.deviceID)
                events += remote.events.map { it.copy(device = remote.device, deviceName = remote.name) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                files.failures++
                events += data.remote.filter { it.device.equals(device, true) }
            }
        }
        return events.sortedByDescending { it.startedAt }.distinctBy { it.id }.take(20000)
    }
}

private fun visibleIndex(url: String) = runCatching {
    val uri = java.net.URI(url)
    url.length <= 16384 && uri.scheme == "https" && uri.userInfo == null && uri.fragment == null &&
        uri.query == null && SourceAddresses.domain(uri.host.lowercase())
}.getOrDefault(false)

/** Android PluginSyncSource, restricted to indexes. Never download an untrusted package on sync. */
internal fun SyncRepository.syncIndexes(
    prior: JSONObject, current: List<String>, apply: (List<String>, List<String>) -> Unit,
): JSONObject {
    val domain = SyncDomain.Plugins
    val merged = JSONObject()
    var own: JSONObject? = null
    fun include(entries: JSONObject) {
        for (id in entries.keySet()) {
            if (!id.startsWith("index:")) continue
            val url = id.removePrefix("index:")
            if (!visibleIndex(url)) continue
            val entry = entries.getJSONObject(id)
            val stamp = entry.revision()
            observe(stamp)
            if (!entry.isNull("value")) {
                val value = entry.getJSONObject("value")
                require(value.length() == 1 && value.getString("index") == url)
            }
            val old = merged.optJSONObject(id)
            if (old == null || old.revision() < stamp) {
                merged.put(id, JSONObject().put("revision", stamp.encode()).put("value", entry.opt("value")))
            }
        }
    }
    include(prior)
    for (record in records(domain)) {
        if (record.isNull("payload")) continue
        val entries = record.getJSONObject("payload").getJSONObject("entries")
        include(entries)
        if (record.revision().deviceID == deviceID) own = entries
    }
    val local = current.filter(::visibleIndex).toSet()
    for (id in prior.keySet() + local.map { "index:$it" }) {
        val url = id.removePrefix("index:")
        val present = url in local
        if (prior.has(id)) {
            if (present != prior.getJSONObject(id).isNull("value")) continue
        } else if (merged.optJSONObject(id)?.isNull("value") == false) continue
        val entry = JSONObject().put("revision", nextRevision().encode())
        if (present) entry.put("value", JSONObject().put("index", url))
        merged.put(id, entry)
    }
    val updated = merged.keySet().filterNot { merged.getJSONObject(it).isNull("value") }
        .map { it.removePrefix("index:") }.toSet()
    require(updated.size <= 64) { "订阅数量超出限制" }
    checkActive()
    if (local != updated) apply((updated - local).toList(), (local - updated).toList())
    val outbound = JSONObject(merged.toString())
    for (key in own?.keySet().orEmpty()) if (!key.startsWith("index:")) outbound.put(key, requireNotNull(own).get(key))
    if (own?.similar(outbound) != true && outbound.length() > 0)
        publish(domain, JSONObject().put("entries", outbound))
    return merged
}

/** Display-only hints. Never create a session from a folder or publish login IDs or secrets. */
internal fun SyncRepository.accountHints(accounts: List<Account>): List<String> {
    val local = accounts.mapNotNull { account ->
        val source = account.sourceId.takeIf { accountSourcePattern.matches(it) } ?: return@mapNotNull null
        val name = account.name.trim().take(96)
        if (name.isEmpty() || name == account.id || name.any(Char::isISOControl)) return@mapNotNull null
        JSONObject().put("source", source).put("nickname", name)
    }
    val payload = JSONObject().put("profiles", org.json.JSONArray(local))
    var own: JSONObject? = null
    val results = mutableListOf<String>()
    for (record in records(SyncDomain.Profiles)) {
        val data = record.optJSONObject("payload") ?: continue
        if (record.revision().deviceID == deviceID) {
            own = data
            continue
        }
        val rows = data.optJSONArray("profiles") ?: continue
        val device = record.getString("deviceName").filterNot(Char::isISOControl).take(50)
        for (row in rows.filterIsInstance<JSONObject>().take(100)) {
            val source = row.optString("source")
            val name = row.optString("nickname")
            if (accountSourcePattern.matches(source) && name.isNotBlank() && name.none(Char::isISOControl))
                results += "$device  ·  $source  ·  ${name.take(96)}"
        }
    }
    if (own?.similar(payload) != true) publish(SyncDomain.Profiles, payload)
    return results.distinct().take(100)
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class PluginIndexEntry(
    val id: String,
    val name: String,
    val version: String,
    val description: String?,
    val author: String?,
    val url: String,
    val sha256: String?,
    val indexUrl: String?,
    val host: String? = null,
) {
    val compatible get() = runCatching { requirePluginHost(host) }.isSuccess
    fun json() = JSONObject().put("host", host).put("id", id).put("name", name).put("version", version)
        .put("description", description).put("author", author).put("url", url).put("sha256", sha256)

    companion object {
        fun parse(row: JSONObject, indexUrl: String?): PluginIndexEntry {
            val id = row.pluginString("id").also(::validatePluginId)
            val version = row.pluginString("version").also(::validatePluginVersion)
            val url = lxHttpsUrl(row.pluginString("url")).toASCIIString()
            val hash = row.pluginOptional("sha256")?.lowercase()
            require(hash == null || pluginHashPattern.matches(hash)) { "插件 $id 的 SHA-256 无效" }
            return PluginIndexEntry(
                id, row.pluginString("name"), version, row.pluginOptional("description"), row.pluginOptional("author"),
                url, hash, indexUrl, row.pluginOptional("host"),
            )
        }
    }
}

internal val pluginHashPattern = Regex("[0-9a-f]{64}")

internal data class PluginIndex(
    val url: String,
    val name: String,
    val entries: List<PluginIndexEntry>,
    val fetchedAt: Long,
) {
    fun requireRetainedHashes(previous: PluginIndex) {
        val pinned = previous.entries.filter { it.sha256 != null }.mapTo(hashSetOf()) { it.id }
        entries.firstOrNull { it.id in pinned && it.sha256 == null }?.let {
            throw PackageReadFailure("package-hash", "插件源缺少原有 SHA-256，已保留原插件源").forEntry(it)
        }
    }

    fun json() = JSONObject().put("url", url).put("name", name).put("fetchedAt", fetchedAt)
        .put("plugins", JSONArray(entries.map { it.json() }))

    companion object {
        fun parse(url: String, json: JSONObject, fetchedAt: Long = System.currentTimeMillis()): PluginIndex {
            val fallback = if (url.startsWith("local:")) url.removePrefix("local:") else lxHttpsUrl(url).host
            val name = json.pluginOptional("name")?.takeIf { it.isNotBlank() } ?: fallback
            val rows = json.getJSONArray("plugins")
            require(rows.length() <= 2048) { "插件源条目过多" }
            val seen = mutableSetOf<String>()
            val entries = List(rows.length()) {
                val entry = PluginIndexEntry.parse(rows.getJSONObject(it), url)
                require(seen.add(entry.id)) { "插件源中 id 重复：${entry.id}" }
                entry
            }
            return PluginIndex(url, name, entries, fetchedAt)
        }
    }
}

/** Key by index URL, never by plugin id. Two subscriptions can independently offer the same id. */
internal class PluginSubscriptions(private val folder: File, private val vault: PluginCipher) {
    private val file = File(folder, "subscriptions")
    // The whole set is one encrypted document. A merge cannot partially remove subscriptions,
    // even if the process dies between validation and publication.
    private val saved by lazy {
        val result = linkedMapOf<String, PluginIndex>()
        if (file.exists()) {
            require(file.length() <= 8L * PLUGIN_DOCUMENT_LIMIT)
            val rows = vault.openPlugin("subscriptions", file.readBytes()).getJSONArray("indexes")
            require(rows.length() <= 64)
            repeat(rows.length()) { i ->
                val row = rows.getJSONObject(i)
                val index = PluginIndex.parse(row.pluginString("url"), row, row.getLong("fetchedAt"))
                require(result.put(index.url, index) == null)
            }
        }
        result
    }

    @Synchronized
    fun list() = saved.values.sortedBy { it.fetchedAt }

    private fun encode(next: Map<String, PluginIndex>): ByteArray {
        require(next.size <= 64) { "最多订阅 64 个插件源" }
        val rows = JSONArray()
        next.values.forEach { index ->
            val row = index.json()
            require(row.toString().toByteArray().size <= PLUGIN_DOCUMENT_LIMIT * 2) { "插件源缓存超出限制" }
            rows.put(row)
        }
        val payload = vault.sealPlugin("subscriptions", JSONObject().put("indexes", rows))
        require(payload.size <= 8L * PLUGIN_DOCUMENT_LIMIT) { "插件源缓存超出限制" }
        return payload
    }

    private fun commit(next: Map<String, PluginIndex>) {
        val bytes = encode(next)
        require(folder.isDirectory || folder.mkdirs()) { "无法写入插件源" }
        atomicWrite(file, bytes)
        saved.clear()
        saved.putAll(next)
    }

    @Synchronized
    fun save(index: PluginIndex, replacing: PluginIndex? = null) {
        if (replacing != null) {
            require(saved[index.url] === replacing) { "插件源已变更，请重新选择" }
        } else {
            // A pasted or re-imported URL can replace an existing subscription without a refresh.
            saved[index.url]?.let(index::requireRetainedHashes)
        }
        commit(saved + (index.url to index))
    }

    @Synchronized
    fun remove(url: String) {
        if (url in saved) commit(saved - url)
    }

    @Synchronized
    fun merge(additions: Set<String>, removals: Set<String>, apply: Boolean) {
        require(additions.size <= 64 && additions.intersect(removals).isEmpty()) { "插件源数量超限或存在冲突" }
        val next = (saved - removals).toMutableMap()
        for (url in additions + removals) {
            require(syncedPluginAddress(url) != null)
            val target = lxHttpsUrl(url)
            if (url in additions) next.putIfAbsent(url, PluginIndex(url, target.host, emptyList(), 0))
        }
        if (next != saved) {
            if (apply) commit(next) else encode(next)
        }
    }
}

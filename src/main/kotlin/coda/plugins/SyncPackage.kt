// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.parseNetworkAddress
import org.json.JSONObject

/** Swift SyncedPlugin.Package and InstalledPlugin.Origin use synthesized Codable enum payloads.
 * No account, storage, local permission, service binding or absolute file path belongs here. */
internal fun syncedPluginAddress(address: String?): String? {
    if (address == null || address.length > 16384 || address.trim() != address || '?' in address || '#' in address) return null
    val url = parseNetworkAddress(address) ?: return null
    return address.takeIf { url.isHttps && SourceAddresses.domain(url.host) && !SourceAddresses.localName(url.host) }
}

private fun PluginRecord.syncOrigin(): JSONObject {
    val index = syncedPluginAddress(indexUrl)
    val url = syncedPluginAddress(origin)
    return when {
        index != null && url != null -> JSONObject().put("index", JSONObject().put("index", index).put("url", url))
        url != null -> JSONObject().put("url", JSONObject().put("_0", url))
        else -> JSONObject().put("file", JSONObject().put("_0", "$id.zip"))
    }
}

internal fun PluginHost.syncPackages(): Map<String, JSONObject> = list().associate { record ->
    val states = JSONObject()
    for ((source, mode) in record.modes) states.put(source, when {
        !record.enabled || mode == SourceMode.Disabled -> "disabled"
        mode == SourceMode.MatchOnly -> "matchOnly"
        else -> "enabled"
    })
    val info = JSONObject().put("version", record.manifest.version).put("digest", record.digest)
        .put("origin", record.syncOrigin()).put("approved", record.approved).put("states", states)
    record.id to JSONObject().put("package", info)
}

internal fun PluginHost.packageEnvelope(id: String, digest: String): JSONObject = synchronized(this) {
    val record = list().single { it.id == id && it.digest == digest }
    packages.syncFiles(record)
}

internal data class IncomingPackage(val staged: StagedPlugin, val modes: Map<String, SourceMode>, val approved: Boolean)

internal fun PluginHost.preparePackage(id: String, value: JSONObject, envelope: JSONObject): IncomingPackage {
    validatePluginId(id)
    require(!value.has("index"))
    val info = value.getJSONObject("package")
    val digest = info.getString("digest")
    require(pluginHashPattern.matches(digest))
    val version = info.getString("version").also(::validatePluginVersion)
    val previous = list().singleOrNull { it.id == id }
    require(previous == null || !isNewerPluginVersion(previous.manifest.version, version)) { "本机已安装更高版本" }
    val approved = info.opt("approved") as? Boolean ?: error("缺少同步包审核状态")
    val states = info.getJSONObject("states")
    val modes = states.keySet().associateWith { source ->
        when (states.getString(source)) {
            "disabled" -> SourceMode.Disabled
            "enabled" -> SourceMode.Enabled
            "matchOnly" -> SourceMode.MatchOnly
            else -> error("未知的同步来源状态")
        }
    }
    val origin = info.getJSONObject("origin")
    val kind = origin.keySet().single()
    val data = origin.getJSONObject(kind)
    fun address(key: String): String {
        val raw = data.getString(key)
        require(syncedPluginAddress(raw) != null)
        return raw
    }
    val (reference, index) = when (kind) {
        "file" -> {
            val name = data.getString("_0")
            require(name.length in 1..1024 && name.none { it.isISOControl() || it in "/\\:" })
            name to null
        }
        "url" -> address("_0") to null
        "index" -> address("url") to address("index")
        else -> error("不支持同步开发目录")
    }
    val staged = packages.stageSynced(envelope, reference, index)
    try {
        require(staged.digest == digest && staged.manifest.id == id && staged.manifest.version == version) { "同步包内容与记录不一致" }
        require(previous?.signedBy == null || staged.signedBy == previous.signedBy) { "同步包作者公钥与本机不符" }
        val names = staged.manifest.sources.map { it.id }
        require(names.containsAll(modes.keys)) { "同步包引用未声明的来源" }
        val sourceModes = names.associateWith { modes[it] ?: previous?.modes?.get(it) ?: SourceMode.Disabled }
        return IncomingPackage(staged, sourceModes, approved)
    } catch (error: Throwable) {
        packages.discard(staged)
        throw error
    }
}

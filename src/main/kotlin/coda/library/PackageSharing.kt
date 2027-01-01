// SPDX-License-Identifier: AGPL-3.0-or-later
// PluginSyncSource (FeoEarth/CodaAndroid) and Coda v0.1.7 SyncedPlugin.
package coda.library

import org.json.JSONObject

internal data class PackageCandidate(val id: String, val value: JSONObject, val device: String, val stamp: SettingRevision) {
    val version = value.getJSONObject("package").getString("version")
    val digest = value.getJSONObject("package").getString("digest")
}

private fun packageDigest(value: JSONObject): String {
    val pkg = value.getJSONObject("package")
    return syncDigest(JSONObject().put("digest", pkg.getString("digest"))
        .put("approved", pkg.getBoolean("approved")).put("states", pkg.getJSONObject("states")))
}

private fun JSONObject.entries() = optJSONObject("payload")?.getJSONObject("entries") ?: JSONObject()

internal fun SyncRepository.packageCandidates(): Map<String, PackageCandidate> {
    val candidates = mutableMapOf<String, PackageCandidate>()
    val newest = mutableMapOf<String, SettingRevision>()
    for (record in records(SyncDomain.Plugins)) {
        val device = record.getJSONObject("revision").getString("deviceID")
        if (device.equals(deviceID, true)) continue
        val entries = record.entries()
        for (id in entries.keySet()) {
            if (id.startsWith("index:") || !id.matches(Regex("[a-zA-Z0-9._-]{1,255}"))) continue
            val row = entries.getJSONObject(id)
            val stamp = requireNotNull(SettingRevision.decode(row.optJSONObject("revision")))
            observe(stamp)
            if (newest[id]?.let { it >= stamp } == true) continue
            newest[id] = stamp
            if (row.isNull("value")) candidates.remove(id) else {
                val value = row.getJSONObject("value")
                val pkg = value.optJSONObject("package") ?: continue
                if (!pkg.optString("digest").matches(Regex("[a-fA-F0-9]{64}")) || pkg.optString("version").isBlank()) continue
                candidates[id] = PackageCandidate(id, value, device, stamp)
            }
        }
    }
    return candidates
}

internal fun SyncRepository.sharePackages(
    packages: Map<String, JSONObject>, envelope: (String, String) -> JSONObject,
): List<PackageCandidate> {
    val candidates = packageCandidates()
    val previous = ownRecord(SyncDomain.Plugins)?.entries() ?: JSONObject()
    val entries = JSONObject()
    for (id in previous.keySet()) if (id.startsWith("index:")) entries.put(id, previous.get(id))
    val keep = mutableSetOf<String>()
    for ((id, value) in packages) {
        val digest = value.getJSONObject("package").getString("digest")
        checkActive()
        if (!hasPackage(digest)) writePackage(digest, envelope(id, digest), false)
        keep.add(digest)
        val old = previous.optJSONObject(id)
        val version = when {
            old?.optJSONObject("value")?.let(::packageDigest) == packageDigest(value) ->
                requireNotNull(SettingRevision.decode(old.optJSONObject("revision")))
            candidates[id]?.let { packageDigest(it.value) } == packageDigest(value) -> candidates.getValue(id).stamp
            else -> nextRevision()
        }
        entries.put(id, JSONObject().put("revision", version.encode()).put("value", value))
    }
    if (!previous.similar(entries)) publish(SyncDomain.Plugins, JSONObject().put("entries", entries))
    // Remove only packages this installation previously published.
    if (previous.keySet().any { !it.startsWith("index:") }) prunePackages(keep)
    return candidates.values.filter { candidate ->
        val local = entries.optJSONObject(candidate.id) ?: return@filter true
        val value = local.getJSONObject("value")
        // Apple can change source switches without changing the package bytes.
        // Only offer a newer edit and still require local permission review.
        candidate.digest != value.getJSONObject("package").getString("digest") ||
            candidate.stamp > requireNotNull(SettingRevision.decode(local.optJSONObject("revision"))) &&
            packageDigest(candidate.value) != packageDigest(value)
    }.sortedBy { it.id }
}

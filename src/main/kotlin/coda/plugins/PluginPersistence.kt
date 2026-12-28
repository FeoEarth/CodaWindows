// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun JSONObject.pluginStringMap() =
    keys().asSequence().associateWith { getString(it) }

private fun JSONObject.strings(field: String): Set<String> {
    val items = getJSONArray(field)
    return (0 until items.length()).mapTo(linkedSetOf()) { items.getString(it) }
}

internal fun PluginRecord.encodeRecord(): JSONObject = JSONObject()
    .put("manifest", manifest.toJson()).put("digest", digest).put("signature", signedBy)
    .put("origin", origin).put("index", indexUrl).put("approved", approved)
    .put("syncedApproval", syncedApproval)
    .put("enabled", enabled).put("modes", JSONObject(modes.mapValues { it.value.name }))
    .put("installation", installation).put("state", dataId).put("revision", revision)
    .put("permissions", JSONArray(grants.permissions)).put("hosts", JSONArray(grants.hosts))
    .put("loginPage", grants.loginPage).put("dynamicMedia", grants.dynamicMedia).put("httpMode", grants.httpMode.name)
    .put("networkAddresses", grants.addresses.encodeAddresses()).put("denied", JSONArray(grants.deniedFeatures))
    .put("services", JSONArray(services.values.map { it.encode() }))
    .put("selected", JSONObject(selected)).put("registration", registration)
    .put("previous", previous?.encodeRecord())
    .put("profiles", JSONArray(logins.map { login ->
        JSONObject().put("source", login.source).put("id", login.account).put("name", login.name)
            .put("stateKey", login.stateKey).put("avatar", login.avatar).put("credentials", login.credentials.value).put("membership", login.membership)
    }))

internal fun decodePluginRecord(
    doc: JSONObject, verified: ((String, String, String?) -> PluginManifest)? = null,
): PluginRecord = with(doc) {
    val raw = getJSONObject("manifest")
    val digest = getString("digest")
    val author = opt("signature") as? String
    // Reconstruct entry hints from authenticated bytes, including installations made by older hosts.
    // A damaged package must not prevent other plugins from loading or erase its profile.
    val manifest = verified?.let { runCatching { it(raw.getString("id"), digest, author) }.getOrNull() }
        ?: PluginManifest.parse(raw)
    val permissions = strings("permissions")
    val hosts = strings("hosts")
    fun optionalSet(key: String) = if (has(key)) strings(key) else emptySet()
    val addresses = if (has("networkAddresses")) getJSONArray("networkAddresses").readAddresses()
        else migratePluginAddresses(hosts, optionalSet("http"), optionalSet("mediaHttp"))
    val grants = PluginGrants(permissions, hosts, addresses, strings("denied"), optBoolean("loginPage", false),
        dynamicMedia = opt("dynamicMedia") == true,
        httpMode = when (opt("httpMode")) {
            HttpMode.Public.name -> HttpMode.Public
            HttpMode.Ask.name -> HttpMode.Ask
            null -> addresses.legacyHttpMode()
            else -> HttpMode.Blocked
        })
    grants.validate(manifest)
    val profiles = getJSONArray("profiles").objects().map {
        PluginLogin(it.getString("source"), it.getString("id"), it.getString("name"),
            it.opt("avatar") as? String, PluginSecret(it.getString("credentials")), it.opt("membership") as? String, it.optString("stateKey"))
    }
    val selected = getJSONObject("selected").pluginStringMap().filter { (source, id) ->
        profiles.any { it.source == source && it.account == id }
    }
    PluginRecord(manifest, digest, author, getString("origin"), opt("index") as? String,
        getBoolean("approved"), getBoolean("enabled"),
        getJSONObject("modes").pluginStringMap().mapValues { SourceMode.valueOf(it.value) }, grants,
        ServiceBinding.read(manifest, doc, profiles), getString("installation"), getString("state"), getLong("revision"),
        profiles, selected, getString("registration"), optJSONObject("previous")?.let { decodePluginRecord(it, verified) },
        opt("syncedApproval") as? Boolean)
}

/** Atomic manifest pointer, grants and sessions form one commit. Mutable JS state
 * lives under a separate random id per candidate, so activation cannot overwrite
 * the old application's data even on abrupt process death. */
internal class PluginPersistence(private val root: File, private val vault: PluginCipher) {
    private val states = File(root, "state")
    private val pointer = File(root, "installed")
    init { require(root.mkdirs() || root.isDirectory) }

    fun load(verified: ((String, String, String?) -> PluginManifest)? = null): List<PluginRecord> = read(pointer, "installed")?.getJSONArray("plugins")?.objects()
        ?.map { decodePluginRecord(it, verified) }.orEmpty()

    fun commit(records: List<PluginRecord>) {
        val doc = JSONObject().put("plugins", JSONArray(records.map { it.encodeRecord() }))
        write(pointer, "installed", doc)
    }

    fun state(record: PluginRecord, scope: String): PluginData {
        val dir = File(states, record.dataId)
        require(dir.isDirectory || dir.mkdirs())
        val name = Hashing.sha256Hex(scope)
        val file = File(dir, name)
        val key = "${record.installation}/${record.dataId}/$scope"
        return PluginData(read(file, key) ?: JSONObject()) { write(file, key, it) }
    }

    fun forget(record: PluginRecord, scope: String) {
        java.nio.file.Files.deleteIfExists(File(File(states, record.dataId), Hashing.sha256Hex(scope)).toPath())
    }

    // An optional encrypted catalog alongside the script's own state. Never
    // copy account-bound registration data, availability responses or cookies.
    // A revision change (grants, service, account, restart, etc.) is a miss.
    private fun catalogFile(record: PluginRecord, source: String) =
        File(File(states, record.dataId), "catalog-" + Hashing.sha256Hex(source))

    private fun catalogScope(record: PluginRecord, source: String) =
        JSONArray().put("catalog-1").put(record.installation).put(record.dataId).put(record.digest)
            .put(record.revision).put(source).put(coda.core.Product.version)
            .put(java.util.Locale.getDefault().toLanguageTag()).toString()

    fun catalog(record: PluginRecord, source: String): Pair<JSONObject, Set<Pair<String, String>>>? {
        if (!record.owns(source) || record.active(source) != null) return null
        val file = catalogFile(record, source)
        if (file.length() !in 1..256L * 1024) return null
        return try {
            val row = read(file, catalogScope(record, source)) ?: return null
            val methods = row.getJSONArray("functions")
            val members = buildSet {
                for (i in 0 until methods.length()) {
                    val pair = methods.getJSONArray(i)
                    add(pair.getString(0) to pair.getString(1))
                }
            }
            row.getJSONObject("registration") to members
        } catch (_: Exception) { null } // A lost/corrupt cache must not disable a plugin.
    }

    fun saveCatalog(record: PluginRecord, source: String, reg: CodaCalls.Registration, reusable: Boolean) {
        if (!record.owns(source) || record.active(source) != null) return
        val file = catalogFile(record, source)
        val methods = reg.methods
        // The callable set is supplied separately by the bridge. Boolean
        // properties with the same names never grant new operations.
        if (reusable && ("" to "getAvailability") !in methods && methods.size <= 512) {
            val names = JSONArray()
            methods.forEach { (cap, member) -> names.put(JSONArray().put(cap).put(member)) }
            val row = JSONObject().put("registration", reg.values).put("functions", names)
            if (row.toString().toByteArray().size <= 128 * 1024) {
                write(file, catalogScope(record, source), row)
                return
            }
        }
        java.nio.file.Files.deleteIfExists(file.toPath())
    }

    fun prune(records: List<PluginRecord>) {
        val keep = records.flatMap { listOfNotNull(it.dataId, it.previous?.dataId) }.toSet()
        if (states.ordinaryDirectory()) states.listFiles().orEmpty().filter { it.name !in keep }.forEach { it.removePackageTree() }
    }

    private fun read(file: File, scope: String): JSONObject? {
        val bytes = try { file.readBytes() } catch (_: java.io.FileNotFoundException) { return null }
        return vault.openPlugin(scope, bytes)
    }

    private fun write(file: File, scope: String, doc: JSONObject) {
        val ciphertext = vault.sealPlugin(scope, doc)
        atomicWrite(file, ciphertext)
    }
}

/** One encrypted document per login scope. No key supplied by a script becomes
 * a filesystem path, an Android preference name, or a keychain alias. */
internal class PluginData(initial: JSONObject, private val save: (JSONObject) -> Unit) {
    private var root = initial
    private var valid = true
    // Avoid retaining a second serialized copy of a multi-megabyte section.
    private val encodedSections = HashMap<String, String>()

    private fun rememberEncoding(section: String, encoded: String) {
        if (encoded.length <= 16 * 1024) encodedSections[section] = encoded
        else encodedSections.remove(section)
    }

    @Synchronized fun close() { valid = false }

    @Synchronized fun read(section: String): JSONObject {
        val current = root.optJSONObject(section) ?: return JSONObject()
        return cloneJsonObject(current)
    }

    @Synchronized fun readKey(section: String, key: String): Any? =
        cloneJsonValue(root.optJSONObject(section)?.opt(key))

    @Synchronized fun keys(section: String): List<String> =
        root.optJSONObject(section)?.keys()?.asSequence()?.toList().orEmpty()

    @Synchronized fun edit(section: String, change: (JSONObject) -> Unit) {
        if (!valid) throw PluginFailure("cancelled", "插件授权已变更")
        val existing = root.optJSONObject(section)
        val data = if (existing == null) JSONObject() else cloneJsonObject(existing)
        change(data)
        val encoded = data.toString()
        val limit = if (section == "storage") 4 * 1024 * 1024 else 512 * 1024
        if (utf8ByteLength(encoded) > limit) throw PluginFailure("storage-full", "插件存储空间不足")
        if (existing != null) {
            val previous = encodedSections[section] ?: existing.toString().also { rememberEncoding(section, it) }
            if (encoded == previous) return
        }
        val doc = JSONObject()
        for (k in root.keys()) {
            if (k != section) doc.put(k, root.opt(k))
        }
        doc.put(section, data)
        save(doc)
        root = doc
        rememberEncoding(section, encoded)
    }

    private companion object {
        fun cloneJsonObject(source: JSONObject): JSONObject {
            val copy = JSONObject()
            for (k in source.keys()) {
                copy.put(k, cloneJsonValue(source.opt(k)))
            }
            return copy
        }

        fun cloneJsonArray(source: JSONArray): JSONArray {
            val copy = JSONArray()
            for (i in 0 until source.length()) {
                copy.put(cloneJsonValue(source.opt(i)))
            }
            return copy
        }

        fun cloneJsonValue(value: Any?): Any? = when (value) {
            is JSONObject -> cloneJsonObject(value)
            is JSONArray -> cloneJsonArray(value)
            else -> value
        }

        fun utf8ByteLength(s: String): Int {
            var bytes = 0
            var i = 0
            val len = s.length
            while (i < len) {
                val c = s[i].code
                when {
                    c < 0x80 -> bytes++
                    c < 0x800 -> bytes += 2
                    c in 0xD800..0xDBFF && i + 1 < len && s[i + 1].code in 0xDC00..0xDFFF -> {
                        bytes += 4
                        i++
                    }
                    else -> bytes += 3
                }
                i++
            }
            return bytes
        }
    }
}

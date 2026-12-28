// SPDX-License-Identifier: AGPL-3.0-or-later
// LX protocol bridge only. Source tokens follow Coda Android CustomSourceScript.
package coda.online

import coda.network.originKey
import coda.network.parseNetworkAddress
import coda.measure
import coda.core.*
import coda.library.publicRecording
import coda.plugins.*
import okhttp3.HttpUrl
import org.json.*
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

// These hints are for listing only. Keep the saved file small, and never
// include a URL, a header, a script message or arbitrary script state.
private val indexToken = Regex("[a-zA-Z0-9_.-]{1,48}")
private fun JSONObject.readTiers(digest: String): Map<String, List<String>>? {
    if (optString("digest") != digest) return null
    val hints = optJSONObject("tiers") ?: return null
    if (hints.length() !in 1..32) return null
    return hints.keySet().associateWith { key ->
        if (!indexToken.matches(key) || !PluginManifest.validSourceId(key)) return null
        val values = hints.optJSONArray(key) ?: return null
        if (values.length() > 32) return null
        List(values.length()) { (values.opt(it) as? String)?.takeIf(indexToken::matches) ?: return null }
    }
}

// The IO worker owns the exact bytes that were inspected. No script is
// evaluated or persisted while the user is still editing the batch.
internal class PreparedLx(val id: String, val page: LxReview, val commit: (LxChoice) -> LxAccessMode)

internal class LxRegistry(
    private val directory: File,
    private val log: coda.Diagnostics? = null,
    private val reviewAddress: (AddressReview) -> AddressChoice = { it.await() },
    private val reviewScript: (LxReview) -> LxChoice = { it.await() },
) : AutoCloseable {
    private inner class Script(val id: String, val name: String, val source: String, initial: LxAccess,
        val enabled: Boolean, val version: String, val origin: String?, val digest: String, val automatic: Boolean) {
        val binding = java.util.UUID.randomUUID().toString()
        @Volatile var runtime: LxHost? = null
        @Volatile var startupError: String? = null
        @Volatile var latencyMs: Long? = null
        @Volatile var quality = emptyMap<String,List<String>>()
        private var catalog: Map<String, List<String>>? = null
        @Volatile var access = initial
            private set
        private val asking = ReentrantLock(true)
        @Volatile private var closed = false
        @Volatile private var prompt: AddressReview? = null

        fun platform(source: String) = if (source in quality) source else lxProtocolKey(source)
        fun tiers(source: String) = quality[platform(source)].orEmpty()

        private fun authorize(url: HttpUrl) {
            if (closed) throw LxDisconnected()
            when (access.decision(url)) {
                true -> return
                false -> denyPlugin("此音源未获准访问该地址")
                null -> Unit
            }
            // Serialize just this source's prompts. Concurrent requests recheck the answer.
            // Neither the registry monitor nor the UI thread waits for a decision.
            asking.lockInterruptibly()
            try {
                if (closed) throw LxDisconnected()
                when (access.decision(url)) {
                    true -> return
                    false -> denyPlugin("此音源未获准访问该地址")
                    null -> Unit
                }
                val key = url.originKey()
                check(access.approved.size + access.denied.size < 256) { "地址记录已满，请在音源权限中清理" }
                val request = AddressReview(name, key)
                prompt = request
                val choice = try {
                    if (closed) throw LxDisconnected()
                    log.measure("lx.address") { reviewAddress(request) }
                } finally { prompt = null }
                synchronized(this@LxRegistry) {
                    if (closed || Thread.currentThread().isInterrupted) throw LxDisconnected()
                    val next = access.remember(key, choice)
                    // A new script can request access while initializing. Never overwrite the
                    // working installation until the complete candidate has been verified.
                    if (scripts[id] === this) persist(next)
                    access = next
                }
                val allow = choice != AddressChoice.Deny
                log?.event(if (allow) "lx.address.allowed" else "lx.address.denied")
                if (!allow) denyPlugin("此音源未获准访问该地址")
            } finally { asking.unlock() }
        }

        fun start(restored: Map<String, List<String>>? = null) {
            check(access.online)
            val candidate = LxHost(emptySet(), access.offlineStartup, authorize = ::authorize)
            try {
                val header = source.take(4096)
                val info = JSONObject().put("name",name).put("version",version)
                    .put("description", header.lxTag("description").take(200))
                    .put("author", header.lxTag("author").take(48))
                    .put("homepage", header.lxTag("homepage").take(200))
                val loaded = candidate.load(source,info,restored)
                synchronized(this@LxRegistry) {
                    if (closed) throw LxDisconnected()
                    // Coda v0.1.7 CustomAudioSource.basicTokens applies only to a
                    // declared musicUrl action with no quality list.
                    quality = if (loaded.values.none { it.isEmpty() }) loaded
                        else loaded.mapValues { (_,tiers) -> tiers.ifEmpty { basicTokens } }
                    // Reuse the immutable activation data. Do not retain a
                    // second JSON tree or serialize unbounded script fields.
                    catalog = loaded.takeIf {
                        candidate.reusableCatalog && it.size in 1..32 && it.all { (key, tiers) ->
                            indexToken.matches(key) && tiers.size <= 32 && tiers.all(indexToken::matches)
                        }
                    }
                    runtime = candidate
                }
            } catch (ex: Throwable) {
                candidate.close()
                if (ex is Exception && !ex.pluginCancelled()) startupError = installationProblem(ex)
                throw ex
            }
        }

        private fun catalogEntry() = catalog?.let { JSONObject().put("digest",digest).put("tiers",JSONObject(it)) }

        fun persist(rules: LxAccess = access) {
            val row = JSONObject().put("source",source).put("enabled",enabled)
                .put("automatic",automatic).put("origin",origin).put("digest",digest).put("id",id)
            val bytes = rules.write(row).put("playbackCatalog", catalogEntry()).toString().toByteArray()
            require(bytes.size < 16L * 1024 * 1024)
            try {
                atomicWrite(file(id),bytes)
            } catch (e: IOException) {
                throw LxInstallFailure(LxIssue.Storage, e)
            }
        }

        fun migrateCatalog() {
            val entry = catalogEntry() ?: return
            // Upgrade a legacy file once, after a successful real activation.
            // Preserve extra fields and skip changed installations.
            synchronized(this@LxRegistry) {
                if (closed || scripts[id] !== this) return
                val path = file(id)
                if (path.length() !in 1 until 16L * 1024 * 1024) return
                val row = JSONObject(path.readText())
                if (row.optString("source") != source || row.optBoolean("enabled") != enabled) return
                val bytes = row.put("playbackCatalog", entry).toString().toByteArray()
                if (bytes.size < 16 * 1024 * 1024) atomicWrite(path, bytes)
            }
        }

        fun retire() {
            closed = true
            prompt?.dismiss()
            runtime?.close()
            runtime = null
        }
    }

    private val scripts = ConcurrentHashMap<String,Script>()
    private val staging = mutableSetOf<Script>()
    private var stopped = false
    private fun script(raw: String, access: LxAccess, enabled: Boolean,
                       origin: String? = null, slot: String? = null, automatic: Boolean = false): Script {
        if (raw.isBlank()) throw LxInstallFailure(LxIssue.Empty)
        val bytes = raw.toByteArray()
        require(bytes.size <= CustomSourceScript.MAX_BYTES) { "音源数据超过大小限制" }
        val digest = Hashing.sha256Hex(bytes)
        val header = raw.take(4096)
        return Script(slot ?: "lx:$digest", header.lxTag("name").take(128).ifBlank { "LX · ${digest.takeLast(8)}" }, raw,access,
            enabled && access.online,header.lxTag("version").take(64),syncedPluginAddress(origin),digest,automatic && access.online)
    }

    fun restore() {
        directory.mkdirs()
        val toStart = mutableListOf<Script>()
        directory.listFiles().orEmpty().filter { it.extension == "json" }.take(CustomSourceScript.MAX_SAVED).forEach { file ->
            runCatching {
                require(file.length() < 16L * 1024 * 1024)
                val json = JSONObject(file.readText())
                val value = script(json.getString("source"),LxAccess.from(json),json.getBoolean("enabled"),
                    json.opt("origin") as? String,json.opt("id") as? String, json.opt("automatic") == true)
                require(lxHexId.matches(value.id))
                require(value.digest == json.optString("digest",value.id.drop(3)))
                require(file == file(value.id))
                synchronized(this) {
                    if (stopped || scripts.putIfAbsent(value.id,value) != null) return@runCatching
                }
                if (value.enabled) {
                    val catalog = json.optJSONObject("playbackCatalog")?.readTiers(value.digest)
                    if (catalog != null) value.start(catalog) else toStart += value
                }
            }.onFailure { log?.event("lx.restore.failed", it) }
        }
        fun activate(entry: Script) {
            try {
                entry.start()
                entry.migrateCatalog()
            } catch (error: Exception) { log?.event("lx.restore.failed", error) }
        }
        if (toStart.size == 1) {
            activate(toStart[0])
        } else if (toStart.size > 1) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(3, toStart.size))
            try {
                toStart.map { entry ->
                    pool.submit { activate(entry) }
                }.forEach { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }
    }
    private fun file(id: String) = File(directory,id.removePrefix("lx:")+".json")
    // A permission change can leave all visible Extension fields unchanged.
    @Synchronized fun revisions() = scripts.mapValues { it.value.binding }
    fun list() = scripts.values.map {
        Extension(it.id,it.name,it.version,it.enabled, setOf("net").takeIf { _ -> it.access.online }.orEmpty(),
            it.access.displayHosts,it.quality.keys.toList(),it.origin != null,false,true,
            lxAutomatic = it.automatic, lxLatencyMs = it.latencyMs, lxNotice = it.runtime?.updateNotice?.text("log","message","version").orEmpty().take(500),
            error = if (it.enabled && it.runtime == null) it.startupError ?: "脚本尚未启动，请重新加载" else null)
    }
    fun binding(id: String): String {
        val current = scripts.getValue(id)
        check(current.enabled && current.runtime != null) { "LX 脚本已停用" }
        return current.binding
    }
    fun releaseIdleSessions(before: Long, upcoming: String? = null) =
        release(PluginSweep(before, PluginPriority(upcoming = upcoming)))

    fun release(sweep: PluginSweep): Int {
        val active = scripts.values.mapNotNull { script ->
            script.runtime?.activeSince?.let { script to it }
        }.sortedByDescending { it.second }
        var retired = 0
        active.forEachIndexed { rank, (script, _) ->
            if (script.runtime?.releaseIdle(sweep.cutoff(script.id,rank)) == true) retired++
        }
        return retired
    }

    fun owns(id: String) = id in scripts.keys

    private fun save(candidate: Script, previous: Script?, expected: LxAccess?) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw LxInstallFailure(LxIssue.Storage)
        fun validate() {
            check(!stopped && scripts[candidate.id] === previous && previous?.access === expected) { "脚本或权限已变更，请重试" }
            if (previous == null && scripts.size >= CustomSourceScript.MAX_SAVED) throw LxInstallFailure(LxIssue.Full)
            if (scripts.values.any { it.id != candidate.id && it.digest == candidate.digest })
                throw LxInstallFailure(LxIssue.Duplicate)
        }
        synchronized(this) { validate(); staging.add(candidate) }
        try {
            if (candidate.enabled) candidate.start()
            synchronized(this) {
                validate()
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                candidate.persist()
                scripts[candidate.id] = candidate
                previous?.retire()
            }
        } finally {
            synchronized(this) {
                staging.remove(candidate)
                if (scripts[candidate.id] !== candidate) candidate.retire()
            }
        }
    }

    fun prepareImport(raw: String, origin: String? = null, enabled: Boolean = true): PreparedLx {
        val current = script(raw,LxAccess.offline,false,origin)
        val previous = scripts.values.firstOrNull { it.digest == current.digest } ?: scripts[current.id]
        return prepare(current,previous,enable=enabled)
    }

    fun install(raw: String, origin: String? = null, enabled: Boolean = true) =
        reviewOne(prepareImport(raw,origin,enabled))

    fun reviewOne(item: PreparedLx) = item.commit(reviewScript(item.page))

    fun update(id: String, fetch: (String) -> String): Boolean {
        val previous = scripts.getValue(id)
        val origin = requireNotNull(previous.origin) { "此脚本没有保存可更新的原址" }
        val candidate = script(fetch(origin),LxAccess.offline,false,origin)
        if (candidate.digest == previous.digest) return false
        reviewOne(prepare(candidate,previous,previous.enabled))
        return true
    }

    private fun prepare(candidate: Script, previous: Script?, enable: Boolean): PreparedLx {
        val slot = previous?.id ?: candidate.id
        val same = previous?.digest == candidate.digest
        val editing = candidate === previous
        val expected = previous?.access
        val existing = expected ?: LxAccess.offline
        val text = buildString {
            append("LX · ").append(candidate.name).append("  ").append(candidate.version)
            if (!editing) previous?.let { append("\n已安装  ").append(it.version) }
            append("\nSHA-256  ").append(candidate.digest)
        }
        // Only identical code may start with previously selected network and automatic matching permissions.
        val approved = if (same) existing.approved else emptySet()
        val candidates = NetworkTargets.publicHttpOrigins(candidate.source) - existing.denied
        val free = 256 - existing.denied.size - approved.size
        val request = LxReview(text, if (same) existing.hosts else emptySet(),
            candidate.origin?.let { parseNetworkAddress(it)?.originKey() },
            candidate.origin != null && previous?.origin == candidate.origin, previous?.automatic == true && same,
            suggestions = lxSuggestedDomains(candidate.source),
            mode = if (same && (existing.online || editing && !enable)) existing.mode else LxAccessMode.Strict, editing = editing,
            denied = existing.denied, approved = approved,
            offlineStartup = existing.offlineStartup, httpMode = if (same) existing.httpMode else HttpMode.Blocked,
            httpOrigins = candidates.intersect(approved) + (candidates - approved).take(free), enabled = enable,
            firstImport = previous == null)
        return PreparedLx(slot, request) { choice ->
            val access = LxAccess.reviewed(choice,existing,same,request.httpOrigins)
            val origin = candidate.origin.takeIf { choice.keepOrigin }
            if (editing && access == expected && candidate.automatic == choice.automatic &&
                candidate.enabled == enable && candidate.origin == origin) {
                check(scripts[slot] === previous && candidate.access === expected) { "脚本或权限已变更，请重试" }
            } else {
                save(script(candidate.source,access,enable,origin,slot,choice.automatic),previous,expected)
            }
            access.mode
        }
    }

    fun prepareEdit(id: String): PreparedLx {
        val current = scripts.getValue(id)
        return prepare(current,current,current.enabled)
    }

    fun review(id: String) {
        val old = scripts.getValue(id)
        reviewOne(prepare(old,old,old.enabled || !old.access.online))
    }
    @Synchronized fun remove(id: String) {
        check(owns(id))
        java.nio.file.Files.delete(file(id).toPath())
        scripts.remove(id)?.retire()
    }
    fun revoke(id: String) {
        val old = scripts.getValue(id)
        val before = old.access
        save(script(old.source,LxAccess.offline.copy(denied = before.denied, offlineStartup = before.offlineStartup),
            false,null,id),old,before)
    }
    fun enable(id: String, enabled: Boolean) {
        val old = scripts.getValue(id)
        val before = old.access
        if (enabled && !before.online) { reviewOne(prepare(old,old,true)); return }
        save(script(old.source,before,enabled,old.origin,id,old.automatic),old,before)
    }
    fun tiers(song: Song) = availableTiers(song, automatic = false)
    fun automaticTiers(song: Song) = availableTiers(song, automatic = true)

    fun availableTiers(song: Song, automatic: Boolean, catalogs: List<String> = emptyList()): List<Tier> {
        if (!song.publicRecording()) return emptyList()
        val canUseOriginal = song.hasLxId()
        return scripts.values.filter { it.enabled && it.runtime != null && (!automatic || it.automatic) }.flatMap { script ->
            val direct = if (canUseOriginal) script.tiers(song.sourceId) else emptyList()
            val tiers = if (automatic && direct.isNotEmpty() || catalogs.isEmpty()) direct
                else (direct + catalogs.flatMap(script::tiers)).distinct()
            tiers.map { Tier(Selection(it,script.id),"${script.name} · $it") }
        }
    }
    fun selectionFor(source: String, selected: Selection, automatic: Boolean): Selection? {
        val tiers = scripts[selected.provider]?.tiers(source) ?: return null
        if (selected.quality in tiers) return selected
        if (!automatic) return null
        val token = preferredTier(tiers,selected.quality) ?: return null
        return selected.copy(quality = token)
    }

    fun lowerTiers(source: String, choice: Selection) =
        lowerOrdinaryTiers(scripts[choice.provider]?.tiers(source).orEmpty(),choice.quality)

    fun resolve(song: Song, selection: Selection, automatic: Boolean = false): String =
        resolveAudio(song,selection,automatic,binding(selection.provider)).url

    fun resolveAudio(song: Song, selection: Selection, automatic: Boolean, expected: String): LxAudio = log.measure("lx.resolve") {
        val script = scripts.getValue(selection.provider)
        check(script.binding == expected) { "音源或权限已变更" }
        val key = script.platform(song.sourceId)
        require(selection.quality in script.quality[key].orEmpty())
        check(script.enabled && script.access.online) { "LX 脚本已停用" }
        check(!automatic || script.automatic) { "此脚本尚未授权自动匹配" }
        val info = lxMusicInfo(song, key)
        val start = System.nanoTime()
        requireNotNull(script.runtime).requestAudio(key,"musicUrl",JSONObject().put("type",selection.quality).put("musicInfo",info))
            .also { script.latencyMs = (System.nanoTime() - start) / 1_000_000L }
    }
    fun check(id: String, url: String) = requireNotNull(scripts.getValue(id).runtime).checkUrl(url)
    @Synchronized override fun close() {
        stopped = true
        staging.forEach { it.retire() }
        scripts.values.forEach { it.retire() }
        scripts.clear()
    }
}

private val lxTagPatterns = mapOf(
    "name" to Regex("@name[ \\t]+([^\\r\\n*]+)"),
    "version" to Regex("@version[ \\t]+([^\\r\\n*]+)"),
    "description" to Regex("@description[ \\t]+([^\\r\\n*]+)"),
    "author" to Regex("@author[ \\t]+([^\\r\\n*]+)"),
    "homepage" to Regex("@homepage[ \\t]+([^\\r\\n*]+)"),
)

private fun String.lxTag(name: String) = (lxTagPatterns[name] ?: Regex("@$name[ \\t]+([^\\r\\n*]+)")).find(this)
    ?.groupValues?.get(1)?.filterNot { it.isISOControl() || it in '\u2028'..'\u202e' || it in '\u2066'..'\u2069' }?.trim().orEmpty()

private val lxHexId = Regex("lx:[0-9a-f]{64}")
private val lxId = Regex("[a-zA-Z0-9_.-]{1,256}")
internal fun Song.hasLxId() = lxId.matches(id)
private val basicTokens = listOf("128k","320k","flac","flac24bit")
private val kugouHash = Regex("[a-fA-F0-9]{32}")

// musicUrl only needs catalog metadata. A cover can be a signed URL or have a
// private path even without query parameters. Never forward that URL to script code.
internal fun lxMusicInfo(song: Song, key: String): JSONObject {
    require(song.publicRecording() && song.hasLxId()) { "仅支持公开的在线歌曲" }
    val wire = song.wire()
    val data = wire.obj("data")
    val info = JSONObject().put("name",song.title).put("singer",song.artist.replace(" / ","、")).put("albumName",song.album)
        .put("interval",String.format(Locale.ROOT,"%02d:%02d",song.durationMs/60000,song.durationMs/1000%60))
        .put("img","")
        .put("albumId",wire.obj("album").text("id")?.takeIf(lxId::matches).orEmpty()).put("types",JSONArray())
        .put("_types",JSONObject()).put("typeUrl",JSONObject()).put("source",key).put("songmid",song.id)
    when (lxProtocolKey(key)) {
        "tx" -> {
            val mid = data.text("qqMid")?.takeIf(lxId::matches) ?: song.id
            val numeric = data.text("qqSongId")?.toLongOrNull()?.takeIf { it > 0 }
                ?: song.id.toLongOrNull()?.takeIf { it > 0 }
            info.put("songmid",mid).put("strMediaMid",data.text("qqMediaMid")?.takeIf(lxId::matches) ?: mid)
                .put("songId",numeric ?: 0L)
        }
        "kg" -> {
            val hash = (data.text("kugouHash")?.takeIf(kugouHash::matches) ?: song.id).uppercase()
            val album = data.text("kugouAlbumAudioId")?.takeIf(lxId::matches)
            info.put("hash",hash).put("songmid",album ?: hash).put("albumAudioId",album.orEmpty())
        }
        "mg" -> {
            // The Migu plugin uses a content ID for its own catalog. LX
            // CustomSourceSongSearch (Coda 1e8deb6) expects the song ID.
            data.text("miguSongId")?.takeIf(lxId::matches)?.let { info.put("songmid",it) }
            info.put("copyrightId",data.text("miguCopyrightId")?.takeIf(lxId::matches).orEmpty())
            data.text("miguAlbumId")?.takeIf(lxId::matches)?.let { info.put("albumId",it) }
        }
        "qs" -> {
            // qishui 1.1.1 uses data.qishui.trackID for migrated Apple records.
            val track = data.obj("qishui").text("trackID")?.takeIf(lxId::matches) ?: song.id
            info.put("id",track).put("songmid",track)
        }
    }
    return info
}

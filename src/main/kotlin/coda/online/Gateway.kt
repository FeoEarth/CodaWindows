// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.measure
import coda.core.*
import coda.lyrics.LyricIdentity
import coda.lyrics.LyricProviders
import coda.lyrics.TrackLyrics
import coda.lyrics.pluginLyrics
import coda.plugins.PluginCallTrace
import coda.plugins.PluginHost
import coda.plugins.PluginRecord
import coda.plugins.SourceMode
import coda.plugins.ServiceSpec
import coda.plugins.safePluginPath
import coda.plugins.serviceDescription
import coda.plugins.reviewedBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.*
import java.io.File

// Keep search for cross-platform audio and lyric matching. The regular platform
// picker filters matchOnly independently, so catalog, login and write calls stay closed.
internal fun matchingMembers(members: Set<String>) =
    members.intersect(setOf("getAudioSource", "qualityOptions", "getLyrics", "searchSongs", "getSongs"))

// The catalog already stores callable names, shelves and login channels.
// Keep only the extra declarations used by stream and library requests.
// In particular a dormant source should not pin arbitrary extension data.
private val cachedCapabilities = setOf("playback.audio@1","library@1","coda.home@1","coda.stats@1")
private fun JSONObject.catalogMetadata() = JSONObject().also { selected ->
    for (name in cachedCapabilities) optJSONObject(name)?.let { selected.put(name,it) }
}

// Format 1 allows explore@1.shelves without a getShelves method. As in the Mac
// client, keep these declarations separate from the list of callable methods.
internal fun JSONObject.exploreShelves(signedIn: Boolean = false): List<ExploreShelf> =
    obj("explore@1").optJSONArray("shelves").rows().mapNotNull { row ->
        if (!signedIn && row.optBoolean("requiresLogin")) return@mapNotNull null
        val id = row.text("id") ?: return@mapNotNull null
        val title = row.text("title") ?: return@mapNotNull null
        if (id.length > 512 || title.length > 128 || id.any(Char::isISOControl) || title.any(Char::isISOControl))
            return@mapNotNull null
        ExploreShelf(id,title,row.text("tier").orEmpty())
    }.distinctBy { it.id }.take(256)

internal fun PluginRecord.extensionDetails(root: File): ExtensionDetails {
    val declarations = manifest.sources.associate { source ->
        val mark = source.mark
        val asset = mark?.image?.takeIf { approved }?.let { path ->
            val files = listOfNotNull(path, manifest.assets?.let { "$it/$path" }).filter(::safePluginPath).map { File(root, it) }
            MarkAsset(id,digest,files)
        }
        source.id to ExtensionSource(source.name, source.requires, source.enableNotice, mark?.glyph,
            mark?.palette.orEmpty(), asset, source.id, source.shortName, source.names, id.takeIf { manifest.sources.size == 1 })
    }
    return ExtensionDetails(approved, manifest.author, manifest.description, digest, signedBy,
        packageSourceLabel(indexUrl ?: origin, indexUrl != null), manifest.permissions, manifest.hosts,
        grants.addresses.values.filter { it.publicAccess == true || it.audio == true }.map { it.origin },
        grants.loginPage, grants.dynamicMedia, grants.deniedFeatures, declarations,
        manifest.services.associate { it.id to serviceDescription(it) },
        manifest.services.mapNotNull { spec -> spec.recommendedEndpoint?.let { spec.id to it } }.toMap(),
        manifest.services.mapNotNull { spec -> spec.preset?.let { spec.id to it } }.toMap(),
        manifest.services.associate { it.id to signingIssue(it, active(it.source)) })
}

internal fun PluginRecord.signingIssue(source: String, account: String?): AccessIssue? =
    manifest.services.firstNotNullOfOrNull { spec ->
        if (spec.source != source) return@firstNotNullOfOrNull null
        signingIssue(spec, account)
    }

private fun PluginRecord.signingIssue(spec: ServiceSpec, account: String?): AccessIssue? {
    val binding = reviewedBinding(spec) ?: return AccessIssue.Signer
    return when {
        account.isNullOrEmpty() && !binding.anonymous -> AccessIssue.SignerGuest
        !account.isNullOrEmpty() && account !in binding.accounts -> AccessIssue.SignerAccount
        else -> null
    }
}

internal class Gateway(val host: PluginHost, val lx: LxRegistry, override val log: coda.Diagnostics? = null) : LyricProviders {
    private val mutable = MutableStateFlow(PlatformState())
    val state = mutable.asStateFlow()
    override val lyricSources = state.map { it.sources }
    // A fresh sign-in has a new state key, even for the same account ID.
    val expiredLogins = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val rebuilding = Mutex()
    var invalidated: (String) -> Unit = {}
    var savedLxMatches: SavedLxMatches? = null
    fun owner(source: String): PluginRecord = host.list().firstOrNull { it.owns(source) }
        ?: error("来源已停用或尚未安装")
    override fun source(id: String): Source = state.value.sources.singleOrNull { it.id == id } ?: error("来源不可用")
    private fun PluginRecord.sourceIdentity(id: String) = Triple(installation, revision, active(id).orEmpty())
    override fun snapshot(id: String) = owner(id).sourceIdentity(id)
    override fun mayMatchLyrics(id: String) = allowed(id, "automatic") && allowed(id, "lyrics")

    override suspend fun fetchLyrics(song: Song, expected: LyricIdentity): TrackLyrics? {
        val record = owner(song.sourceId)
        check(record.sourceIdentity(song.sourceId) == expected) { "来源或账号已变更" }
        val reply = call(song.sourceId, "getLyrics", song.wire(), account = song.accountId, expected = record)
        return (reply as? JSONObject)?.pluginLyrics()
    }

    private data class MetaKey(val source: String, val installation: String, val revision: Long, val account: String)
    private val metaCache = java.util.concurrent.ConcurrentHashMap<MetaKey, JSONObject>()

    fun allowed(id: String, feature: String): Boolean = host.list().any { it.owns(id) && feature !in it.grants.deniedFeatures }
    fun meta(id: String, cap: String): JSONObject {
        val owner = owner(id)
        val account = owner.active(id).orEmpty()
        val key = MetaKey(id, owner.installation, owner.revision, account)
        if (cap !in cachedCapabilities) return host.registrationAndMembers(owner,id,account).first.obj(cap)
        val reg = metaCache[key] ?: host.registrationAndMembers(owner,id,account).first.catalogMetadata()
            .also { metaCache[key] = it }
        return reg.obj(cap)
    }

    // Changing a subscription cannot change a running source or its account.
    // Avoid starting plugin processes and calling getAvailability for every entry.
    suspend fun refreshIndexes() = rebuilding.withLock {
        withContext(Dispatchers.IO) {
            val saved = host.packages.indexes()
            val indexes = saved.associate { it.url to ExtensionIndex(it.name, it.offers()) }
            val offered = saved.flatMap { it.entries }.mapTo(hashSetOf()) { it.id }
            val records = host.list().associateBy { it.id }
            val current = mutable.value
            val plugins = current.plugins.map { plugin ->
                val record = records[plugin.id]
                if (plugin.lx || record == null) plugin else {
                    val updateable = record.manifest.updateURL != null || record.indexUrl != null || record.id in offered
                    if (updateable == plugin.updateable) plugin else plugin.copy(updateable = updateable)
                }
            }
            mutable.value = current.copy(plugins = plugins, subscriptions = indexes.keys.toList(), indexes = indexes)
        }
    }

    suspend fun refresh() = rebuilding.withLock {
        withContext(Dispatchers.IO) {
            val records = host.list()
            metaCache.clear()
            val saved = host.packages.indexes()
            val offered = saved.flatMap { it.entries }.mapTo(hashSetOf()) { it.id }
            val limit = kotlinx.coroutines.sync.Semaphore(3)
            val perPlugin = coroutineScope {
                records.map { record ->
                    async {
                        limit.withPermit {
                            val manifest = record.manifest
                            val localSources = mutableListOf<Source>()
                            var issue: String? = if (host.paused(record.id)) "插件多次停止，请重新启动" else null
                            for (decl in manifest.sources) {
                                val id = decl.id
                                if (host.paused(record.id) || !record.owns(id)) continue
                                val account = record.active(id)
                                try {
                                    val operation = log?.nextOperation()
                                    val span = log?.nextOperation()
                                    log.measure("plugins.registration", operation, started = false, pluginId = record.id, span = span) {
                                        val trace = if (log?.detailed == true && operation != null && span != null)
                                            PluginCallTrace(log, operation, span, record.id, null) else null
                                        val (reg, supported) = runInterruptible {
                                            host.registrationAndMembers(record, id, account.orEmpty(), trace)
                                        }
                                        metaCache[MetaKey(id, record.installation, record.revision, account.orEmpty())] =
                                            reg.catalogMetadata()
                                        val members = commands.filter { (member, cap) ->
                                            coda.plugins.PluginFeatures.control(cap, member) !in record.grants.deniedFeatures &&
                                                reg.obj(cap).optBoolean(member) && (cap to member) in supported
                                        }.keys
                                        val channels = reg.obj("auth@1").optJSONArray("qrChannels").rows()
                                            .associate { it.getString("id") to it.getString("name") }
                                        val availability = if (reg.obj("").optBoolean("getAvailability")) runInterruptible {
                                            host.invoke(id, "", "getAvailability", JSONArray(), account.orEmpty(),
                                                trace = trace?.forMember("getAvailability")) as? JSONObject
                                        } else null
                                        val reason = availability?.takeIf { !it.optBoolean("configured") }?.text("message") ?:
                                            if (availability != null && !availability.optBoolean("configured")) "请先配置来源" else null
                                        localSources += Source(id, decl.name, record.id,
                                            if (record.modes[id] == SourceMode.MatchOnly) matchingMembers(members) else members,
                                            account, reason, channels, matchOnly = record.modes[id] == SourceMode.MatchOnly,
                                            installation = record.installation,
                                            shelves = if ("getSectionItems" in members && record.modes[id] == SourceMode.Enabled)
                                                reg.exploreShelves(!account.isNullOrBlank()) else emptyList(),
                                            serviceRevision = record.revision.takeIf { manifest.services.any { spec -> spec.source == id } },
                                            foreignAudio = reg.obj("playback.audio@1").optBoolean("foreignSongs"),
                                            signingIssue = record.signingIssue(id,account))
                                    }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) {
                                    issue = "来源 $id 激活失败，请检查权限或回退"
                                }
                            }
                            val ext = Extension(record.id, manifest.name, manifest.version, record.enabled, record.grants.permissions,
                                record.grants.hosts, manifest.sources.map { it.id }, manifest.updateURL != null || record.indexUrl != null ||
                                    record.id in offered,
                                record.previous != null, services = manifest.services.associate { it.id to record.reviewedBinding(it)?.endpoint.orEmpty() },
                                error = issue, modes = record.modes.mapValues { it.value.name },
                                details = record.extensionDetails(host.packages.directory(record.id, record.digest)))
                            localSources to ext
                        }
                    }
                }.awaitAll()
            }
            val sources = perPlugin.flatMap { it.first }
            val plugins = perPlugin.map { it.second }
            expiredLogins.retainAll(records.flatMap { owner -> owner.logins.map { it.stateKey } }.toSet())
            val accounts = records.flatMap { owner -> owner.logins.filter { owner.owns(it.source) } }.map { Account(it.source, it.account, it.name, it.avatar, it.stateKey in expiredLogins) }
            val indexes = saved.associate { index ->
                index.url to ExtensionIndex(index.name, index.offers())
            }
            mutable.value = PlatformState(sources, plugins + lx.list(), accounts, indexes.keys.toList(), indexes = indexes)
        }
    }
    suspend fun changed(sourceIds: Collection<String>) {
        sourceIds.forEach(invalidated)
        refresh()
    }
    suspend fun call(
        id: String, member: String, vararg args: Any?, account: String? = null, login: Boolean = false, expected: PluginRecord? = null,
        operation: Long? = null, parent: Long? = null,
    ): Any? {
        val capability = commands.getValue(member) // Whitelist before constructing a diagnostic event.
        val event = when (capability) {
            "auth@1" -> "login"
            "playback.audio@1" -> "resolution"
            "lyrics@1" -> "lyrics"
            else -> "plugins"
        } + "." + member.lowercase()
        val active = host.list().firstOrNull { it.owns(id) }
        val traceId = operation ?: log?.nextOperation()
        val span = log?.nextOperation()
        return log.measure(event, operation = traceId, started = false, pluginId = active?.id,
            member = member, span = span, parent = parent) {
            checkNotNull(active) { "来源已停用或尚未安装" }
            if (expected != null) check(expected === active) { "来源或账号已变更" }
            val current = active.sourceIdentity(id)
            val registered = source(id)
            check(registered.installation == active.installation) { "来源已更换，请刷新" }
            require(member in registered.members) { "该来源未提供此功能" }
            require(login || account.isNullOrEmpty() || current.third == account) { "账号已切换，请重新打开" }
            val payload = JSONArray().apply { args.forEach { put(it ?: JSONObject.NULL) } }
            validateCatalogPayload(payload,id,current.third,active.installation)
            val result = runInterruptible(Dispatchers.IO) {
                val trace = if (log?.detailed == true && traceId != null && span != null)
                    PluginCallTrace(log, traceId, span, active.id, member) else null
                host.invoke(id, capability, member, payload, if (login) account.orEmpty() else current.third,
                    expected = active, trace = trace)
            }
            currentCoroutineContext().ensureActive()
            check(snapshot(id) == current) { "来源或账号已变更" }
            result
        }
    }
}

internal class Platforms(
    private val gateway: Gateway, accounts: Accounts, management: Management, catalog: MusicCatalog,
) : Online, SignIn by accounts, Extensions by management, Catalog by catalog {
    override suspend fun rejectRecommendation(song: Song,daily: Boolean): Song? {
        val record = gateway.owner(song.sourceId)
        check(record.active(song.sourceId).orEmpty() == song.accountId)
        val reply = gateway.call(song.sourceId,"dislikeSong",song.wire(),if (daily) "daily" else "fm",
            account = song.accountId,expected = record)
        reply.checkedWrite()
        if (!daily) return null
        val next = (reply as? JSONObject)?.song(song.sourceId,song.accountId,record.installation)
        require(next != null && next.title.isNotBlank() && next.key != song.key) { "未收到有效的替换歌曲" }
        return next
    }
    override suspend fun uploadCloudFile(source: String, path: String, identity: Triple<String, Long, String>) = withContext(Dispatchers.IO) {
        val record = gateway.owner(source)
        val account = record.active(source).orEmpty()
        check(account.isNotBlank() && identity == Triple(record.installation,record.revision,account)) { "来源或账户已变更" }
        check("uploadCloudFile" in gateway.source(source).members && gateway.allowed(source, "upload")) {
            "请在插件权限中允许上传"
        }
        val handle = gateway.host.registerFile(source,account,File(path),record)
        try {
            gateway.call(source,"uploadCloudFile",handle,account = account,expected = record).checkedWrite()
        } finally { gateway.host.releaseFile(source,account,handle) }
    }
    override suspend fun removeCloudFile(file: CloudFile) {
        val record = gateway.owner(file.sourceId)
        require(file.account.isNotEmpty() && file.cloudId != null && file.installation == record.installation)
        val id = JSONArray(file.cloudId).get(0)
        require(validCloudId(id))
        // Android ScriptCloud passes null for entries without a matched catalogue song.
        gateway.call(file.sourceId,"deleteCloudTrack",null,id,account = file.account, expected = record).checkedWrite()
    }
    override suspend fun membership(source: String): String {
        val record = gateway.owner(source)
        val account = record.active(source) ?: error("请先登录")
        val credentials = requireNotNull(record.login(source,account)).credentials.value
        val result = gateway.call(source,"getMembership",JSONObject(credentials),account = account, expected = record) as JSONObject
        return result.text("name") ?: when (result.opt("isMember")) {
            true -> "已开通会员"
            false -> "普通用户"
            else -> "未提供会员信息"
        }
    }
    override suspend fun status(entry: Entry): Boolean? {
        val member = when (entry.category) {
            Category.ALBUM -> "isAlbumSubscribed"
            Category.ARTIST -> "isArtistFollowed"
            else -> return null
        }
        if (entry.accountId.isBlank() || member !in gateway.source(entry.sourceId).members) return null
        return gateway.call(entry.sourceId,member,entry.wire(),account = entry.accountId) as? Boolean
    }
    override suspend fun heartbeat(song: Song, playlist: Entry?): List<Song> {
        require(playlist == null || playlist.sourceId == song.sourceId && playlist.accountId == song.accountId)
        val record = gateway.owner(song.sourceId)
        return gateway.call(song.sourceId,"getIntelligenceList",song.wire(),playlist?.wire(),
            account = song.accountId, expected = record).array().rows().map { it.song(song.sourceId,song.accountId,record.installation) }
    }
    override val state = gateway.state
    override suspend fun refresh() = gateway.refresh()
}

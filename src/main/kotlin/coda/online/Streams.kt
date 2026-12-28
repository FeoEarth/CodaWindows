// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.*
import coda.plugins.PluginFailure
import kotlinx.coroutines.*
import coda.library.publicRecording
import coda.lyrics.recording
import org.json.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap

private const val AUDIO = "playback.audio@1"
private val qualityNames = qualityLabels

// A saved public recording can outlive its catalog. Only an active, matching
// installation can receive the original wire object or authorize downloads.
private enum class PlaybackOrigin { Current, PublicOnly }

private fun Gateway.playbackOrigin(song: Song): PlaybackOrigin? {
    val owner = host.list().firstOrNull { it.owns(song.sourceId) }
        ?: return if (song.publicRecording()) PlaybackOrigin.PublicOnly else null
    if (song.installation.isNotBlank() && song.installation != owner.installation) return null
    if (song.accountId.isNotEmpty() && song.accountId != owner.active(song.sourceId)) return null
    return PlaybackOrigin.Current
}

internal suspend fun Gateway.tiers(song: Song): List<Tier> = withContext(Dispatchers.IO) {
    val origin = playbackOrigin(song) ?: return@withContext emptyList()
    val answer = mutableListOf<Tier>()
    for (source in state.value.sources.filter { "getAudioSource" in it.members }) {
        val foreign = source.id != song.sourceId
        if (!foreign && origin != PlaybackOrigin.Current) continue
        val info = meta(source.id,AUDIO)
        if (foreign && (!info.optBoolean("foreignSongs") || !song.publicRecording())) continue
        val choices = if ("qualityOptions" in source.members && allowed(source.id,"probe") &&
            allowed(source.id,"playback") && (!foreign || allowed(source.id,"automatic"))) {
            try {
                call(source.id, "qualityOptions", if (foreign) song.foreign() else song.wire()).array().rows()
            } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { emptyList() }
        } else emptyList()
        val declared = info.optJSONArray("qualities").texts()
        val options = choices.ifEmpty { declared.ifEmpty { listOf("standard") }.map { JSONObject().put("quality",it) } }
        for (tier in options.take(32)) {
            val requested = tier.text("quality") ?: continue
            val actual = tier.text("actual") ?: requested
            val title = tier.text("title") ?: qualityNames[actual] ?: actual
            answer += Tier(Selection(requested,source.id),"${source.name} · $title",tier.text("restriction"))
        }
    }
    if (song.publicRecording()) answer + lxTiers(song) else answer
}

// Plugin SDK §12: no-stream means the song exists but has no playable URL.
// Android PlaybackRouting also recognises unavailable. Never infer this from
// prose, malformed responses, missing songs, or a failed HTTP transaction.
internal fun PluginFailure.tierUnavailable() =
    code in setOf("no-stream", "unavailable") && (responseStatus == null || responseStatus in 200..299)

internal fun lowerPlaybackTier(requested: String, available: List<String>, failure: PluginFailure): String? {
    if (!failure.tierUnavailable() || requested !in available || qualityLevel(requested) in setOf("sky", "jyeffect")) return null
    return lowerOrdinaryTiers(available,requested).firstOrNull()
}

internal fun spatialFallbackTier(
    requested: String, target: String, available: List<String>, automaticSpatial: Boolean,
    foreignSongs: Boolean, preview: Boolean, failure: PluginFailure,
): String? {
    if (!automaticSpatial || foreignSongs || preview || requested !in available || qualityLevel(requested) != "sky") return null
    if (!failure.tierUnavailable()) return null
    return preferredTier(available, target)?.takeUnless { qualityLevel(it) in setOf("sky", "jyeffect") }
}

internal class Streams(
    private val gate: Gateway, private val cache: MediaCache, private val preferred: () -> String,
) : Resolver, QualityResolver, coda.playback.SourceWarmup, AutoCloseable {
    @Volatile var offline: (Song) -> String? = { null }
    @Volatile var downloaded: (Song) -> List<DownloadedAudio> = { emptyList() }
    @Volatile override var metered = false
    @Volatile var disconnected = false
    override fun isDisconnected() = disconnected
    var preferSpatialAudio: () -> Boolean = { false }
    var raceLx: () -> Boolean = { true }
    var downloadPreference: () -> String = preferred
    var sourceOrder: () -> List<String> = { emptyList() }
    private data class Key(val song: String, val provider: String, val tier: String, val dedicated: Boolean,
        val revision: Triple<String,Long,String>?, val raw: String?, val installation: String, val flexible: Boolean = false,
        val version: String? = null)
    private sealed interface TierResult
    private data class Answer(val stream: Stream, val rights: DownloadRights, val reuseUntil: Long, @Volatile var facts: QualityFacts? = null) : TierResult
    private data class Unavailable(val error: PluginFailure, val request: JSONObject) : TierResult
    private val scheduler = PlaybackResolutionScheduler<Key,TierResult>()
    private val resolved = ConcurrentHashMap<Key, Answer>()
    val downloads = Resolver { song, choice, refresh -> online(song,choice,refresh,true,false) }

    override lateinit var inspect: suspend (Stream) -> QualityFacts
    var mode: () -> String = { "auto" }
    override fun allowsAudio(song: Song, provider: String) = gate.state.value.allowsAudio(mode(),song,provider)
    private val matching = PlaybackMatching(gate) { sourceOrder() }
    private val history = SourceHistory()

    private fun binding(id: String) = if (gate.lx.owns(id)) Triple(gate.lx.binding(id),0L,"") else gate.snapshot(id)

    suspend fun checkLxLatency(song: Song,id: String): Long = withContext(Dispatchers.IO) {
        require(song.publicRecording()) { "请先选择可匹配的在线曲目" }
        val origin = checkNotNull(gate.playbackOrigin(song)) { "歌曲来源或账号已变更" }
        val generation = gate.lx.binding(id)
        val tier = gate.lxTiers(song).distinctScriptTiers().filter { it.selection.provider == id }
            .minByOrNull { qualityRank(it.selection.quality) } ?: throw LxCatalogRequired()
        fun verify() {
            check(gate.playbackOrigin(song) == origin && gate.lx.binding(id) == generation)
        }
        val start = System.nanoTime()
        val result = matching.resolve(song,tier.selection,false,generation,::verify) { it }
        runInterruptible {
            cache.probe(result.audio.url) { address ->
                verify()
                result.catalog?.checkCurrent(gate)
                gate.lx.check(id,address)
            }
        }
        maxOf(1L,(System.nanoTime() - start) / 1_000_000)
    }

    private fun expired(id: String,account: String) = account.isNotEmpty() && gate.state.value.accounts.any {
        it.sourceId == id && it.id == account && it.expired
    }

    private fun copies(song: Song) = resolved.entries.filter { (k,v) ->
        k.song == song.key && k.installation == song.installation && gate.playbackOrigin(song) != null &&
            k.raw == song.raw && !k.dedicated && !v.stream.preview && cache.valid(v.stream.url)
    }

    private suspend fun checked(song: Song, stream: Stream): QualityFacts {
        if (stream.preview) throw AudioDurationMismatch()
        val facts = inspect(stream)
        if (!song.matchesAudioDuration(facts.durationMs)) throw AudioDurationMismatch()
        // Read the authorized audio length already seen by the playback
        // proxy. A separate HEAD can cost a request and reveal a stale URL.
        val size = if (stream.url.startsWith("http://")) cache.audioBytes(stream.url)
            else File(stream.url).length().takeIf { it > 0 }
        return facts.copy(sizeBytes = size)
    }

    private suspend fun verified(song: Song, answer: Answer): QualityFacts {
        val facts = answer.facts ?: checked(song,answer.stream)
        currentCoroutineContext().ensureActive()
        check(cache.valid(answer.stream.url))
        if (answer.facts == null) answer.facts = facts
        return facts
    }

    override suspend fun downloadTiers(song: Song): List<Tier> = withContext(Dispatchers.IO) {
        val id = song.sourceId
        if (gate.playbackOrigin(song) != PlaybackOrigin.Current || !song.publicRecording() || !gate.allowed(id,"download") || !gate.allowed(id,"playback"))
            return@withContext emptyList()
        val source = gate.state.value.sources.singleOrNull { it.id == id && it.problem == null &&
            ("getAudioSource" in it.members || "getDownloadSource" in it.members) } ?: return@withContext emptyList()
        val revision = binding(id)
        val meta = gate.meta(id,AUDIO)
        if (gate.owner(id).manifest.extensions.preview == id || meta.optBoolean("previewOnly") ||
            song.accountId.isNotEmpty() && revision.third != song.accountId || revision != binding(id) || expired(id,revision.third) ||
            pluginDownloadRights(meta,null) == DownloadRights.Denied) return@withContext emptyList()
        meta.optJSONArray("qualities").texts().distinct().take(32).ifEmpty { listOf("standard") }.map { tier ->
            Tier(Selection(tier,id),"${source.name} · ${qualityLabels[qualityLevel(tier)] ?: "音质未知"}")
        }
    }

    override suspend fun inventory(song: Song, selection: Selection): List<QualityOption> = withContext(Dispatchers.IO) {
        val rows = mutableListOf<QualityOption>()
        val files = downloaded(song).ifEmpty {
            offline(song)?.let { listOf(DownloadedAudio("",it,"")) }.orEmpty()
        }
        for (file in files) {
            val choice = if (file.id.isEmpty()) Selection(provider = "local") else downloadChoice(file.id)
            val local = QualityOption(QualityGroup.Local, if (song.sourceId == "local") "本地文件" else "已下载", choice)
            rows += try { local.copy(verified = checked(song,Stream(file.path,quality = file.quality))) }
                catch (_: TimeoutCancellationException) { local.copy(issue = "检查超时") }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { local.copy(issue = "本地文件无法验证") }
        }
        if (song.sourceId == "local") return@withContext rows
        val origin = gate.playbackOrigin(song) ?: return@withContext rows
        val state = gate.state.value
        for (source in state.sources.sortedBy { it.id != song.sourceId }) {
            if ("getAudioSource" !in source.members) continue
            val id = source.id
            val own = id == song.sourceId
            if (own && origin != PlaybackOrigin.Current) continue
            if (!own && !song.publicRecording()) continue
            try {
                val revision = binding(id)
                val meta = gate.meta(id,AUDIO)
                val standalone = meta.optBoolean("foreignSongs")
                val group = when {
                    own -> QualityGroup.Original
                    standalone -> QualityGroup.Custom
                    else -> QualityGroup.Platform
                }
                val preview = gate.owner(id).manifest.extensions.preview == id || meta.optBoolean("previewOnly")
                val access = when {
                    expired(id,revision.third) -> AccessIssue.SignIn
                    source.problem != null -> source.signingIssue
                    !gate.allowed(id,"playback") -> AccessIssue.Playback
                    !gate.allowed(id,"probe") -> AccessIssue.Probe
                    preview -> null
                    !own && !standalone && !gate.allowed(id,"search") -> AccessIssue.Search
                    else -> null
                }
                val issue = when {
                    access == AccessIssue.SignIn -> "账号已过期"
                    source.problem != null -> "来源未配置"
                    access == AccessIssue.Playback -> "未授权播放"
                    access == AccessIssue.Probe -> "未授权查询"
                    preview -> "仅提供试听"
                    access == AccessIssue.Search -> "未授权搜索"
                    !own && !standalone && "searchSongs" !in source.members -> "无法搜索匹配"
                    else -> null
                }
                val name = state.accounts.find { it.sourceId == id && it.id == source.account }?.name
                val tiers = meta.optJSONArray("qualities").texts().distinct().take(32).ifEmpty { listOf("standard") }
                for (tier in tiers) {
                    val choice = if (group == QualityGroup.Platform && selection.provider == id && selection.quality == tier)
                        selection else Selection(tier,id)
                    rows.add(QualityOption(group,source.name,choice,issue,account = name, revision = revision,
                        automatic = gate.allowed(id,"automatic"), hasOptions = "qualityOptions" in source.members && issue == null,
                        accessIssue = access))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                rows += QualityOption(QualityGroup.Platform,source.name,Selection(provider = id),"来源不可用")
            }
        }
        if (song.publicRecording()) for (tier in gate.lxTiers(song).distinctScriptTiers()) {
            val id = tier.selection.provider
            val plugin = state.plugins.firstOrNull { it.id == id && it.enabled } ?: continue
            val revision = runCatching { binding(id) }.getOrNull() ?: continue
            rows.add(QualityOption(QualityGroup.Custom,plugin.name,tier.selection,revision = revision,automatic = plugin.lxAutomatic))
        }
        resources(song,rows)
    }

    override suspend fun resources(song: Song, previous: List<QualityOption>) = withContext(Dispatchers.IO) {
        val rows = mutableListOf<QualityOption>()
        // Even a complete file may be a rejected version. A manual recording
        // belongs only to the picker or queue item holding its verified pin.
        val known = copies(song).filter { (k,v) ->
            k.version == null || v.facts != null && previous.any { !it.cached && it.selection.pin == v.stream.pin }
        }
        val state = gate.state.value
        for ((k,v) in known) {
            if (!cache.complete(v.stream.url)) continue
            val name = state.sources.find { it.id == k.provider }?.name ?: state.plugins.find { it.id == k.provider }?.name
            rows += QualityOption(QualityGroup.Local,"已缓存 · ${name ?: "在线音源"}",
                Selection(k.tier,k.provider,v.stream.pin), verified = v.facts, cached = true, revision = k.revision)
        }
        val localPins = downloaded(song).mapTo(hashSetOf()) { downloadChoice(it.id).pin }
        for (row in previous.filterNot { it.cached }) {
            if (row.group == QualityGroup.Local) {
                if (row.selection.pin in localPins || row.selection.pin.isEmpty() && offline(song) != null) rows += row
                continue
            }
            val found = known.firstOrNull { (k,v) -> k.provider == row.selection.provider &&
                k.tier == row.selection.quality && k.revision == row.revision &&
                (if (row.selection.pin.isNotEmpty()) row.selection.pin == v.stream.pin else k.version == null) }?.value
            rows += if (found == null) row.copy(selection = row.selection.copy(pin = ""),verified = null) else row.copy(verified = found.facts,
                selection = row.selection.copy(pin = found.stream.pin))
        }
        rows
    }

    // Never hand another catalog the original platform's credentials or raw song object.
    private suspend fun request(song: Song,id: String,meta: JSONObject): JSONObject {
        if (id == song.sourceId) return song.wire()
        require(song.publicRecording())
        if (meta.optBoolean("foreignSongs")) return song.foreign()
        return matching.requireMatch(song,MatchCatalog(id,gate.snapshot(id))).wire()
    }

    private fun checkRow(song: Song,row: QualityOption) {
        val id = row.selection.provider
        require(allowsAudio(song,id)) { "所选音源不符合当前音源模式" }
        val origin = gate.playbackOrigin(song)
        require(origin != null && (id != song.sourceId || origin == PlaybackOrigin.Current))
        require(row.issue == null && binding(id) == row.revision)
        if (!gate.lx.owns(id)) require(gate.allowed(id,"probe") && gate.allowed(id,"playback"))
    }

    override suspend fun claims(song: Song,row: QualityOption) = withContext(Dispatchers.IO) {
        checkRow(song,row)
        val id = row.selection.provider
        val owner = gate.owner(id)
        val dto = request(song,id,gate.meta(id,AUDIO))
        checkRow(song,row)
        val options = gate.call(id,"qualityOptions",dto,expected = owner).array().rows()
        checkRow(song,row)
        options.take(32).mapNotNull { option ->
            val tier = option.text("quality") ?: return@mapNotNull null
            row.copy(selection = Selection(tier,id), verified = null, hasOptions = false,
                issue = option.text("restriction")?.let { "账号或音质受限" })
        }.distinctBy { it.selection }
    }

    override suspend fun query(song: Song,row: QualityOption,version: Song?): QualityOption = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val choice = row.selection
        require(allowsAudio(song,choice.provider)) { "所选音源不符合当前音源模式" }
        if (!row.cached) checkRow(song,row)
        if (version != null) {
            require(!row.cached && row.group == QualityGroup.Platform && version.sourceId == choice.provider &&
                version.sourceId != song.sourceId && version.installation == row.revision?.first &&
                version.accountId == row.revision.third && gate.allowed(choice.provider,"search"))
            require(song.publicRecording() && playbackRecording(song.recording(),listOf(version)) != null &&
                version.wire().text("id") == version.id) { "录音版本不符" }
        }
        val stream = if (row.cached) route(song,choice,false,false)
            else online(song,choice,false,false,false,row.revision,version = version)
        val checked = checked(song,stream)
        val facts = checked.copy(verificationMs = (System.nanoTime() - started) / 1_000_000L)
        currentCoroutineContext().ensureActive()
        if (!row.cached) checkRow(song,row)
        check(allowsAudio(song,stream.provider)) { "音源模式已更改" }
        val answer = copies(song).firstOrNull { it.value.stream.pin == stream.pin }?.value
        if (answer != null) answer.facts = facts
        else check(!row.cached && cache.valid(stream.url)) { "音频授权已失效，请重新查询" }
        row.copy(selection = choice.copy(pin = stream.pin), verified = facts)
    }

    override fun prepareWorker(song: Song, selection: Selection) {
        if (song.sourceId == "local" || selection.provider == "local" || gate.playbackOrigin(song) != PlaybackOrigin.Current ||
            !canPreloadOnline(song,selection) || selection == Selection() && offline(song) != null ||
            copies(song).isNotEmpty() || coda.system.memoryPressure()) return
        gate.host.prepareWorker(selection.provider.ifBlank { song.sourceId })
    }

    override fun canPreload(song: Song, selection: Selection): Boolean {
        if (song.sourceId == "local" || selection.provider == "local") return true
        if (selection == Selection() && offline(song) != null) return true
        return canPreloadOnline(song, selection)
    }

    // A cache hit is usable offline only for this recording and grant. Do not
    // turn a probed foreign source into an implicit provider choice, or a
    // partial spool into a background network request.
    private fun offlineCache(song: Song, selection: Selection): Stream? {
        if (song.sourceId == "local" || mode() == "custom" ||
            selection.provider.isNotEmpty() && selection.provider != song.sourceId) return null
        return copies(song).asSequence().filter { (key, answer) ->
            key.provider == song.sourceId && cache.complete(answer.stream.url) &&
                (selection.quality.isEmpty() || selection.quality == key.tier) &&
                (selection.pin.isEmpty() || selection.pin == answer.stream.pin)
        }.maxByOrNull { qualityRank(it.value.stream.quality) }?.value?.stream
    }

    override fun availableOffline(song: Song, selection: Selection): Boolean {
        if (selection.provider == "local" && selection.pin.isNotEmpty())
            return downloaded(song).any { downloadChoice(it.id).pin == selection.pin }
        if (selection == Selection() || selection.provider == "local" || song.sourceId == "local") {
            if (offline(song) != null) return true
        }
        return offlineCache(song, selection) != null
    }

    private fun canPreloadOnline(song: Song, selection: Selection): Boolean {
        val id = selection.provider.ifBlank { song.sourceId }
        if (disconnected || metered || mode() == "custom" || gate.lx.owns(id) ||
            selection.quality.isBlank() && preferred() == "highest") return false
        val record = gate.host.list().firstOrNull { it.owns(id) } ?: return false
        return "prefetch" !in record.grants.deniedFeatures && record.manifest.extensions.preview != id &&
            gate.state.value.sources.any { it.id == id && "getAudioSource" in it.members }
    }
    fun invalidate(source: String) {
        history.clear()
        matching.invalidate(source)
        cache.revoke(source)
        scheduler.invalidate { it.provider == source || it.song.startsWith("${source.length}:$source") }
        resolved.entries.removeIf { it.key.provider == source || !cache.valid(it.value.stream.url) }
    }
    override fun close() { scheduler.close(); matching.close(); resolved.clear(); history.clear() }
    override suspend fun preload(song: Song, selection: Selection): Stream = route(song,selection,false,true)
    override suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream =
        route(song,selection,refresh,false)

    override fun retryResolution() = false

    override suspend fun recover(song: Song, failed: Stream, excluded: Set<String>): Stream {
        if (failed.pin.isNotEmpty()) resolved.entries.removeIf { it.value.stream.pin == failed.pin }
        if (failed.provider != "local" && failed.provider.isNotBlank()) history.begin(song.sourceId).failure(failed.provider)
        return route(song,Selection(),true,false,excluded + failed.provider)
    }

    private suspend fun route(song: Song, selection: Selection, refresh: Boolean, ahead: Boolean,
                              excluded: Set<String> = emptySet()): Stream {
        if (!allowsAudio(song,selection.provider)) {
            require(!ahead)
            return route(song,Selection(),refresh,false,excluded)
        }
        val localChoice = selection.provider == "local"
        if ((localChoice || selection == Selection()) && "local" !in excluded) {
            val file = downloaded(song).firstOrNull { selection.pin.isEmpty() || selection.pin == downloadChoice(it.id).pin }
            if (file != null) return Stream(file.path,quality = file.quality,format = File(file.path).extension.uppercase(),
                provider = "local",pin = downloadChoice(file.id).pin)
            check(!localChoice || selection.pin.isEmpty()) { "指定下载已不可用，请重新选择" }
        }
        if (selection.pin.isNotEmpty()) {
            if (ahead) require(canPreloadOnline(song, selection))
            check(!refresh) { "手动音源已失效，请重新选择" }
            val result = copies(song).singleOrNull { (k,v) -> v.stream.pin == selection.pin &&
                k.provider == selection.provider && k.tier == selection.quality &&
                (v.facts != null || k.version == null && cache.complete(v.stream.url)) }
                ?: error("音频授权已失效，请重新查询")
            check(!disconnected || cache.complete(result.value.stream.url)) { "离线时需要完整的音频副本" }
            return result.value.stream
        }
        if ("local" in excluded) check(!metered && song.publicRecording()) { "本地文件无法读取" }
        if ("local" !in excluded && (song.sourceId == "local" || selection == Selection() || localChoice)) {
            offline(song)?.let { return Stream(it,format = File(it).extension.uppercase(),provider = "local") }
        }
        check(song.sourceId != "local" && selection.provider != "local") { "本地文件已移动或不存在" }
        if (disconnected) {
            check(!ahead) { "离线时暂停网络预加载" }
            return offlineCache(song,selection)?.takeUnless { it.provider in excluded }
                ?: error("当前已离线，这首歌没有可用的本机副本")
        }
        // A local download can disappear between the policy check and this worker.
        // Its availability must never authorize a speculative network request.
        if (ahead) require(canPreloadOnline(song, selection))
        val origin = checkNotNull(gate.playbackOrigin(song)) { "歌曲来源或账号已变更，请重新搜索" }
        val target = qualityLevel(selection.quality.ifBlank { preferred() }).let { if (it == "highest") "jymaster" else it }
        val direct = gate.state.value.sources.firstOrNull {
            origin == PlaybackOrigin.Current && it.id == song.sourceId && "getAudioSource" in it.members
        }
        if (selection.provider.isNotBlank()) return online(song,selection,refresh,false,ahead)
        val spatial = preferSpatialFor(selection, target, preferSpatialAudio())
        val policy = mode()
        val custom = policy == "custom"
        val order = sourceOrder()
        val priority = compareBy<String> { order.indexOf(it).takeIf { n -> n >= 0 } ?: Int.MAX_VALUE }
        val spatialSources = mutableSetOf<String>()
        val platforms = mutableListOf<String>()
        val standalone = mutableListOf<String>()
        if (!ahead && song.publicRecording()) for (other in gate.state.value.sources) {
            if (other.id == song.sourceId || "getAudioSource" !in other.members || other.problem != null ||
                !gate.allowed(other.id,"automatic") || !gate.allowed(other.id,"probe")) continue
            val meta = try { gate.meta(other.id,AUDIO) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { continue }
            if (meta.optBoolean("previewOnly")) continue
            if (spatial && declaredSpatialTier(meta.optJSONArray("qualities").texts()) != null)
                spatialSources += other.id
            if (meta.optBoolean("foreignSongs")) {
                if (policy != "official") standalone += other.id
            } else if (!custom && "searchSongs" in other.members && gate.allowed(other.id,"search")) platforms += other.id
        }
        val scripts = if (!ahead && policy != "official" && song.publicRecording()) gate.lxTiers(song,automatic = true).distinctScriptTiers()
            .map { it.selection }.groupBy { it.provider }.mapNotNull { (id,tiers) ->
                val tier = playbackTier(tiers.map { it.quality },target,spatial) ?: return@mapNotNull null
                if (spatial && qualityLevel(tier) == "sky") spatialSources += id
                id to tiers.first { it.quality == tier }
            }.toMap() else emptyMap()
        val round = history.begin(song.sourceId)
        val scores = round.scores(platforms + standalone + scripts.keys + song.sourceId)
        val latency = if (scripts.size < 2) emptyMap() else gate.state.value.plugins.filter { it.lx }.associate { it.id to it.lxLatencyMs }
        val performance = compareByDescending<String> { scores[it]?.reliability ?: .5 }
            .thenBy { scores[it]?.latencyMs ?: latency[it] ?: Long.MAX_VALUE }
        val scriptOrder = compareByDescending<String> { qualityRank(scripts.getValue(it).quality) }
            .then(performance).thenBy { it }
        // Keep the original platform first and billable sources last. Among
        // otherwise equal fallbacks, prefer declared spatial variants without a probe.
        val fallbackOrder = priority.thenByDescending { it in spatialSources }
            .thenBy { scores[it]?.unreliable == true }
        val external = (standalone.sortedWith(fallbackOrder.then(performance)) + scripts.keys.sortedWith(fallbackOrder.then(scriptOrder)))
            .distinct().sortedWith(priority)
        val options = (listOfNotNull(direct?.id?.takeUnless { custom }) +
            platforms.sortedWith(fallbackOrder.then(performance)) + external).distinct()
        suspend fun resolveCandidate(id: String): Stream {
            val renew = refresh && (excluded.isEmpty() || id in excluded)
            return online(song,scripts[id] ?: selection.copy(provider = id),renew,false,ahead,
                automatic = id != song.sourceId, spatial = spatial,
                allowLowerTier = !ahead && selection == Selection())
        }
        if (options.isEmpty()) {
            if (!ahead && policy != "official" && song.publicRecording()) {
                val tiers = gate.lxTiers(song)
                if (tiers.isNotEmpty() && gate.lxTiers(song,automatic = true).isEmpty())
                    throw PluginFailure("permission-denied","此音源仅限手动选择",
                        failedProvider = tiers.first().selection.provider, blockedFeature = "lxAutomatic")
                // A new, manual-only script still needs a target catalog. When
                // both permissions are off, even the manual tier list is empty.
                if (tiers.isEmpty() && gate.state.value.plugins.any {
                    it.lx && it.enabled && it.error == null && it.sources.isNotEmpty()
                }) throw LxCatalogRequired()
            }
            if (!custom && !ahead && origin == PlaybackOrigin.Current) {
                val owner = gate.owner(song.sourceId)
                if ("playback" in owner.grants.deniedFeatures && owner.manifest.sources.any {
                    it.id == song.sourceId && AUDIO in it.requires
                }) throw PluginFailure("permission-denied","未获音源授权",blockedFeature = "playback")
            }
            throw PluginFailure("no-stream","此来源没有可用的音频能力")
        }
        suspend fun fetch(id: String): Stream {
            if (ahead) return resolveCandidate(id)
            val started = System.nanoTime()
            val stream = try { resolveCandidate(id) } catch (e: PluginFailure) { throw e.atProvider(id) }
            if (stream.preview) return stream
            val first = java.util.concurrent.atomic.AtomicBoolean(true)
            return stream.copy(onFirstPcm = {
                if (first.getAndSet(false)) round.success(id, (System.nanoTime() - started) / 1_000_000)
            })
        }
        suspend fun single(id: String): Stream = try {
            fetch(id)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (!ahead) round.failure(id, failure)
            throw failure
        }
        val window = when (target) {
            "jymaster" -> 6000L
            "sky" -> 3000L
            else -> 1200L
        }
        // A valid URL may have delivered an error page to the decoder. Keep the
        // failed provider out of this race so its metadata cannot win again.
        val candidates = if (excluded.isEmpty()) options else options.filterNot(excluded::contains)
        val retry = excluded.singleOrNull()?.takeIf { it in options }
        if (candidates.isEmpty()) return single(retry ?: throw PluginFailure("no-stream","其他音源均不可用"))
        if (candidates.size == 1 && retry == null) {
            val only = candidates.first()
            try {
                return single(only)
            } catch (error: Exception) {
                // With no alternatives retain one retry for a transient original
                // platform lookup, without replaying a script or the entire race.
                if (ahead || refresh || metered || only != song.sourceId || selection != Selection() ||
                    !error.transientLookupFailure()) throw error
                delay(250)
                return single(only)
            }
        }
        // Repeated service failures shorten only the wait for another platform.
        // A script must never be started earlier because of a platform timeout.
        val slow = if (metered || scores.isEmpty()) emptySet() else candidates.zipWithNext().mapNotNull { (id, next) ->
            id.takeIf { next in platforms && scores[id]?.unreliable == true }
        }.toSet()
        val race = orderedAudio(candidates,external.toSet(),window,qualityRank(target),spatial = spatial,slow = slow,
            concurrentLx = if (raceLx()) scripts.keys else emptySet(),fetch = ::fetch)
        currentCoroutineContext().ensureActive()
        race.causes.forEach { (id, error) -> round.failure(id,error) }
        race.choice?.let { return it.second }
        if (retry != null) try {
            return single(retry)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            throw race.failure(candidates.first(),error)
        }
        throw race.failure(candidates.first())
    }

    private suspend fun online(
        song: Song, selection: Selection, refresh: Boolean, download: Boolean, ahead: Boolean,
        expected: Triple<String,Long,String>? = null, automatic: Boolean = false, spatial: Boolean = false,
        allowLowerTier: Boolean = false, version: Song? = null,
    ): Stream = withContext(Dispatchers.IO) {
        val source = song.sourceId
        val id = selection.provider.ifBlank { source }
        val custom = gate.lx.owns(id)
        val foreign = source != id
        if (!download) require(allowsAudio(song,id)) { "所选音源不符合当前音源模式" }
        val origin = checkNotNull(gate.playbackOrigin(song)) { "歌曲来源或账号已变更，请重新搜索" }
        check(origin == PlaybackOrigin.Current || foreign && !download && !ahead) { "原平台不可用" }
        val owner = binding(id)
        require(expected == null || owner == expected)
        val plugin = if (custom) null else gate.owner(id)
        // An LX binding changes on every permission, script or enablement change.
        // Validate the immutable song and tier once, then recheck the binding on
        // each cache read without rebuilding every installed script's tier list.
        if (custom && automatic) check(gate.lxTiers(song,automatic = true).any { it.selection == selection })
        fun checkBinding() {
            check(gate.playbackOrigin(song) == origin) { "歌曲来源或账号已变更，请重新搜索" }
            if (custom) {
                check(gate.lx.binding(id) == owner.first)
            } else {
                check(gate.snapshot(id) == owner)
                if (expired(id,owner.third)) throw PluginFailure("auth-required","账号已过期")
                if (!gate.allowed(id,"playback"))
                    throw PluginFailure("permission-denied","未获音源授权",blockedFeature = "playback")
                if (automatic && (!gate.allowed(id,"automatic") || !gate.allowed(id,"probe")))
                    throw PluginFailure("permission-denied","未获音源授权")
            }
        }
        checkBinding()
        val meta = if (custom) JSONObject() else gate.meta(id,AUDIO)
        val preview = !custom && (gate.owner(id).manifest.extensions.preview == id || meta.optBoolean("previewOnly"))
        if (version != null) require(foreign && !custom && !automatic && !preview && !download && !meta.optBoolean("foreignSongs"))
        require(!foreign || song.publicRecording() && (custom || meta.optBoolean("foreignSongs") || "searchSongs" in gate.source(id).members))
        if (download) {
            require(!foreign && !preview && song.publicRecording() && pluginDownloadRights(meta,null) != DownloadRights.Denied) {
                "此来源不允许保存音频"
            }
            if (!gate.allowed(id,"download"))
                throw PluginFailure("permission-denied","未获下载授权",blockedFeature = "download")
        }
        val targetTier = selection.quality.ifBlank { if (download) downloadPreference() else preferred() }
        val available = meta.optJSONArray("qualities").texts()
        val tier = when {
            selection.quality.isNotBlank() && selection.quality != "highest" -> selection.quality
            available.isNotEmpty() -> playbackTier(available,targetTier,spatial && !download) ?: error("没有匹配期望的音质")
            targetTier == "highest" -> "jymaster"
            else -> targetTier
        }
        val dedicated = download && "getDownloadSource" in gate.source(id).members
        suspend fun prepare(row: JSONObject, match: MatchSource? = null): Answer {
            currentCoroutineContext().ensureActive()
            checkBinding()
            val duration = row.optLong("durationMs",0L).coerceIn(0L,86_400_000L)
            if (preview) require(duration in 1..30000L && !foreign) { "试听时长无效" }
            val shortPreview = duration in 1L..30_000L && song.durationMs > 32_000L
            if (foreign && !custom && !meta.optBoolean("foreignSongs") && duration > 0 && !shortPreview) {
                require(kotlin.math.abs(duration - song.durationMs) <= coda.lyrics.LyricMatching.playbackTolerance(song.durationMs)) {
                    "音频时长不符"
                }
            }
            val rights = if (foreign || preview || !song.publicRecording() ||
                shortPreview) DownloadRights.Denied
                else pluginDownloadRights(meta,row)
            if (dedicated) require(rights != DownloadRights.Denied) { "受保护或试听音频不能保存" }
            val url = row.getString("url")
            val encryption = row.optJSONObject("encryption")
            require(row.isNull("encryption") || encryption != null) { "无效的加密音频描述" }
            if (encryption != null) {
                val scheme = encryption.getString("scheme")
                val token = if (!encryption.has("key") && scheme == "qmc") "" else encryption.getString("key")
                require(token.length <= 16384 && (scheme == "qmc" || scheme == "qishui" && token.isNotBlank()))
            }
            var verifiedUrl: String? = null
            var verifiedIdentity: Any? = null
            var verifiedGrants: Any? = null
            fun verify(target: String) {
                checkBinding()
                match?.checkCurrent(gate)
                if (dedicated) check(gate.allowed(id,"download"))
                val currentBinding = if (custom) gate.lx.binding(id) else gate.snapshot(id)
                val currentGrants = if (custom) null else gate.owner(id).grants
                if (target != verifiedUrl || currentBinding != verifiedIdentity || currentGrants !== verifiedGrants) {
                    if (custom) gate.lx.check(id,target) else gate.host.checkUrl(id,target)
                    verifiedUrl = target
                    verifiedIdentity = currentBinding
                    verifiedGrants = currentGrants
                }
            }
            // A first-use prompt must not hold the cache's lease/close monitor. Keep
            // the normal verification inside the lease and on each redirect as well.
            if (!custom && url.startsWith("http://", ignoreCase = true)) runInterruptible { verify(url) }
            val handle = cache.lease(setOfNotNull(source,id,match?.id),url,encryption?.getString("scheme"),encryption?.optString("key").orEmpty(),
                meta.optBoolean("wholeFile"), verify = ::verify)
            val stream = Stream(handle,row.text("quality").orEmpty(),row.text("format").orEmpty(),
                durationMs = duration,
                provider = id, pin = java.util.UUID.randomUUID().toString(),
                preview = preview || shortPreview,
                exportable = rights == DownloadRights.Export, hold = { cache.hold(handle) })
            resolved.entries.removeIf { !cache.valid(it.value.stream.url) }
            currentCoroutineContext().ensureActive()
            checkBinding()
            return Answer(stream,rights,System.currentTimeMillis() + 5 * 60_000L)
        }
        suspend fun resolveTier(tier: String, matched: JSONObject? = null): TierResult {
            // A reviewed tie cannot be reused by automatic playback or another version.
            val key = Key(song.key,id,tier,dedicated,owner,song.raw,song.installation,version = version?.id)
            if (refresh) resolved.remove(key)
            // A manual query must not join an automatic LX fallback to a different tier.
            val requestKey = if (custom && automatic && allowLowerTier) key.copy(flexible = true) else key
            return scheduler.resolve(requestKey,ahead,keepAlive = !custom) {
                checkBinding()
                val now = System.currentTimeMillis()
                val previous = resolved[key]
                if (previous != null && (previous.reuseUntil > now || cache.complete(previous.stream.url)) && cache.valid(previous.stream.url)) return@resolve previous
                if (custom) return@resolve matching.resolve(song,Selection(tier,id),automatic,owner.first,::checkBinding,allowLowerTier) { lx ->
                    val row = JSONObject().put("url",lx.audio.url).apply {
                        lx.audio.qishuiAuth?.let { put("encryption",JSONObject().put("scheme","qishui").put("key",it.value)) }
                    }
                    val answer = prepare(row,lx.catalog)
                    if (automatic) {
                        try {
                            verified(song,answer)
                        } catch (failure: Exception) {
                            cache.discard(answer.stream.url)
                            throw failure
                        }
                    }
                    // A downgrade belongs to its own tier. Never publish a
                    // failed probe or label the lower tier as the request.
                    resolved[key.copy(tier = lx.tier)] = answer
                    answer
                }
                val member = if (dedicated) "getDownloadSource" else "getAudioSource"
                val request = matched ?: version?.wire() ?: request(song,id,meta)
                checkBinding()
                // Keep search and binding failures outside the audio-only retry.
                val row = try {
                    gate.call(id,member,request,tier,expected = plugin) as? JSONObject ?: error("插件未返回音频")
                } catch (failure: PluginFailure) {
                    if (member != "getAudioSource") throw failure
                    return@resolve Unavailable(failure, request)
                }
                prepare(row).also { resolved[key] = it }
            }
        }
        // Each waiter decides independently after the shared request finishes.
        // A manual selection sharing the spatial key must never receive the fallback.
        val answer = when (val first = resolveTier(tier)) {
            is Answer -> first
            is Unavailable -> {
                val standalone = meta.optBoolean("foreignSongs")
                val fallback = spatialFallbackTier(tier, targetTier, available,
                    spatial && selection.quality.isBlank() && !custom && !download, standalone, preview, first.error)
                    ?: if (allowLowerTier && !preview && !standalone && !custom && !download)
                        lowerPlaybackTier(tier, available, first.error) else null
                if (fallback == null) throw first.error
                currentCoroutineContext().ensureActive()
                checkBinding()
                // Reuse the recording match but acquire the ordinary tier's own cache key.
                when (val second = resolveTier(fallback, first.request)) {
                    is Answer -> second
                    is Unavailable -> throw second.error
                }
            }
        }
        checkBinding()
        if (!download) check(allowsAudio(song,id)) { "音源模式已更改" }
        // Automatic external sources compete on decoded quality, including
        // previously cached URLs from manual queries that lack measurements.
        if (automatic && (custom || meta.optBoolean("foreignSongs"))) {
            val facts = try {
                verified(song,answer)
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                resolved.entries.removeIf { it.value === answer }
                throw failure
            }
            return@withContext answer.stream.copy(quality = facts.quality,format = facts.format,durationMs = facts.durationMs)
        }
        if (download) {
            require(gate.allowed(id,"download") && answer.rights != DownloadRights.Denied) { "受保护或试听音频不能保存" }
        }
        if (!download) answer.stream else answer.stream.copy(verifyStorage = {
            checkBinding()
            check(gate.allowed(id,"download") && cache.valid(answer.stream.url)) { "下载许可已变更" }
        })
    }
}

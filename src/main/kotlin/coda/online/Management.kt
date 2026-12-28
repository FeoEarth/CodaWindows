// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.network.SourceAddresses
import coda.network.originKey
import coda.network.parseNetworkAddress
import coda.core.*
import coda.measure
import coda.plugins.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files

internal val permissionLabels = mapOf("net" to "访问网络", "secrets" to "加密存储", "storage" to "本地存储",
    "ui.web" to "打开网页", "files.pick" to "读取手动选择的文件")

/** Validate the actual authority. Truncating the path before checking the input could broaden
 * an apparent single-resource approval to all requests to the origin. */
internal fun reviewedOrigin(raw: String): String {
    val text = raw.trim()
    val authority = text.substringAfter("://", "").removeSuffix("/")
    require(authority.isNotEmpty() && authority.none { it in "/?#@\\%" }) { "地址应仅包含协议、主机和端口" }
    val url = requireNotNull(parseNetworkAddress(text)) { "请输入完整的 HTTP 或 HTTPS 地址" }
    require(SourceAddresses.domain(url.host) && !SourceAddresses.localName(url.host)) { "仅支持公网域名" }
    return url.originKey()
}

private fun conflicts(id: String, sources: Collection<String>, records: List<PluginRecord>): Map<String, PluginRecord> =
    sources.mapNotNull { source -> records.singleOrNull { it.id != id && it.owns(source) }?.let { source to it } }.toMap()

private fun conflictText(owners: Map<String, PluginRecord>) =
    owners.entries.joinToString("\n") { (source, owner) -> "$source 当前由 ${owner.id} 提供" }

/** Stable across the subscription list, removal prompt and installer. Never use this
 * shortened display identifier to authorize a change or choose a package. */
internal fun packageSourceLabel(address: String, subscription: Boolean = true): String {
    val site = parseNetworkAddress(address)?.originKey()
    val kind = when {
        subscription && site == null -> "本地订阅"
        subscription -> "订阅"
        site == null -> "本地文件"
        else -> "直链"
    }
    val ref = Hashing.sha256Hex((if (subscription) "index:" else "package:") + address).take(12)
    return "$kind  #$ref" + (site?.let { "  ·  $it" } ?: "")
}

// Prevent simple lookups of low-entropy account IDs from the short visible identifier.
private val accountSalt = pluginNonce()
internal fun serviceAccountRef(id: String) = "#" + Hashing.sha256Hex(accountSalt + id).take(10)

internal fun packageReviewInfo(
    manifest: PluginManifest, signature: String?, previous: PluginRecord?, records: List<PluginRecord>,
    installing: Boolean, incoming: IncomingPackage? = null, staged: StagedPlugin? = incoming?.staged,
): PackageReviewInfo {
    val previousOrigin = previous?.let { packageSourceLabel(it.indexUrl ?: it.origin, it.indexUrl != null) }
    val origin = staged?.let { packageSourceLabel(it.indexUrl ?: it.origin, it.indexUrl != null) }
        ?: previousOrigin ?: "本地文件"
    // Match the source comparison in StagedPlugin.samePublisherAs. A subscription may
    // use different package URLs for each release. A direct import has no such index.
    val changedOrigin = previous != null && staged != null &&
        (previous.indexUrl != staged.indexUrl || (staged.indexUrl == null && previous.origin != staged.origin))
    val conflict = if (installing) conflictText(conflicts(manifest.id, manifest.sources.map { it.id }, records)) else ""
    val prior = previous?.grants?.retained(manifest, previous.manifest)?.let { retained ->
        // A new package must never inherit blanket HTTP consent, even from the same publisher.
        if (installing && (staged?.digest != previous.digest || changedOrigin) && retained.httpMode == HttpMode.Public)
            retained.copy(httpMode = HttpMode.Ask)
        else retained
    }
    val enabled = if (incoming != null)
        incoming.approved && incoming.modes.values.any { it != SourceMode.Disabled } else previous?.enabled ?: true
    return PackageReviewInfo(
        manifest, signature, installing, priorVersion = previous?.manifest?.version,
        syncModes = incoming?.modes?.toMap(), digest = staged?.digest ?: previous?.digest,
        previousOrigin = previousOrigin, origin = origin, changedOrigin = changedOrigin,
        conflict = conflict, prior = prior, enabled = enabled,
    )
}

private fun reviewBatch(staged: List<StagedPlugin>, records: List<PluginRecord>): Map<StagedPlugin, PackageDecision> {
    val pages = staged.map { item ->
        packageReviewInfo(item.manifest, item.signedBy, records.singleOrNull { it.id == item.manifest.id },
            records, true, staged = item)
    }
    val decisions = PackageReview(pages).await()
    return staged.filter { it.manifest.id in decisions }.associateWith { decisions.getValue(it.manifest.id) }
}

// Only host-generated reasons may appear in the summary. In particular, never show a URL,
// a script exception or a server response containing a private subscription token.
internal fun installationProblem(error: Throwable): String {
    when (error) {
        is LxInstallFailure -> return error.issue.description
        is LxRequestTimeout -> return "LX 音源初始化超时，请检查网络或稍后重试"
        is LxDisconnected -> return "LX 音源进程已断开，请重试或检查脚本是否兼容"
        is LxServiceLimit -> return "音源服务限制了请求（HTTP 429），请稍后重试"
        is LxServiceCoolingDown -> return if (error.status == 429) "音源服务仍在限流，请稍后重试"
            else "音源服务暂时不可用，已暂停请求，请稍后重试"
        is LxServiceUnavailable -> return "音源服务暂时不可用（HTTP ${error.status}），请稍后重试"
        is java.nio.file.NoSuchFileException, is java.io.FileNotFoundException -> return "找不到所选文件，请检查是否已移动或删除，然后重新选择"
        is java.nio.file.AccessDeniedException, is SecurityException -> return "无法访问文件，请检查文件权限"
        is java.nio.file.FileSystemException -> return "文件无法读写，请检查文件是否已下载到本机、被占用或磁盘空间不足"
        is java.nio.charset.CharacterCodingException -> return "文件编码无效，请使用 UTF-8 编码的音源或订阅文件"
    }
    if (error is PackageReadFailure) return when (error.code) {
        "http" -> error.status?.let { "下载失败（HTTP $it），请检查链接或稍后重试" } ?: "下载重定向过多，请使用直链"
        "package-kind" -> "下载内容不是插件包或订阅，请使用原始文件直链，勿使用网页地址"
        "package-index" -> "无法解析插件源，请选择 Coda 的 index.json"
        "package-size" -> "文件超过大小限制，请核对下载内容"
        "package-length", "package-body" -> "文件为空或读取中断，请重新下载"
        "package-hash" -> "SHA-256 校验失败，请刷新订阅或重新导入最新的 index.json"
        "package-identity" -> "包内插件 ID 或版本与目录不符，请更新订阅"
        "package-archive" -> "插件包损坏或格式不受支持，请重新获取 .codaplugin 文件"
        else -> "无法读取插件包，请检查文件或下载地址"
    }
    if (error is PluginFailure) return pluginProblem(error)
    val reason = error.message.orEmpty()
    return when {
        reason == "插件存储需要 Windows DPAPI" -> "当前环境无法使用 Windows 安全存储，未保存插件"
        reason in setOf("已安装相同内容的插件", "已达到插件数量上限", "插件未注册全部启用的来源",
            "插件或账号已变更，请重试",
            "插件在确认后发生变化，请重新导入", "插件作者签名与已安装版本不符") -> reason
        "签名" in reason || "摘要" in reason -> "签名或内容摘要校验未通过，请核对发布者和下载来源"
        error is javax.net.ssl.SSLException -> "HTTPS 安全连接失败，请检查系统时间、证书和网络"
        error is java.io.InterruptedIOException -> "下载超时或中断，请重试或从文件安装 .codaplugin"
        error is java.net.UnknownHostException -> "无法解析到公网地址，请检查 DNS 或从文件安装 .codaplugin"
        error is java.net.SocketException ->
            "无法连接下载站点，请检查网络或从文件安装 .codaplugin"
        reason.startsWith("插件宿主版本不兼容") -> "插件所需的 Coda 宿主版本与当前版本不兼容"
        reason == "这是插件包，请直接导入" || reason == "这是 LX 音源，请直接导入" -> reason
        reason == "音源数据超过大小限制" -> "LX 音源脚本不能超过 4 MB"
        reason == "音源网络地址无效" || reason == "音源脚本只支持公网 HTTPS 地址" -> "请输入完整的公网 HTTPS 直链，本地文件请用「从文件导入」"
        else -> "未能读取、校验或启动插件，请检查包格式和版本兼容性"
    }
}

private fun review(page: PackageReviewInfo, guide: AccessIssue? = null) =
    PackageReview(listOf(page),guide).await().getValue(page.manifest.id)

internal fun PluginIndex.offers() = entries.map { Offer(it.id, it.name, it.version, if (it.compatible) it.description.orEmpty() else "宿主版本不兼容") }

internal class Management(
    private val gate: Gateway,
    private val approve: ((PluginManifest, String?, PluginGrants?) -> PluginGrants)? = null,
) : Extensions {
    private val host get() = gate.host
    private val packages get() = host.packages
    private val lock = Mutex()
    private fun installed(id: String) = host.list().single { it.id == id }

    private suspend fun <T> transaction(action: String? = null, catalogOnlyIfUnchanged: Boolean = false, block: PluginTrace.() -> T): T = lock.withLock {
        val old = host.list()
        val lx = gate.lx.revisions()
        try {
            val trace = PluginTrace(gate.log)
            runInterruptible(Dispatchers.IO) {
                if (action == null) trace.block()
                else gate.log.measure("plugins.$action", trace.operationId) { trace.block() }
            }
        } finally {
            val current = host.list()
            val changed = (old + current).filter { record -> record !in old || record !in current }
                .flatMap { it.modes.keys }.toSet()
            val nextLx = gate.lx.revisions()
            (lx.keys + nextLx.keys).forEach { id ->
                if (lx[id] != nextLx[id]) gate.invalidated(id)
            }
            withContext(NonCancellable) {
                if (catalogOnlyIfUnchanged && lx == nextLx && old == current) gate.refreshIndexes()
                else gate.changed(changed)
            }
        }
    }

    private fun PluginTrace.confirm(items: List<StagedPlugin>, positions: Map<StagedPlugin,Int>, errors: MutableList<String>): List<String> {
        // Never choose a publisher or version on the user's behalf. A conflict
        // between two offers must not discard unrelated, valid packages.
        val unique = items.groupBy { it.manifest.id }.mapNotNull { (id, group) ->
            group.singleOrNull() ?: run {
                val rows = group.mapNotNull { positions[it] }.joinToString("、")
                errors += "$id · 第 ${rows} 项重复，请单独导入一个版本"
                null
            }
        }
        if (unique.isEmpty()) return emptyList()
        val records = host.list()
        val decisions = step(PluginStep.Review) {
            if (approve == null) reviewBatch(unique, records) else unique.associateWith { item ->
                PackageDecision(approve.invoke(item.manifest, item.signedBy, records.find { it.id == item.manifest.id }?.grants), true)
            }
        }
        val installed = mutableListOf<String>()
        synchronized(host) {
            val current = host.list()
            check(records.size == current.size && records.indices.all { records[it] === current[it] }) { "插件或账号已变更，请重试" }
            for ((item, decision) in decisions) {
                checkActive()
                try {
                    step(PluginStep.Activate, positions[item], pluginId = item.manifest.id) {
                        host.install(item, decision.grants, decision.enabled)
                    }
                    installed += item.manifest.id + if (decision.enabled) " · 已启用" else " · 未启用"
                } catch (e: Exception) {
                    if (e.pluginCancelled() || items.size == 1) throw e
                    errors += "${item.manifest.id} · " + installationProblem(e)
                }
            }
        }
        return installed
    }

    private class PendingScript(val label: String, val position: Int, val script: PreparedLx)

    private fun PluginTrace.confirmScripts(
        items: List<PendingScript>, completed: MutableList<String>, errors: MutableList<String>, single: Boolean = false,
    ) {
        if (items.isEmpty()) return
        val decisions = if (items.size == 1 || approve != null) null else step(PluginStep.Review) {
            LxBatchReview(items.map { it.script.page }).await().also { choices ->
                require(choices.isNotEmpty() && choices.keys.all { it in items.indices })
            }
        }
        for ((index, item) in items.withIndex()) {
            checkActive()
            val choice = decisions?.get(index)
            if (decisions != null && choice == null) continue
            val page = item.script.page
            try {
                val mode = step(PluginStep.Script, item.position) {
                    if (choice == null) gate.lx.reviewOne(item.script) else item.script.commit(choice)
                }
                val status = when {
                    mode == LxAccessMode.Offline -> "已保存，未授权联网"
                    page.editing -> "已保存权限"
                    !page.enabled -> "已导入，未启用"
                    else -> "已导入并启用"
                }
                completed += "${item.label} · LX 音源$status"
            } catch (failure: Exception) {
                if (failure.pluginCancelled() || single) throw failure
                errors += "${item.label} · " + installationProblem(failure)
            }
        }
    }

    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw CancellationException("已取消插件操作")
    }

    // Only manual links in this call may share a one-time approval. Downloads
    // still check each redirect against the original link's own origin.
    private fun PluginTrace.reviewHttpLinks(links: List<String>): Set<String> {
        if (approve != null || links.size !in 2..PLUGIN_BATCH_LIMIT) return emptySet()
        val origins = links.mapNotNull { link ->
            if (!link.startsWith("http://", ignoreCase = true)) return@mapNotNull null
            runCatching { lxOrigin(manualImportUrl(link)) }.getOrNull()
        }
        if (origins.size < 2) return emptySet()
        step(PluginStep.Review) { HttpImportReview(origins).await() }
        return origins.toSet()
    }

    private fun PluginTrace.inspectLink(url: String, position: Int, reviewed: Set<String>): PluginImport {
        if (approve != null) return packages.inspectUrl(url, transfer(position))
        return packages.inspectManualUrl(url, transfer(position)) { origin ->
            if (origin !in reviewed) step(PluginStep.Review, position) { HttpImportReview(listOf(origin)).await() }
        }
    }

    private fun PluginTrace.inspect(pathOrUrl: String, position: Int, reviewed: Set<String>): PluginImport {
        val file = File(pathOrUrl)
        // Pickers return absolute paths. Open them directly even if a preliminary
        // attribute lookup fails (e.g. a cloud placeholder or a moved file).
        return if (file.isAbsolute || file.isFile) step(PluginStep.File, position) {
            Files.newInputStream(file.toPath()).use { packages.inspect(it, file.name) }
        } else step(PluginStep.Url, position) { inspectLink(pathOrUrl, position, reviewed) }
    }

    private fun PluginTrace.choose(index: PluginIndex, position: Int, limit: Int): List<PluginIndexEntry> {
        if (approve != null) return emptyList() // non-interactive import only saves the index
        val records = host.list()
        val selected = step(PluginStep.IndexReview, position) {
            PluginIndexReview(index.name,packageSourceLabel(index.url),index.offers(),
                records.associate { it.id to it.manifest.version },
                records.filter { it.indexUrl == index.url }.mapTo(hashSetOf()) { it.id },limit).await()
        }
        require(selected.size <= limit && selected.distinct().size == selected.size)
        val entries = index.entries.associateBy { it.id }
        return selected.map { id -> entries.getValue(id).also { require(it.compatible) } }
    }

    /** Each archive has its own transaction and rollback. A failed fetch cannot authorize
     * a different offer. Always release uncommitted staging directories on cancellation. */
    private fun PluginTrace.batch(input: List<Pair<String, (Int) -> PluginImport?>>, updating: Boolean = false): Boolean {
        require(input.size in 1..PLUGIN_BATCH_LIMIT) { "每批可处理 1 至 ${PLUGIN_BATCH_LIMIT} 个插件" }
        val items = mutableListOf<StagedPlugin>()
        val scripts = mutableListOf<PendingScript>()
        val positions = mutableMapOf<StagedPlugin, Int>()
        val errors = mutableListOf<String>()
        val completed = mutableListOf<String>()
        var reported = false
        var savedIndex = false
        var remaining = PLUGIN_BATCH_LIMIT - input.size
        var ordinal = input.size
        try {
            for ((i, pair) in input.withIndex()) {
                val (label, fetch) = pair
                val position = i + 1
                checkActive()
                try {
                    when (val imported = fetch(position)) {
                        is PluginImport.Bundle -> {
                            items += imported.staged
                            positions[imported.staged] = position
                        }
                        is PluginImport.Subscription -> {
                            val selected = choose(imported.index, position, remaining + 1)
                            checkActive()
                            step(PluginStep.SaveIndex, position) { packages.subscribe(imported.index) }
                            savedIndex = true
                            completed += "$label · 已保存订阅（${imported.index.entries.size} 个插件）"
                            remaining -= (selected.size - 1).coerceAtLeast(0)
                            for ((offset,entry) in selected.withIndex()) {
                                checkActive()
                                val number = if (offset == 0) position else ++ordinal
                                try {
                                    val staged = step(PluginStep.Download, number) { packages.stage(entry, transfer(number)) }
                                    items += staged
                                    positions[staged] = number
                                } catch (e: Exception) {
                                    if (e.pluginCancelled()) throw e
                                    errors += "${entry.id} · " + installationProblem(e)
                                }
                            }
                        }
                        is PluginImport.Lx -> {
                            val script = step(PluginStep.Script, position) {
                                if (scripts.size == CustomSourceScript.MAX_SAVED) throw LxInstallFailure(LxIssue.Full)
                                gate.lx.prepareImport(imported.script,imported.origin,imported.enabled)
                            }
                            if (scripts.any { it.script.id == script.id }) throw LxInstallFailure(LxIssue.Duplicate)
                            scripts += PendingScript(label, position, script)
                        }
                        null -> Unit
                    }
                } catch (e: Exception) {
                    if (e.pluginCancelled() || input.size == 1) throw e
                    errors += "$label · " + installationProblem(e)
                }
            }
            if (updating && items.isEmpty() && errors.isEmpty()) return false
            confirmScripts(scripts, completed, errors, single = input.size == 1)
            completed += confirm(items, positions, errors)
            if (errors.isNotEmpty() && completed.isNotEmpty())
                gate.log?.record("plugins.batch.partial", operation = operationId, count = errors.size)
            if (approve == null && (savedIndex || errors.isNotEmpty() || completed.size > 1)) {
                reported = true
                InstallSummary(completed,errors).await()
            }
            if (errors.isNotEmpty() && completed.isEmpty()) error(errors.joinToString("\n"))
            return completed.isNotEmpty()
        } catch (e: Exception) {
            if (!reported && approve == null && pluginInteractions.mounted && !e.pluginCancelled()) {
                InstallSummary(completed, errors + installationProblem(e)).await()
            }
            throw e
        } finally { items.forEach { packages.discard(it) } }
    }

    suspend fun receivePackage(id: String, value: org.json.JSONObject, envelope: org.json.JSONObject) = transaction("sync") {
        val before = host.list()
        val incoming = host.preparePackage(id, value, envelope)
        try {
            val staged = incoming.staged
            val old = before.singleOrNull { it.id == id }
            val decision = if (approve != null) PackageDecision(approve.invoke(staged.manifest, staged.signedBy, old?.grants),
                incoming.approved && incoming.modes.values.any { it != SourceMode.Disabled }) else review(
                packageReviewInfo(staged.manifest, staged.signedBy, old, before, true, incoming))
            synchronized(host) {
                val current = host.list()
                check(before.size == current.size && before.indices.all { before[it] === current[it] }) { "插件或账号已变更，请重试" }
                host.applyPackage(incoming, decision.grants, decision.enabled)
            }
        } finally { packages.discard(incoming.staged) }
    }

    override suspend fun install(pathOrUrl: String) = installBatch(listOf(pathOrUrl))
    override suspend fun installBatch(paths: List<String>): Unit = transaction(catalogOnlyIfUnchanged = true) {
        val unique = paths.distinct()
        val reviewed = reviewHttpLinks(unique)
        batch(unique.mapIndexed { i, path -> "第 ${i + 1} 项" to { position: Int -> inspect(path, position, reviewed) } })
    }

    override suspend fun importLxClipboard(text: String): Unit = transaction(catalogOnlyIfUnchanged = true) {
        val rows = step(PluginStep.Clipboard) { parseLxClipboard(text, manual = approve == null) }
            .distinctBy { if (it is LxClipboardItem.Link) it.url else it }
        val reviewed = reviewHttpLinks(rows.filterIsInstance<LxClipboardItem.Link>().map { it.url })
        batch(rows.mapIndexed { i, row ->
            "第 ${i+1} 项" to { position: Int ->
                when (row) {
                    is LxClipboardItem.Script -> PluginImport.Lx(row.text, row.origin, row.enabled)
                    is LxClipboardItem.Link -> step(PluginStep.Url, position) {
                        inspectLink(row.url, position, reviewed)
                    }
                }
            }
        })
    }

    override suspend fun offers(url: String): List<Offer> = transaction(catalogOnlyIfUnchanged = true) {
        step(PluginStep.Subscription) { readSubscription(url) }
    }

    private fun PluginTrace.readSubscription(url: String): List<Offer> {
        val index = packages.indexes().singleOrNull { it.url == url }?.let {
            if (it.url.startsWith("local:")) it else packages.refresh(url, transfer())
        } ?: when (val data = packages.inspectUrl(url, transfer())) {
            is PluginImport.Subscription -> data.index.also { step(PluginStep.SaveIndex) { packages.subscribe(it) } }
            is PluginImport.Bundle -> { packages.discard(data.staged); error("这是插件包，请直接导入") }
            is PluginImport.Lx -> error("这是 LX 音源，请直接导入")
        }
        return index.offers()
    }

    override suspend fun unsubscribe(url: String) = transaction("unsubscribe", catalogOnlyIfUnchanged = true) { packages.remove(url) }
    override suspend fun installOffer(url: String, id: String) = installOffers(url, listOf(id))
    override suspend fun installOffers(url: String, ids: List<String>): Unit = transaction(catalogOnlyIfUnchanged = true) {
        val entries = packages.indexes().single { it.url == url }.entries.associateBy { it.id }
        batch(ids.distinct().map { id -> id to { position: Int ->
            step(PluginStep.Download, position) { PluginImport.Bundle(packages.stage(entries.getValue(id), transfer(position))) }
        } })
    }

    private fun PluginTrace.updates(records: List<PluginRecord>): Boolean {
        require(records.isNotEmpty()) { "没有可检查更新的插件" }
        val catalog = packages.indexes()
        val refreshed = mutableMapOf<String, PluginIndex>()
        return batch(records.map { previous ->
            previous.id to { position: Int ->
                // Stay with the package's own subscription. A local bundle can also discover
                // updates through subscribed catalogs which already list that exact ID.
                val own = catalog.singleOrNull { it.url == previous.indexUrl }
                val candidates = if (own != null) listOf(own) else catalog.filter { index ->
                    index.entries.any { it.id == previous.id }
                }
                var newest: PluginIndexEntry? = null
                for (index in candidates) {
                    val current = refreshed.getOrPut(index.url) {
                        if (index.url.startsWith("local:")) index else step(PluginStep.Subscription, position) { packages.refresh(index.url, transfer(position)) }
                    }
                    val offer = current.entries.singleOrNull { it.id == previous.id } ?: continue
                    if (offer.compatible && isNewerPluginVersion(offer.version, newest?.version ?: previous.manifest.version))
                        newest = offer
                }
                val next = newest ?: step(PluginStep.Update, position) { packages.checkManifest(previous, transfer(position)) }
                next?.let { step(PluginStep.Download, position) { PluginImport.Bundle(packages.stage(it, transfer(position))) } }
            }
        }, updating = true)
    }

    private suspend fun checkUpdates(check: PluginTrace.() -> Boolean) = transaction(catalogOnlyIfUnchanged = true) {
        val changed = check()
        if (!changed) gate.log?.record("plugins.update.current", operation = operationId)
        changed
    }

    override suspend fun update(id: String) = checkUpdates {
        if (gate.lx.owns(id)) step(PluginStep.Update) { gate.lx.update(id) { packages.refreshLx(it, transfer()) } }
        else updates(listOf(installed(id)))
    }
    override suspend fun updateAll() = checkUpdates {
        val catalog = packages.indexes().flatMap { it.entries }.mapTo(hashSetOf()) { it.id }
        updates(host.list().filter { it.manifest.updateURL != null || it.indexUrl != null || it.id in catalog })
    }

    private fun ownership(id: String, sources: Collection<String>, action: () -> Unit) {
        val records = host.list()
        val owners = conflicts(id, sources, records)
        if (owners.isNotEmpty()) TakeoverReview(conflictText(owners)).await()
        synchronized(host) {
            val current = host.list()
            check(records.size == current.size && records.indices.all { records[it] === current[it] }) { "插件已变更，请重试" }
            action()
        }
    }

    override suspend fun mode(id: String, source: String, mode: String) = transaction("mode") {
        val chosen = SourceMode.valueOf(mode)
        // Editing one source of a globally disabled plugin must not revive other
        // dormant modes or take over their current owners without confirmation.
        ownership(id, if (chosen != SourceMode.Disabled) listOf(source) else emptyList()) { host.mode(id, source, chosen) }
    }

    override suspend fun enable(id: String, enabled: Boolean) = transaction("enable") {
        if (gate.lx.owns(id)) gate.lx.enable(id, enabled)
        else ownership(id, if (enabled) installed(id).modes.keys else emptySet()) { host.enable(id, enabled) }
    }

    override suspend fun restart(id: String) = transaction("restart") {
        if (gate.lx.owns(id)) gate.lx.enable(id, true) else host.restart(id)
    }

    override suspend fun uninstall(id: String) = transaction("uninstall") { if (gate.lx.owns(id)) gate.lx.remove(id) else host.remove(id) }
    override suspend fun rollback(id: String) = transaction("rollback") {
        ownership(id, requireNotNull(installed(id).previous).modes.keys) { host.rollback(id) }
    }
    override suspend fun revoke(id: String) = transaction("revoke") { if (gate.lx.owns(id)) gate.lx.revoke(id) else host.revoke(id) }
    override fun pluginLog(id: String) = host.pluginLog(id)
    override fun clearPluginLog(id: String) = host.clearPluginLog(id)
    override suspend fun clearData(id: String) = transaction("clear-data") { host.clearData(id) }

    override suspend fun permissions(id: String, guide: AccessIssue?) = transaction("permissions") {
        if (gate.lx.owns(id)) gate.lx.review(id) else {
            val existing = installed(id)
            val grants = approve?.invoke(existing.manifest, existing.signedBy, existing.grants) ?: review(
                packageReviewInfo(existing.manifest, existing.signedBy, existing, host.list(), false),
                guide.takeIf { existing.approved }).grants
            synchronized(host) {
                check(installed(id) === existing) { "插件已变更，请重试" }
                host.grants(id, grants)
            }
        }
    }

    override suspend fun permissionsBatch(ids: List<String>) = transaction("permissions") {
        require(ids.size >= 2 && ids.distinct().size == ids.size)
        val completed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        if (ids.all(gate.lx::owns)) {
            val scripts = ids.mapIndexed { i, id -> PendingScript("第 ${i + 1} 项", i + 1, gate.lx.prepareEdit(id)) }
            confirmScripts(scripts, completed, errors)
        } else {
            val snapshot = host.list()
            val records = ids.map { id -> snapshot.single { it.id == id } }
            val pages = records.map { packageReviewInfo(it.manifest, it.signedBy, it, snapshot, false) }
            val decisions = PackageReview(pages).await()
            require(decisions.isNotEmpty() && ids.containsAll(decisions.keys))
            synchronized(host) {
                val chosen = records.filter { it.id in decisions }
                check(chosen.all { installed(it.id) === it }) { "插件或账号已变更，请重试" }
                for (record in chosen) {
                    checkActive()
                    val grants = decisions.getValue(record.id).grants
                    try {
                        grants.validate(record.manifest)
                        if (!record.approved || record.grants != grants) host.grants(record.id, grants)
                        completed += "${record.id} · 已保存权限"
                    } catch (failure: Exception) {
                        if (failure.pluginCancelled()) throw failure
                        errors += "${record.id} · " + installationProblem(failure)
                    }
                }
            }
        }
        if (errors.isNotEmpty()) InstallSummary(completed, errors).await()
        completed.size
    }

    override suspend fun service(id: String, key: String, endpoint: String, token: String) = transaction("service") {
        val record = installed(id)
        val spec = record.manifest.services.single { it.id == key }
        val old = record.reviewedBinding(spec)
        if (endpoint.isBlank()) {
            synchronized(host) {
                check(installed(id) === record) { "插件已变更，请重试" }
                gate.log.measure("plugins.service.remove", operationId, pluginId = record.id) {
                    host.removeService(id, spec)
                }
            }
        } else {
            val address = requireNotNull(signerEndpoint(endpoint)) { "请填写完整的公网 HTTPS 服务地址" }.toString()
            val same = old?.takeIf { it.endpoint == address }
            val active = record.active(spec.source)
            val accounts = (same?.accounts.orEmpty() + setOfNotNull(active)).associateWith { account ->
                record.login(spec.source, account)?.name?.takeUnless { it.isBlank() || it == account } ?: "账号"
            }
            val review = ServiceReview(spec.id,spec.description,address,same?.anonymous == true,
                accounts,same?.accounts.orEmpty(),active,token.isNotBlank(),same?.token != null,
                bundled = spec.canUseBundledToken(address),
                challenges = same?.challenges?.state?.value.orEmpty(),
                canGrant = record.owns(spec.source) && record.allowsService(
                    same ?: ServiceBinding(spec,record.digest,address,null)))
            val decision = gate.log.measure("plugins.service.review", operationId, pluginId = record.id) {
                review.await()
            }
            val next = when {
                decision.clear -> ""
                token.isNotBlank() -> token
                else -> decision.replacement?.value
            }
            synchronized(host) {
                check(installed(id) === record) { "插件或账号已改变" }
                gate.log.measure("plugins.service.save", operationId, pluginId = record.id) {
                    host.service(id, spec, address, next, decision.anonymous, decision.accounts)
                }
            }
        }
    }
}

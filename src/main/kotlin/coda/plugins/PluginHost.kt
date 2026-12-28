// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.originKey
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

internal data class PluginPriority(val current: String? = null, val upcoming: String? = null) {
    fun rank(source: String) = when (source) {
        upcoming -> 2
        current -> 1
        else -> 0
    }
}

// Give the two most recently used sources more time than an idle fan-out
// of search or matching providers. Never renew a lease just by sampling it.
internal class PluginSweep(val before: Long, val priority: PluginPriority, val coldBefore: Long = before) {
    fun cutoff(source: String, recency: Int) = when (priority.rank(source)) {
        2 -> before - 15_000_000_000L
        1 -> before - 10_000_000_000L
        else -> if (recency < 2) before else coldBefore
    }
}

/** All operations except list/close are blocking. The registry is replaced atomically only after
 * authenticating and activating a candidate. Untrusted work never receives the registry or paths. */
internal class PluginHost(
    directory: File,
    cipher: PluginCipher = PluginCipher(),
    private val toast: (String) -> Unit = {},
) : AutoCloseable {
    private val persistence = PluginPersistence(directory, cipher)
    val packages = PluginPackages(directory, cipher = cipher)
    private val pool = WorkerPool()
    @Volatile var priority: () -> PluginPriority = { PluginPriority() }
    private val health = PluginHealth()
    fun attachDiagnostics(log: coda.Diagnostics) { health.diagnostics = log }
    fun paused(id: String) = health.paused(id)
    fun pluginLog(id: String) = health.entries(id)
    fun clearPluginLog(id: String) = health.clear(id)

    private data class Key(val source: String, val account: String, val login: Boolean, val verification: String? = null)
    private val sessions = LinkedHashMap<Key, Session>(16, 0.75f, true)
    @Volatile private var records = persistence.load(packages::verify)
    @Volatile private var closed = false
    private val asking = ReentrantLock(true)
    @Volatile private var pendingHttp: Pair<PluginRecord, AddressReview>? = null
    val changes = kotlinx.coroutines.flow.MutableStateFlow(0L)

    init {
        packages.recover(records.mapTo(mutableSetOf()) { it.id })
        persistence.prune(records)
        records.forEach(::prune)
    }

    fun list() = records.toList()

    private fun prune(record: PluginRecord) =
        packages.prune(record.id, setOfNotNull(record.digest, record.previous?.digest))

    private fun owner(source: String): PluginRecord {
        check(!closed)
        return records.singleOrNull { it.owns(source) } ?: denyPlugin("该来源未启用")
    }

    fun checkUrl(source: String, url: String, media: Boolean = true) {
        val record = owner(source)
        requireRunning(record)
        if (media && "playback" in record.grants.deniedFeatures) denyPlugin("未授予播放权限")
        val playback = media && record.manifest.sources.any { it.id == source && "playback.audio@1" in it.requires }
        val target = PluginNetworkPolicy.url(url, record::allowsHost, record.grants.hosts, record.grants, media,
            dynamicHttp = playback, reviewHttp = { reviewHttp(record, source, it, media = true) })
        if (record.manifest.services.any { it.reserves(target) }) denyPlugin("服务地址不能用于媒体请求")
    }

    private fun reviewHttp(expected: PluginRecord, source: String, target: HttpUrl, media: Boolean): PluginGrants {
        fun current(): PluginRecord {
            val active = owner(source)
            if (active.installation != expected.installation || active.revision != expected.revision ||
                active.digest != expected.digest || active.id != expected.id || Thread.currentThread().isInterrupted ||
                !CodaHostJob.stillAwaited()) throw PluginFailure("cancelled", "插件或请求已变更")
            requireRunning(active)
            return active
        }
        if (expected.manifest.services.any { it.reserves(target) } || !pluginInteractions.mounted)
            denyPlugin("插件无权访问此地址")
        // Never wait for UI during validation of an uncommitted installation.
        current()
        asking.lockInterruptibly()
        try {
            val before = current()
            val grants = before.grants
            if (PluginNetworkPolicy.httpDecision(target, grants, media) != null) return grants
            val origin = target.originKey()
            val request = AddressReview(before.manifest.name, origin,
                if (media) AddressUse.PluginAudio else AddressUse.PluginRequest)
            pendingHttp = before to request
            if (current() !== before) throw PluginFailure("cancelled", "插件已变更")
            val choice = request.await()
            synchronized(this) {
                if (current() !== before) throw PluginFailure("cancelled", "插件已变更")
                val next = grants.decideHttp(origin, media, choice)
                next.validate(before.manifest)
                val updated = before.copy(grants = next, previous = before.previous?.forRollback(before.manifest, next))
                val snapshot = records.map { if (it === before) updated else it }
                // Only a previously undecided address changed. Keep the active invocation and
                // playback binding alive. Manual edits still retire sessions through commit().
                persistence.commit(snapshot)
                records = snapshot
                sessions.values.forEach { it.access.applyHttp(before, updated) }
                changes.value++
                return next
            }
        } finally {
            pendingHttp = null
            asking.unlock()
        }
    }

    private fun requireRunning(record: PluginRecord) {
        if (paused(record.id)) throw PluginFailure("paused", "插件运行故障过多，请重新启动")
    }

    private fun terminal(record: PluginRecord, code: String) {
        if (records.none { it === record } || !health.terminal(record.id, code)) return
        changes.value++
        // Never wait for the registry monitor from the IPC reader.
        scriptThread(Runnable {
            synchronized(this) {
                if (paused(record.id)) sessions.entries.removeIf { (_, session) ->
                    if (session.record.id != record.id) false else { session.close(); true }
                }
            }
        }, "plugin-pause").start()
    }

    private fun commit(next: List<PluginRecord>) {
        check(!closed)
        persistence.commit(next)
        records = next
        pendingHttp?.let { (record, request) -> if (next.none { it === record }) request.dismiss() }
        sessions.entries.removeIf { (_, value) ->
            val stale = next.none { it === value.record }
            if (stale) value.close()
            stale
        }
        changes.value++
        runCatching { persistence.prune(next) }
    }

    @Synchronized fun install(staged: StagedPlugin, grants: PluginGrants, enabled: Boolean = true,
                              reviewedModes: Map<String,SourceMode>? = null) {
        val manifest = staged.manifest
        grants.validate(manifest)
        val old = records.firstOrNull { it.id == manifest.id }
        require(old?.digest != staged.digest) { "已安装相同内容的插件" }
        require(records.size < 64 || old != null) { "已达到插件数量上限" }
        packages.promote(staged, old?.signedBy)
        // Only a publisher key already pinned by this installation carries account authority
        // across an update. An unsigned update receives fresh storage and no service tokens.
        val prior = old?.takeIf { it.signedBy != null && it.signedBy == staged.signedBy }
        val modes = manifest.sourceModes(reviewedModes ?: old?.modes, enabled)
        val candidate = PluginRecord(manifest, staged.digest, staged.signedBy, staged.origin, staged.indexUrl,
            true, enabled, modes, grants, prior?.servicesFor(staged).orEmpty(),
            installation = prior?.installation ?: pluginNonce(), revision = (old?.revision ?: 0) + 1,
            logins = prior?.logins.orEmpty().filter { it.source in modes },
            selected = emptyMap(),
            previous = old?.forRollback(manifest, grants)).restrictServiceGrants()
        try {
            val prepared = if (!enabled) candidate else {
                validatedRegistration(candidate)
            }
            commit(selectOwners(records, prepared))
            health.reset(candidate.id)
            health.event(candidate.id, if (enabled) "安装完成，已验证脚本注册" else "安装完成，尚未执行脚本")
            runCatching { prune(candidate) }
        } catch (failure: Throwable) {
            runCatching { packages.prune(manifest.id, setOfNotNull(old?.digest, old?.previous?.digest)) }
            runCatching { persistence.prune(records) }
            throw failure
        }
    }

    private fun validatedRegistration(candidate: PluginRecord): PluginRecord {
        val claimed = candidate.modes.keys.filter(candidate::owns)
        val key = Key(claimed.first(), "", false)
        val registration = Session(candidate, key).use { session ->
            val result = session.start()
            require(claimed.all(result::has)) { "插件未注册全部启用的来源" }
            for (source in claimed) session.remember(source)
            result
        }
        return candidate.copy(registration = registration.toString())
    }

    @Synchronized fun applyPackage(incoming: IncomingPackage, grants: PluginGrants, enabled: Boolean) {
        val staged = incoming.staged
        val id = staged.manifest.id
        val previous = records.singleOrNull { it.id == id }
        require(previous == null || !isNewerPluginVersion(previous.manifest.version, staged.manifest.version))
        if (previous?.digest != staged.digest) {
            install(staged, grants, enabled, incoming.modes)
        } else {
            require(staged.signedBy == previous.signedBy)
            packages.verify(id, previous.digest, previous.signedBy)
            edit(id) {
                copy(modes = manifest.sourceModes(incoming.modes, enabled), enabled = enabled, grants = grants,
                    approved = true, previous = this.previous?.forRollback(manifest, grants))
            }
        }
    }

    @Synchronized private fun edit(id: String, change: PluginRecord.() -> PluginRecord) {
        val before = records.single { it.id == id }
        val after = before.change().copy(revision = before.revision + 1).restrictServiceGrants()
        after.grants.validate(after.manifest)
        // Do not deactivate another plugin until the candidate proves it actually registers
        // the requested sources (including delayed activation after a disabled install).
        val takeover = after.modes.keys.any { source -> after.owns(source) && records.any { it.id != id && it.owns(source) } }
        val checked = if (takeover) validatedRegistration(after) else after
        commit(selectOwners(records, checked))
    }

    /** Rollback must not restore a revoked permission or grant the older package new ones. */
    private fun PluginRecord.forRollback(newer: PluginManifest, reviewed: PluginGrants): PluginRecord {
        val allowed = reviewed.retained(manifest, newer)
        val permissions = grants.permissions.intersect(allowed.permissions)
        val common = grants.addresses.filter { (name, value) -> allowed.addresses[name] == value }
        val rules = (if ("net" in permissions) common else emptyMap()) +
            grants.addresses.refusals() + allowed.addresses.refusals()
        val safe = PluginGrants(permissions, grants.hosts.intersect(allowed.hosts), rules,
            grants.deniedFeatures + allowed.deniedFeatures, grants.loginPage && allowed.loginPage,
            grants.dynamicMedia && allowed.dynamicMedia)
        safe.validate(manifest)
        return copy(previous = null, services = emptyMap(), grants = safe)
    }

    fun grants(id: String, grants: PluginGrants) = edit(id) {
        copy(grants = grants, approved = true, previous = previous?.forRollback(manifest, grants))
    }

    @Synchronized fun restart(id: String) {
        edit(id) {
            require(enabled && approved) { "请先启用并批准此插件" }
            this
        }
        health.reset(id)
        health.event(id, "重新启动")
        val record = records.single { it.id == id }
        for (source in record.modes.keys.filter(record::owns))
            registration(source, record.active(source).orEmpty())
    }

    @Synchronized fun clearData(id: String) {
        edit(id) {
            revokeAccounts().copy(services = emptyMap(), registration = "{}",
                previous = previous?.revokeAccounts()?.copy(services = emptyMap(), registration = "{}"))
        }
        health.forget(id)
        health.event(id, "已清除账号、存储、Cookie 和服务授权")
    }

    fun enable(id: String, enabled: Boolean) = edit(id) {
        require(!enabled || approved) { "需要重新批准插件权限" }
        copy(enabled = enabled, modes = manifest.sourceModes(modes, enabled))
    }

    fun mode(id: String, source: String, mode: SourceMode) = edit(id) {
        require(source in modes && approved)
        val updated = changedModes(source, mode)
        copy(modes = updated, enabled = updated.values.any { it != SourceMode.Disabled })
    }

    @Synchronized fun rollback(id: String) {
        edit(id) {
            val saved = requireNotNull(previous) { "没有可回退的版本" }
            packages.verify(saved.id, saved.digest, saved.signedBy)
            saved.copy(previous = null, services = emptyMap())
        }
        health.reset(id)
        health.event(id, "已回退到上一个版本")
        runCatching { prune(records.single { it.id == id }) }
    }

    @Synchronized fun remove(id: String) {
        require(records.any { it.id == id })
        commit(records.filterNot { it.id == id })
        health.forget(id)
        packages.prune(id, emptySet())
    }

    fun revoke(id: String) = edit(id) {
        revokeAccounts().copy(approved = false, enabled = false, services = emptyMap(),
            grants = PluginGrants(addresses = grants.addresses.refusals()), previous = null)
    }

    fun service(id: String, spec: ServiceSpec, endpoint: String, token: String?, anonymous: Boolean, accounts: Set<String>) =
        edit(id) {
            val binding = reviewService(spec, endpoint, token?.takeIf(String::isNotBlank), token == "", anonymous, accounts)
            copy(services = services + (spec.id to binding))
        }

    fun removeService(id: String, spec: ServiceSpec) = edit(id) { copy(services = services - spec.id) }

    /** A transfer must prove its own identity, even when a different login or a QR flow is active.
     * The temporary worker has no account, stored cookies, file handles or interactive permissions.
     * A registry change closes it like any other outstanding session. */
    private fun <T> isolatedAuth(source: String, expected: PluginRecord, checkProof: (CodaCalls) -> T): T {
        val key = Key(source, "", true, pluginNonce())
        val worker = synchronized(this) {
            check(owner(source) === expected) { "账号或插件已变更" }
            session(key)
        }
        try {
            worker.start()
            val result = checkProof(worker.calls)
            worker.access.check()
            check(owner(source) === expected) { "账号或插件已变更" }
            return result
        } finally {
            synchronized(this) { sessions.remove(key) }
            worker.close()
        }
    }

    fun verifyLogin(source: String, credentials: JSONObject, member: String, expected: PluginRecord): Any? {
        require(member in setOf("validate","getProfile"))
        return isolatedAuth(source, expected) { calls ->
            val args = JSONArray().put(credentials)
            if (calls.supports(source,"auth@1","restoreSession")) calls.invoke(source, "auth@1", "restoreSession", args)
            calls.invoke(source, "auth@1", member, args)
        }
    }

    @Synchronized fun exportLogin(source: String, account: String): JSONObject {
        val login = requireNotNull(owner(source).login(source, account)) { "账号不存在" }
        return JSONObject(login.credentials.value)
    }

    fun importLogin(source: String, account: String, name: String, avatar: String?, credentials: String,
                    expected: PluginRecord) {
        require(account.isNotBlank() && account != "0" && account.length <= 1024 && credentials.length <= 512 * 1024)
        require(expected.login(source,account) == null) { "本机已有该账号，未覆盖原凭据" }
        fun invalid(): Nothing = throw PluginFailure("auth-required","凭证失效或账号不符")
        fun checkFields(fields: JSONObject) {
            require(fields.length() in 1..2048 && fields.keySet().all {
                it.isNotBlank() && it.none(Char::isISOControl) && fields.opt(it) is String
            } && fields.toString().length <= 512 * 1024)
            val identity = setOf("userid","userId","user_id")
            for (key in identity) if (fields.has(key) && fields.getString(key) != account) invalid()
            require(fields.keySet().any { it !in identity && fields.getString(it).isNotBlank() })
        }
        val verified = isolatedAuth(source,expected) { calls ->
            var fields = JSONObject(credentials)
            checkFields(fields)
            fun has(member: String) = calls.supports(source,"auth@1",member)
            fun call(member: String) = calls.invoke(source,"auth@1",member,JSONArray().put(fields))
            if (has("restoreSession")) call("restoreSession")
            var valid = false
            if (has("validate")) {
                val result = call("validate")
                when ((result as? JSONObject)?.optString("status") ?: result) {
                    "valid" -> valid = true
                    "invalid" -> invalid()
                }
            }
            val profile = if (has("getProfile")) {
                val value = call("getProfile") as? JSONObject ?: invalid()
                if (value.optString("userId") != account) invalid()
                valid = true
                value
            } else null
            check(valid) { "插件未能核验账号" }
            if (has("refreshSession")) {
                val refresh = call("refreshSession") as? JSONObject
                refresh?.optJSONObject("credentials")?.let { next ->
                    checkFields(next)
                    fields = next
                }
            }
            val title = (profile?.opt("nickname") as? String)?.takeIf(String::isNotBlank) ?: name
            val image = profile?.opt("avatarUrl") as? String ?: avatar
            PluginLogin(source,account,title.take(1024),image?.take(8192),PluginSecret(fields.toString()))
        }
        synchronized(this) {
            check(owner(source) === expected) { "账号或插件已变更" }
            require(expected.logins.size < 64)
            edit(expected.id) { copy(logins = logins + verified) }
        }
    }

    @Synchronized fun saveLogin(
        source: String, account: String, name: String, avatar: String?, credentials: String,
        transferLoginState: Boolean = true,
    ) {
        val record = owner(source)
        val old = record.login(source, account)
        val key = Key(source, account, false)
        val loginData = if (transferLoginState) sessions[Key(source, "", true)]?.takeIf { it.calls.active }?.data else null
        if (!transferLoginState) require(old != null && record.active(source) == account) { "账号已改变" }
        require(account.isNotBlank() && account.length <= 1024 && credentials.length <= 512 * 1024)
        val fields = JSONObject(credentials)
        require(!fields.isEmpty && fields.keySet().all { fields.opt(it) is String }) { "账号凭据无效" }
        val login = PluginLogin(source, account, name, avatar, PluginSecret(credentials),
            stateKey = if (transferLoginState) pluginNonce() else checkNotNull(old).stateKey)
        val updated = record.logins.filterNot { it.source == source && it.account == account } + login
        require(updated.size <= 64)
        val next = record.copy(logins = updated, selected = record.selected + (source to account))
        try {
            // Write the candidate's isolated state before moving the registry pointer. A failed
            // commit leaves the selected identity and its cookie partition unchanged.
            if (loginData != null) {
                val state = persistence.state(next, scope(next, key))
                try {
                    for (section in listOf("cookies", "storage", "secrets")) {
                        val transferred = loginData.read(section)
                        if (!transferred.isEmpty) state.edit(section) { target ->
                            for (field in transferred.keys()) target.put(field, transferred.get(field))
                        }
                    }
                } finally { state.close() }
            }
            edit(record.id) { next }
        } catch (error: Throwable) {
            if (transferLoginState) runCatching { persistence.forget(next, scope(next, key)) }
            throw error
        }
        if (old != null && old.stateKey != login.stateKey)
            runCatching { persistence.forget(record, scope(record, key)) }
    }

    @Synchronized fun select(source: String, account: String?) = edit(owner(source).id) {
        require(account == null || login(source, account) != null)
        copy(selected = if (account == null) selected - source else selected + (source to account))
    }

    @Synchronized fun forget(source: String, account: String) {
        val record = owner(source)
        edit(record.id) {
            copy(logins = logins.filterNot { it.source == source && it.account == account },
                selected = if (active(source) == account) selected - source else selected,
                previous = previous?.revokeAccounts(), services = services.mapValues { (_, binding) ->
                    if (binding.spec.source != source) binding else binding.withConsent(binding.anonymous, binding.accounts - account)
                })
        }
        persistence.forget(record, scope(record, Key(source, account, false)))
    }

    fun supports(source: String, cap: String, member: String, account: String = ""): Boolean =
        withSession(Key(source, account, false)) { active ->
            active.start()
            active.calls.supports(source, cap, member)
        }

    @Synchronized fun endLogin(source: String) {
        sessions.remove(Key(source, "", true))?.close()
    }

    private fun cloneJsonObject(src: JSONObject): JSONObject {
        val copy = JSONObject()
        for (key in src.keySet()) {
            copy.put(key, cloneJsonValue(src.opt(key)))
        }
        return copy
    }

    private fun cloneJsonArray(src: JSONArray): JSONArray {
        val copy = JSONArray()
        for (i in 0 until src.length()) {
            copy.put(cloneJsonValue(src.opt(i)))
        }
        return copy
    }

    private fun cloneJsonValue(value: Any?): Any? = when (value) {
        is JSONObject -> cloneJsonObject(value)
        is JSONArray -> cloneJsonArray(value)
        else -> value
    }

    fun registration(source: String, account: String = "", trace: PluginCallTrace? = null): JSONObject =
        withSession(Key(source, account, false)) { current ->
            current.start(trace = trace)
            cloneJsonObject(current.calls.registration(source) ?: throw PluginFailure("unsupported", "插件未注册此来源"))
        }

    fun registrationAndMembers(
        record: PluginRecord, source: String, account: String, trace: PluginCallTrace? = null,
    ): Pair<JSONObject, Set<Pair<String, String>>> {
        val key = Key(source, account, false)
        if (account.isEmpty() && synchronized(this) { !sessions.containsKey(key) }) {
            persistence.catalog(record, source)?.let { saved ->
                requireRunning(record)
                check(owner(source) === record)
                return saved
            }
        }
        return withSession(key) { current ->
            check(current.record === record)
            current.start(trace = trace)
            val reg = current.calls.snapshot(source) ?: throw PluginFailure("unsupported", "插件未注册此来源")
            current.remember(source,reg)
            cloneJsonObject(reg.values) to reg.methods
        }
    }

    fun invoke(source: String, capability: String, member: String, args: JSONArray = JSONArray(),
               account: String = "", expected: PluginRecord? = null, trace: PluginCallTrace? = null): Any? {
        val login = capability == "auth@1" && account.isEmpty() && member !in setOf("restoreSession", "refreshSession")
        return withSession(Key(source, account, login)) { active ->
            dispatch(active, capability, member, args, expected, trace)
        }
    }

    private fun dispatch(active: Session, capability: String, member: String, args: JSONArray,
                         expected: PluginRecord?, trace: PluginCallTrace?): Any? {
        val source = active.key.source
        if (expected != null && active.record !== expected)
            throw PluginFailure("cancelled", "插件或账号已改变，请重试")
        if (PluginFeatures.control(capability, member) in active.record.grants.deniedFeatures)
            denyPlugin("未授予此操作权限")
        trace.stage("plugins.session") { sessionTrace ->
            active.start(restore = capability != "auth@1" || member != "restoreSession", trace = sessionTrace)
            active.access.check()
        }
        val label = capability.takeIf { it in active.record.manifest.sources.first { it.id == source }.requires }
            ?: "扩展"
        return try {
            trace.stage("plugins.dispatch") { turn ->
                active.calls.invoke(source, capability, member, args, turn)
            }.also {
                active.access.check()
                health.event(active.record.id, "$label · 调用完成")
            }
        } catch (failure: Exception) {
            health.event(active.record.id, "$label · " + pluginProblem(failure), error = true)
            throw failure
        }
    }

    fun registerFile(source: String, account: String, file: File, expected: PluginRecord? = null): String =
        withSession(Key(source, account, false)) { active ->
            check(expected == null || expected === active.record) { "来源或账户已变更" }
            active.access.requirePermission("files.pick")
            active.start()
            active.access.handles.register(file)
        }
    @Synchronized fun releaseFile(source: String, account: String, handle: String) {
        sessions[Key(source, account, false)]?.access?.handles?.release(handle)
    }

    // Pin the session under the registry lock, including the gap between lookup
    // and dispatch. Never hold that lock while waiting for JS or a host request.
    private inline fun <T> withSession(key: Key, block: (Session) -> T): T {
        val active = synchronized(this) { session(key).also { it.users++ } }
        try {
            return block(active)
        } finally {
            synchronized(this) {
                active.lastUse = System.nanoTime()
                active.users--
            }
        }
    }

    fun releaseBackgroundSessions(before: Long, upcoming: String? = null): Int {
        return release(PluginSweep(before, PluginPriority(upcoming = upcoming)), background = true)
    }

    fun releaseIdleSessions(before: Long, upcoming: String? = null) =
        release(PluginSweep(before, PluginPriority(upcoming = upcoming)))

    fun release(sweep: PluginSweep, background: Boolean = false): Int {
        val retired = synchronized(this) {
            val idle = sessions.values.filter { it.resumable() }.sortedByDescending { it.lastUse }
            var count = 0
            idle.forEachIndexed { rank, active ->
                if (sweep.cutoff(active.key.source, rank) - active.lastUse >= 0 && active.resumable()) {
                    sessions.remove(active.key)?.close()
                    count++
                }
            }
            count
        }
        if (background) pool.retireUnused(keepPrepared = sweep.priority.upcoming != null)
        return retired
    }

    fun prepareWorker(source: String): Boolean {
        val record = owner(source)
        if (paused(record.id) || "prefetch" in record.grants.deniedFeatures ||
            "playback" in record.grants.deniedFeatures) return false
        return pool.prepare()
    }

    fun prepareSearch(sources: List<String>): Boolean {
        if (closed || sources.isEmpty()) return false
        return records.any { record ->
            "prefetch" !in record.grants.deniedFeatures && "search" !in record.grants.deniedFeatures &&
                sources.any(record::owns) && !paused(record.id)
        } && pool.prepare()
    }

    @Synchronized private fun session(key: Key): Session {
        val record = owner(key.source)
        requireRunning(record)
        if (key.account.isNotEmpty() && key.account != record.active(key.source)) denyPlugin("所选账号已改变")
        sessions.entries.removeIf { !it.value.calls.active }
        sessions[key]?.let { return it }
        // Leave room for candidate verification and discarded contexts which are winding down.
        if (sessions.size >= 13) {
            val demand = priority()
            val victim = sessions.values.filter { it.resumable() }
                .minWithOrNull(compareBy<Session> { demand.rank(it.key.source) }.thenBy { it.lastUse })
                ?: throw PluginFailure("busy", "活动插件过多")
            sessions.remove(victim.key)?.close()
        }
        return Session(record, key).also { sessions[key] = it }
    }

    private fun scope(record: PluginRecord, key: Key) = JSONArray().put(key.source).put(key.account).put(key.login)
        .put(record.login(key.source, key.account)?.stateKey.orEmpty()).toString()

    private inner class Session(initial: PluginRecord, val key: Key) : AutoCloseable {
        val record get() = access.record
        private val valid = AtomicBoolean(true)
        private val identity = key.account.ifEmpty { null }
        private val credentials = identity?.let { JSONObject(checkNotNull(initial.login(key.source, it)).credentials.value) }
        val data = if (key.login) PluginData(JSONObject()) {} else persistence.state(initial, scope(initial, key))
        val access = PluginAccess(initial, key.source, identity, credentials?.pluginStringMap().orEmpty(), data,
            reviewHttp = { before, target -> reviewHttp(before, key.source, target, media = false) }) { valid.get() && !closed }
        private val bridge = DesktopBridge(record, access, key.login, key.verification != null, toast, { packages.pageScript(record, it) },
            { event -> if (records.any { it === record }) health.event(record.id, event) }) {
            changes.value++
        }
        private lateinit var link: WorkerPool.Link
        val calls = CodaCalls(record.manifest, bridge, { operation, data -> link.send(operation, data) },
            { code ->
                if (::link.isInitialized) link.close()
                terminal(record, code)
            })
        @Volatile private var registered: JSONObject? = null
        private var remembered: CodaCalls.Registration? = null
        @Synchronized fun remember(source: String, reg: CodaCalls.Registration? = calls.snapshot(source)) {
            if (key.account.isNotEmpty() || key.login || !valid.get() || !calls.active) return
            if (reg == null || reg === remembered || calls.snapshot(source) !== reg) return
            try {
                persistence.saveCatalog(record, source, reg, calls.reusableCatalog)
                remembered = reg
            } catch (_: Exception) {
                // Optional optimization. An unwritable cache cannot undo a verified install.
                health.diagnostics?.event("plugins.catalog.cache.failed")
            }
        }
        // Guarded by the host monitor. Interactive logins span multiple calls.
        var users = 0
        var lastUse = System.nanoTime()
        fun resumable() = users == 0 && !key.login && registered != null && calls.idle && access.handles.empty &&
            (key.account.isEmpty() || calls.supports(key.source, "auth@1", "restoreSession"))

        @Synchronized fun start(restore: Boolean = true, trace: PluginCallTrace? = null): JSONObject {
            access.check()
            registered?.let { return it }
            try {
                val manifest = packages.verify(record.id, record.digest, record.signedBy)
                val device = JSONObject().put("platform", "windows").put("osVersion", System.getProperty("os.version"))
                    .put("appVersion", coda.core.Product.version).put("language", Locale.getDefault().toLanguageTag())
                    .put("deviceId", bridge.deviceId)
                val load = CodaWire.load(manifest, packages.directory(record.id, record.digest), device)
                access.check()
                link = pool.open { frame ->
                    when (frame.op) {
                        "script", "busy", "runtime_lost", "timeout" -> calls.close(frame.op)
                        "timerState" -> calls.timerState(frame.seq != 0)
                        else -> if (calls.active) link.acknowledge(frame, calls.request(frame.op, frame.seq, frame.data).toByteArray())
                    }
                }
                val result = calls.activate(load)
                if (restore && credentials != null && result.optJSONObject(key.source)?.optJSONObject("auth@1")
                    ?.optBoolean("restoreSession") == true) {
                    trace?.forMember("restoreSession").stage("login.restore") { turn ->
                        calls.invoke(key.source, "auth@1", "restoreSession", JSONArray().put(credentials), turn)
                    }
                }
                access.check()
                if (records.any { it === record }) health.event(record.id, "已启动，注册了 ${result.length()} 个来源")
                registered = result
                return result
            } catch (error: Throwable) {
                close()
                throw error
            }
        }

        override fun close() {
            valid.set(false)
            calls.close("cancelled")
            if (::link.isInitialized) link.close()
        }
    }

    @Synchronized override fun close() {
        closed = true
        pendingHttp?.second?.dismiss()
        sessions.values.forEach { it.close() }
        sessions.clear()
        pool.close()
    }
}

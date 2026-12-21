// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** App-side owner of one generation's invocation IDs, host jobs and actual registrations.
 * Host permissions are bound to this instance. A script cannot supply an account or plugin ID. */
internal class CodaCalls(
    private val manifest: PluginManifest,
    private val bridge: CodaBridge,
    private val send: (String, ByteArray) -> Unit,
    private val disconnect: (String) -> Unit,
) {
    private val next = AtomicInteger()
    private val terminal = AtomicReference<PluginFailure?>()
    private class Invocation(val capability: String?, val member: String?, val trace: PluginCallTrace?) {
        // Legacy scripts collapse host rejections to "signer". Keep only the category of this
        // invocation's actual service call, never headers, a request body or an account id.
        @Volatile var signerError: String? = null
        @Volatile var checkedPage: String? = null
        // Ambiguous multi-request flows must not attribute one endpoint's HTTP
        // status to another. Do not retain URLs, arguments or response bodies.
        private val http = AtomicInteger()
        fun response(value: Any?) {
            val status = (value as? JSONObject)?.optInt("status")?.takeIf { it in 100..599 } ?: -1
            if (!http.compareAndSet(0, status)) http.set(-1)
        }
        val responseStatus get() = http.get().takeIf { it in 100..599 }
        val result = CompletableFuture<Any?>()
    }
    private val pending = ConcurrentHashMap<Int, Invocation>()
    // checkLogin can return "scanned" while its verification script is still running.
    // Keep only the originating poll and its existing page, never a general login grant.
    private data class Verification(val invocation: Int, val page: String?)
    private val verification = AtomicReference(Verification(0, null))
    private fun setVerification(id: Int, page: String? = null) {
        // An older poll settling after cancelQr must not revive the window.
        verification.updateAndGet { if (it.invocation > id) it else Verification(id, page) }
    }
    private val jobs = ConcurrentHashMap<Int, CodaHostJob>()
    private val cancelled = linkedSetOf<Int>()
    // A script may register again while a catalog refresh or a playback
    // request is reading it. Publish declarations and callables together.
    class Registration(val values: JSONObject, val methods: Set<Pair<String, String>>)
    private val registrations = ConcurrentHashMap<String, Registration>()
    val failure get() = terminal.get()
    val active get() = failure == null
    @Volatile private var timers = false
    @Volatile private var activating = true
    @Volatile var reusableCatalog = true
        private set
    val idle get() = !timers && pending.isEmpty() && jobs.isEmpty()
    fun timerState(active: Boolean) {
        if (active && activating) reusableCatalog = false
        timers = active
    }
    fun checkActive() { failure?.let { throw it } }

    fun activate(load: ByteArray): JSONObject {
        await(5_000) { send("load", load) }
        activating = false
        return JSONObject().also { result -> registrations.forEach { (id, row) -> result.put(id, row.values) } }
    }

    fun snapshot(source: String): Registration? = if (active) registrations[source] else null
    fun registration(source: String): JSONObject? = snapshot(source)?.values

    fun supports(source: String, cap: String, member: String) =
        snapshot(source)?.methods?.contains(cap to member) == true

    fun invoke(source: String, capability: String, member: String, args: JSONArray, trace: PluginCallTrace? = null): Any? {
        val current = registrations[source]
        if (current == null || capability to member !in current.methods)
            throw PluginFailure("unsupported", "插件未提供此功能")
        val timeout = when {
            capability == "playback.audio@1" -> current.values.optJSONObject(capability)
                ?.optLong("timeoutMs", 30_000L)?.coerceIn(1_000L, 60_000L) ?: 30_000L
            capability == "coda.cloud@1" && member == "uploadCloudFile" -> 30 * 60_000L
            capability == "auth@1" -> authTimeoutMillis(member)
            else -> 20_000L
        }
        return await(timeout, capability, member, trace) { id -> send("invoke", CodaWire.args(id, source, capability, member, args)) }
    }

    private fun await(ms: Long, capability: String? = null, member: String? = null, trace: PluginCallTrace? = null, start: (Int) -> Unit): Any? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (pending.size >= 128) throw PluginFailure("busy", "插件调用过多")
        val id = next.incrementAndGet()
        val invocation = Invocation(capability, member, trace)
        pending[id] = invocation
        try {
            checkActive()
            if (capability == "auth@1" && member in resetVerification) setVerification(id)
            try {
                start(id)
            } catch (failure: Exception) {
                if (failure.pluginCancelled()) throw failure
                close(failure.ipcFailureCode())
                throw requireNotNull(this.failure)
            }
            return invocation.result.get(ms, TimeUnit.MILLISECONDS)
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (_: TimeoutException) {
            cancelInvocation(id, CodaHostJob.Stop.Deadline)
            throw PluginFailure("timeout", "插件响应超时")
        } catch (failure: Exception) {
            if (failure.pluginCancelled()) cancelInvocation(id, CodaHostJob.Stop.Caller)
            throw failure
        } finally {
            pending.remove(id)
        }
    }

    private fun cancelInvocation(id: Int, reason: CodaHostJob.Stop) {
        // Activation owns the entire session. Later calls own only their outstanding
        // promises, timers and jobs. Other searches, login maps and uploads stay live.
        if (id == 1) return close(if (reason == CodaHostJob.Stop.Caller) "cancelled" else "timeout")
        pending.remove(id)
        verification.updateAndGet { if (it.invocation == id) Verification(id, null) else it }
        synchronized(cancelled) {
            cancelled.add(id)
            if (cancelled.size > 256) cancelled.remove(cancelled.first())
        }
        jobs.forEach { (sequence, job) ->
            if (job.invocation == id && jobs.remove(sequence, job)) job.cancel(reason)
        }
        if (active) runCatching { send("cancel", CodaWire.args(id)) }.onFailure { close(it.ipcFailureCode()) }
    }

    fun request(method: String, sequence: Int, data: ByteArray): String {
        checkActive()
        // Registration derived from account data, storage, network or an
        // interactive action must be re-evaluated on the next launch.
        if (activating && method != "sources.register" && method != "settle" && method != "log")
            reusableCatalog = false
        return try {
            val args = CodaWire.array(data.toString(Charsets.UTF_8))
            when {
                method == "settle" -> settle(args)
                method == "sources.register" -> register(args)
                method in asyncMethods -> launch(method, sequence, args.getInt(0), args.getJSONArray(1))
                method in syncMethods -> return CodaWire.success(bridge.call(method, args) { _, _ -> })
                else -> throw PluginFailure("unsupported", "未知插件调用")
            }
            "{}"
        } catch (error: Exception) {
            JSONObject().put("error", CodaWire.failure(error, "invalid-argument")).toString()
        }
    }

    private fun settle(args: JSONArray) {
        val id = args.getInt(0)
        val invocation = pending[id] ?: return
        val pendingCall = invocation.result
        if (pendingCall.isDone) return
        try {
            if (args.getBoolean(1)) {
                val array = CodaWire.array("[${args.getString(2)}]")
                require(array.length() == 1)
                val value = array.opt(0).takeUnless { it === JSONObject.NULL }
                if (invocation.capability == "auth@1" && invocation.member == "checkLogin") {
                    when ((value as? JSONObject)?.optString("status")) {
                        "scanned" -> invocation.checkedPage?.let { setVerification(id, it) }
                        "confirmed", "expired", "error" -> setVerification(id)
                    }
                }
                pendingCall.complete(value)
            } else {
                val failure = args.getJSONObject(2)
                val reported = failure.optString("code", "script")
                val code = if (reported == "signer") invocation.signerError ?: reported else reported
                pendingCall.completeExceptionally(PluginFailure(code,
                    failure.optString("message", "插件脚本错误"), failure.opt("details").takeUnless { it === JSONObject.NULL },

                    responseStatus = invocation.responseStatus))
            }
        } catch (_: Exception) {
            pendingCall.completeExceptionally(PluginFailure("script", "插件返回了无效的结果"))
        }
    }

    private fun register(args: JSONArray) {
        val id = args.getString(0)
        val declaration = manifest.sources.firstOrNull { it.id == id } ?: throw PluginFailure("invalid-source", "未声明的平台")
        val description = args.getJSONObject(1)
        val caps = description.getJSONObject("capabilities")
        val result = JSONObject()
        val functions = mutableSetOf<Pair<String, String>>()
        for (name in caps.keys().asSequence().filterIsInstance<String>()) {
            require(name in declaration.requires || name.startsWith("x."))
            val entry = caps.getJSONObject(name)
            val properties = entry.getJSONObject("values")
            // Only callable members advertise auth operations. A boolean property
            // with the same name must never enable a login method or restoration.
            if (name == "auth@1") {
                authOperations.forEach { properties.remove(it) }
            }
            val members = entry.getJSONArray("members")
            for (index in 0 until members.length()) {
                val member = members.getString(index)
                functions.add(name to member)
                properties.put(member, true)
            }
            result.put(name, properties)
        }
        val direct = JSONObject()
        for ((flag, method) in listOf("hasAvailability" to "getAvailability", "hasDescribeFailure" to "describeFailure")) {
            if (description.optBoolean(flag)) {
                direct.put(method, true)
                functions.add("" to method)
            }
        }
        if (direct.length() > 0) result.put("", direct)
        require(result.length() > 0 && result.toString().length <= 256 * 1024)
        val previous = registrations.put(id, Registration(result, functions))
        if (previous != null && active) {
            reusableCatalog = false
            bridge.changed(id)
        }
    }

    private fun launch(method: String, sequence: Int, invocation: Int, args: JSONArray) {
        if (jobs.size >= 32) throw PluginFailure("busy", "插件请求过多")
        // Snapshot at launch, before queuing. Only the app supplies capability and member.
        val origin = pending[invocation]?.takeUnless { it.result.isDone }
        val page = if (method == "ui.page" && args.opt(0) in verificationOps) args.opt(1) as? String else null
        val continuation = verification.get().takeIf {
            origin == null && page != null && it.invocation == invocation && it.page == page
        }
        fun current() = active && synchronized(cancelled) { invocation !in cancelled }
        val capability = if (continuation != null) "auth@1" else origin?.capability
        val member = if (continuation != null) "checkLogin" else origin?.member
        val job = CodaHostJob(invocation, awaiting = { current() && origin?.result?.isDone == false }) {
            try {
                if (current()) {
                    val payload = CodaWire.asyncReply(sequence, method) {
                        if (!current() || continuation != null && verification.get() !== continuation)
                            throw PluginFailure("cancelled", "调用已结束")
                        try {
                            val network = method.startsWith("net.")
                            val event = when {
                                network -> "plugins.transfer"
                                method.startsWith("ui.") -> "plugins.page"
                                else -> "plugins.file"
                            }
                            origin?.trace.stage(event, http = network) {
                                bridge.callAsync(capability, member, method, args) { done, total ->
                                    if (current()) send("progress", CodaWire.args(sequence, done, total))
                                }
                            }.also {
                                if (network) origin?.response(it)
                                if (page != null && origin?.capability == "auth@1" && origin.member == "checkLogin")
                                    origin.checkedPage = page
                            }
                        } catch (failure: PluginFailure) {
                            // Trust the host's classification, never a dispatch URL supplied by JS.
                            if (method == "net.fetch" && (failure.code in signerProblems || failure.code == "rate-limited"))
                                origin?.signerError = failure.code
                            throw failure
                        }
                    }
                    if (jobs.remove(sequence) != null && current()) send("reply", payload)
                }
            } catch (error: Exception) {
                if (current()) close(error.ipcFailureCode())
            } finally {
                jobs.remove(sequence)
            }
        }
        require(sequence > 0 && jobs.putIfAbsent(sequence, job) == null)
        try {
            checkActive()
            if (!current()) throw PluginFailure("cancelled", "请求已取消")
            val pool = if (method in longMethods) longIo else io
            job.enqueue(pool)
        } catch (failure: Exception) {
            jobs.remove(sequence)
            throw failure
        }
    }

    fun close(code: String = "runtime_lost") {
        val error = when (code) {
            "cancelled" -> PluginFailure(code, "请求已取消")
            "busy" -> PluginFailure(code, "插件调用过多")
            "timeout" -> PluginFailure(code, "插件响应超时")
            "script-promise" -> PluginFailure(code, "插件没有处理异步调用失败")
            "script" -> PluginFailure(code, "插件脚本执行失败")
            "runtime_lost" -> lost()
            else -> PluginFailure("host-error", "插件通信失败")
        }
        // A late disconnect must not relabel an intentional stop, or hide a death that won the race.
        if (!terminal.compareAndSet(null, error)) return
        setVerification(Int.MAX_VALUE)
        pending.values.forEach { it.result.completeExceptionally(error) }
        jobs.values.forEach { it.cancel(CodaHostJob.Stop.Session) }
        jobs.clear()
        runCatching { bridge.cancel() }
        disconnect(code)
    }

    companion object {
        private val resetVerification = setOf("createQr", "cancelQr", "cancelLogin", "sendSmsCode", "webLogin")
        private val verificationOps = setOf("evaluate", "script", "show", "hide", "close")
        private val authOperations = setOf(
            "createQr", "checkLogin", "cancelQr", "sendSmsCode", "smsLogin", "webLogin", "cancelLogin",
            "restoreSession", "refreshSession", "logout", "revoke", "getProfile", "validate", "getMembership",
        )

        fun authTimeoutMillis(member: String?) = when (member) {
            "sendSmsCode", "smsLogin", "webLogin" -> 10 * 60_000L
            "createQr", "checkLogin" -> 5 * 60_000L
            else -> 20_000L
        }

        fun lost() = PluginFailure("runtime_lost", "插件运行环境已断开")
        private val asyncMethods = setOf("net.fetch", "net.upload", "files.pick", "files.read", "files.describe",
            "ui.webSession", "ui.page", "ui.openExternal")
        private val syncMethods = setOf("storage.get", "storage.set", "storage.keys", "secrets.get", "secrets.set", "secrets.legacy",
            "cookies.list", "cookies.set", "cookies.remove", "ui.toast", "log")
        // Uploads and interactive prompts can wait for minutes. Reserve separate
        // workers for short requests so these waits cannot stall search or playback.
        private val longMethods = setOf("net.upload", "ui.webSession", "ui.page", "ui.openExternal", "files.pick", "files.describe")
        private val io = pool(8, 16, 48, "coda-v1-io")
        private val longIo = pool(4, 8, 16, "coda-v1-transfer")

        private fun pool(core: Int, max: Int, capacity: Int, name: String) =
            ThreadPoolExecutor(core, max, 20, TimeUnit.SECONDS, ArrayBlockingQueue(capacity)) {
                task -> scriptThread(task, name)
            }.apply { allowCoreThreadTimeOut(true) }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.coversHost
import coda.network.parseNetworkAddress
import coda.system.musicHttp
import okhttp3.Call
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.PriorityQueue
import java.util.concurrent.*
import java.util.concurrent.locks.ReentrantLock

internal class LxAudio(val url: String, val qishuiAuth: PluginSecret?)

// Legacy LX musicInfo dialects (Coda 0.1.7 CustomAudioSource). A catalog
// and a script that agree on an ID don't need an entry in this table.
private val lxAliases = mapOf(
    "netease" to "wy", "qq" to "tx", "kugou" to "kg", "bodian" to "kw",
    "kuwo" to "kw", "migu" to "mg", "qishui" to "qs",
)
internal fun lxProtocolKey(id: String) = lxAliases[id] ?: id

/** One serial LX session. A shared, separate process limits the impact of a legacy script crash. */
internal class LxHost(
    private val hosts: Set<String>,
    private val offlineStartup: Boolean = false,
    private val client: OkHttpClient? = null,
    private val authorize: ((okhttp3.HttpUrl) -> Unit)? = null,
) : AutoCloseable {
    companion object {
        private val pool = WorkerPool(lx = true)
        private val direct = Executor { it.run() }
        private val io = ThreadPoolExecutor(4, 12, 15, TimeUnit.SECONDS, ArrayBlockingQueue(32)) {
            scriptThread(it, "lx-http")
        }.apply { allowCoreThreadTimeOut(true) }
    }
    private val lock = ReentrantLock(true)
    private class Channel : AutoCloseable {
        private val incoming = ArrayBlockingQueue<Frame>(2)
        val link = pool.open { frame -> incoming.offer(frame) }
        fun poll(wait: Long) = incoming.poll(wait, TimeUnit.NANOSECONDS)
        override fun close() {
            incoming.offer(Frame(link.id, "close"))
            link.close()
        }
    }
    @Volatile private var channel: Channel? = null
    @Volatile private var lastUse = System.nanoTime()
    val activeSince get() = lastUse.takeIf { channel != null }
    private var startupNetwork = false
    private var sourceText = ""
    private var sourceMetadata = "{}"
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    @Volatile var updateNotice: JSONObject? = null
        private set
    private var available: Map<String, List<String>>? = null
    private var restored = false
    var reusableCatalog = false
        private set

    fun checkUrl(url: String) {
        if (closed) throw LxDisconnected()
        if (authorize == null) PluginNetworkPolicy.url(url, hosts::coversHost, hosts)
        else {
            // LX has an interactive, exact-origin policy. Keep the host and DNS
            // constraints even when a user allows HTTP for this script.
            val target = parseNetworkAddress(url) ?: denyPlugin("音源地址无效")
            if (!SourceAddresses.domain(target.host) || SourceAddresses.localName(target.host)) denyPlugin("仅支持公网域名")
            authorize.invoke(target)
        }
        if (closed || Thread.currentThread().isInterrupted) throw LxDisconnected()
    }

    fun load(script: String, info: JSONObject = JSONObject(),
             catalog: Map<String, List<String>>? = null): Map<String, List<String>> = serialized {
        require(available == null && script.toByteArray().size in 1..CustomSourceScript.MAX_BYTES)
        sourceText = script
        sourceMetadata = info.toString()
        // A restored index has no channel. The first real request boots
        // this exact script under its current network and startup policy.
        if (catalog == null) boot() else {
            available = catalog
            restored = true
            reusableCatalog = true
            catalog
        }
    }

    private fun boot(): Map<String, List<String>> {
        channel = Channel()
        try {
            if (closed) throw LxDisconnected()
            timers.clear()
            startupNetwork = false
            val sources = run("load", sourceText, sourceMetadata, null).getJSONObject("sources")
            return playbackSources(sources).also {
                reusableCatalog = !startupNetwork && timers.isEmpty() && calls.isEmpty() && updateNotice == null
                available = it
            }
        } catch (failure: Exception) {
            // A previous boot can still have cached capabilities. Never dispatch a
            // playback call to the partially initialized replacement on the next try.
            disconnect()
            throw failure
        }
    }

    private fun playbackSources(sources: JSONObject): Map<String, List<String>> {
        return buildMap {
            for (source in sources.keys()) {
                if (!PluginManifest.validSourceId(source)) continue
                val row = sources.getJSONObject(source)
                val actions = row.getJSONArray("actions")
                if ((0 until actions.length()).none { actions.optString(it) == "musicUrl" }) continue
                val qualities = row.getJSONArray("qualitys")
                put(source, List(qualities.length()) { qualities.getString(it) }.filter(String::isNotBlank))
            }
            if (isEmpty()) throw LxInstallFailure(LxIssue.NoPlayback)
        }
    }

    private fun disconnect() {
        channel?.close()
        channel = null
        timers.clear()
    }

    fun request(source: String, action: String, info: JSONObject): String = requestAudio(source,action,info).url

    fun requestAudio(source: String, action: String, info: JSONObject): LxAudio = serialized {
        if (available != null && channel == null) {
            val expected = available
            val current = boot()
            if (restored && current != expected) {
                disconnect()
                available = expected
                throw PluginFailure("unsupported", "音源支持的音质已变化，请重新加载")
            }
            restored = false
        }
        require(available?.containsKey(source) == true && action == "musicUrl")
        val id = pluginNonce()
        val platform = lxProtocolKey(source)
        val args = JSONObject().put("source", source).put("platform",platform).put("action", action).put("id", id).put("info", info)
        val result = run("call", args.toString(), "{}", id)
        if (!result.optBoolean("ok")) {
            // Only an empty answer or a declared miss can justify another tier.
            // Never infer availability from a script's free-form error text.
            val code = if (result.optBoolean("unavailable")) "no-stream" else "script"
            throw PluginFailure(code, "音源未返回播放地址")
        }
        val url = result.opt("url") as? String ?: throw LxDisconnected()
        require(url.length <= 4096 && '#' !in url)
        val auth = result.opt("playAuth")?.let {
            require(platform == "qs" && it is String && it.isNotBlank() && it.length <= 8192)
            PluginSecret(it)
        }
        if (auth != null && parseNetworkAddress(url)?.isHttps != true) denyPlugin("带凭据的播放地址需要 HTTPS")
        checkUrl(url)
        LxAudio(url,auth)
    }

    private fun <T> serialized(block: () -> T): T {
        lock.lockInterruptibly()
        try {
            if (closed) throw LxDisconnected()
            return block()
        } catch (e: Exception) {
            if (e is LxDisconnected || e is InterruptedException || e is LxRequestTimeout ||
                e is ExecutionException || e is PluginFailure && e.code == "runtime_lost" || available == null) {
                disconnect()
            }
            if (e is ExecutionException) (e.cause as? Exception)?.let { throw it }
            throw e
        } finally {
            lastUse = System.nanoTime()
            lock.unlock()
        }
    }

    // A cold request follows the same recovery path as a retired worker. Do
    // not re-run network initialization or discard pending script timers.
    fun releaseIdle(before: Long): Boolean {
        if (!lock.tryLock()) return false
        try {
            if (closed || channel == null || before - lastUse < 0 || startupNetwork ||
                timers.isNotEmpty() || calls.isNotEmpty() || lock.hasQueuedThreads()) return false
            disconnect()
        } finally { lock.unlock() }
        pool.retireUnused()
        return true
    }

    private data class Timer(val id: Int, val at: Long)
    private val timers = PriorityQueue(compareBy(Timer::at))

    // Script execution has a 20s budget. Overlapping permission prompts share at most 90s
    // of additional wall time. No extension is given to JS turns or ordinary network waits.
    private class Budget {
        private val start = System.nanoTime()
        private var pausedAt = 0L
        private var waiting = 0
        private var paused = 0L
        @Synchronized fun deadline(): Long {
            val extra = paused + if (waiting > 0) System.nanoTime() - pausedAt else 0L
            return start + 20_000_000_000L + extra.coerceAtMost(90_000_000_000L)
        }
        fun check(action: () -> Unit) {
            synchronized(this) { if (waiting++ == 0) pausedAt = System.nanoTime() }
            try { action() }
            finally { synchronized(this) { if (--waiting == 0) paused += System.nanoTime() - pausedAt } }
        }
    }

    private class HttpResult(val key: String, val data: JSONObject, val failure: Exception? = null) {
        constructor(key: String, failure: Exception) :
            this(key, JSONObject().put("id", key).put("error", "音源网络请求失败"), failure)
    }

    private fun run(initial: String, input: String, metadata: String, id: String?): JSONObject {
        val budget = Budget()
        // Queue blocked callbacks in script order without competing for network threads.
        // The event loop still drains them after the current turn, so cancellation works.
        val offline = id == null && offlineStartup
        val responses = ExecutorCompletionService<HttpResult>(if (offline) direct else io)
        var startupFailure: Exception? = null
        var requestFailure: PluginFailure? = null
        var requestTimedOut = false
        val jobs = mutableMapOf<String, Future<*>>()
        val active = ConcurrentHashMap<String, Call>()
        var total = 0
        var turns = 0
        var answer: JSONObject? = null
        fun receive(kind: String, payload: String) {
            when (kind) {
                "timer" -> {
                    if (timers.size >= 512) throw LxRequestTimeout()
                    val delay = payload.substringAfter(',').toLong().coerceIn(0, 12_000)
                    timers.add(Timer(payload.substringBefore(',').toInt(), System.nanoTime() + delay * 1_000_000))
                }
                "inited" -> if (id == null) answer = LxEvents.json(payload)
                "reply" -> LxEvents.json(payload).let { if (it.optString("id") == id) answer = it }
                "updateAlert" -> updateNotice = LxEvents.json(payload)
                "cancel" -> {
                    val key = LxEvents.json(payload).getString("id")
                    jobs.remove(key)?.cancel(true)
                    active.remove(key)?.cancel()
                }
                "request" -> {
                    if (id == null && !offline) startupNetwork = true
                    val request = LxEvents.json(payload)
                    val key = request.getString("id")
                    if (++total > 64 || jobs.size >= 16) throw LxRequestTimeout()
                    jobs[key] = responses.submit(Callable {
                        // Apply on every boot, including recovery after a worker restart.
                        // The first playback request still needs the normal origin permission.
                        if (offline) return@Callable HttpResult(key, LxInstallFailure(LxIssue.OfflineStartup))
                        try {
                            HttpResult(key, LxScriptHttp.exchange(request, key,
                                { uri -> budget.check { checkUrl(uri.toASCIIString()) } },
                                { uri, call ->
                                    checkUrl(uri.toASCIIString())
                                    if (Thread.currentThread().isInterrupted) call.cancel()
                                }, {}, { call, start ->
                                    if (start) { active[key] = call; calls.add(call) }
                                    else { active.remove(key); calls.remove(call) }
                                }, budget::deadline, client ?: musicHttp))
                        } catch (e: Exception) {
                            if (e is java.io.InterruptedIOException) return@Callable HttpResult(key, e)
                            // Optional startup checks must settle their callback even during
                            // a service cooldown. Never retry, change grants or mask playback errors.
                            if (id != null) throw e
                            when (e) {
                                is PluginFailure -> if (e.code != "permission-denied") throw e
                                is LxServiceLimit, is LxServiceUnavailable, is LxServiceCoolingDown -> Unit
                                else -> throw e
                            }
                            HttpResult(key, e)
                        }
                    })
                }
            }
        }
        fun dispatch(operation: String, text: String, meta: String = "{}") {
            if (++turns > 1024 || System.nanoTime() >= budget.deadline()) throw LxRequestTimeout()
            val head = meta.toByteArray()
            val body = text.toByteArray()
            val packet = ByteBuffer.allocate(4 + head.size + body.size).putInt(head.size).put(head).put(body)
            val transport = channel ?: throw LxDisconnected()
            transport.link.send("lx-$operation", packet.array())
            val frame = transport.poll(minOf(budget.deadline() - System.nanoTime(), 8_000_000_000))
                ?: throw LxRequestTimeout()
            if (closed) throw LxDisconnected()
            if (id == null) when (frame.op) {
                "script" -> throw LxInstallFailure(LxIssue.Script)
                "busy" -> throw LxInstallFailure(LxIssue.Busy)
                "timeout" -> throw LxRequestTimeout()
            }
            if (frame.op != "events") throw LxDisconnected()
            LxEvents.read(frame.data, ::receive)
        }
        try {
            dispatch(initial, input, metadata)
            while (answer == null) {
                if (closed) throw LxDisconnected()
                val now = System.nanoTime()
                val deadline = budget.deadline()
                if (now >= deadline) throw LxRequestTimeout()
                val next = timers.peek()
                if (next != null && next.at <= now) {
                    dispatch("timer", timers.remove().id.toString())
                    continue
                }
                if (jobs.isEmpty() && next == null) {
                    if (id == null) throw startupFailure ?: LxInstallFailure(LxIssue.Incomplete)
                    throw LxRequestTimeout()
                }
                val wait = minOf(100_000_000L, deadline - now, next?.let { it.at - now } ?: Long.MAX_VALUE)
                val done = responses.poll(wait, TimeUnit.NANOSECONDS) ?: continue
                if (!done.isCancelled) {
                    val result = done.get()
                    if (jobs.remove(result.key) != null) {
                        if (id == null) result.failure?.let { startupFailure = it }
                        else if (result.failure is java.io.InterruptedIOException) requestTimedOut = true
                        val status = result.data.optJSONObject("response")?.optInt("statusCode")
                        if (id != null && status !in 200..299)
                            requestFailure = PluginFailure("network","音源网络请求失败",responseStatus = status)
                        dispatch("response", result.data.toString())
                    }
                }
            }
            val reply = checkNotNull(answer)
            // A script may handle a failed exchange and still return a valid URL.
            // If it returns nothing, don't spend another tier on that failure.
            if (!reply.optBoolean("ok")) {
                if (requestTimedOut) throw PluginFailure("timeout","音源网络请求超时")
                if (reply.optBoolean("unavailable")) requestFailure?.let { throw it }
            }
            return reply
        } finally {
            jobs.values.forEach { it.cancel(true) }
            active.values.forEach { it.cancel() }
        }
    }

    override fun close() {
        closed = true
        calls.forEach { it.cancel() }
        channel?.close()
    }
}

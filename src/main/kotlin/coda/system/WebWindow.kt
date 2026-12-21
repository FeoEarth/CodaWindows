// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid PluginLoginPage and PluginPageTransport.
package coda.system

import coda.network.originKey
import coda.network.publicHttpClient
import com.sun.jna.WString
import kotlinx.coroutines.*
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

// Only static GETs can try another connection. Never replay an authentication POST.
private val assetClient by lazy { publicHttpClient.newBuilder().retryOnConnectionFailure(true).build().let(::MusicHttp) }

internal class WebWindow(
    private val policy: WebPolicy, private val check: () -> Unit,
) : Mailbox(), AutoCloseable {
    val id = UUID.randomUUID().toString()
    private val login = policy.login
    private val failure = AtomicReference<WebFailure?>()
    private val attached = AtomicBoolean()
    private val ready = CompletableFuture<Unit>()
    private val answer = CompletableFuture<JSONObject>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val fetchLimit = Semaphore(6)
    // Queue bursts of assets without exhausting the shared cookie request slots or page memory.
    private val assets = Dispatchers.IO.limitedParallelism(8)
    private val pending = ConcurrentHashMap<String, CompletableFuture<Any?>>()
    private val generation = AtomicLong()
    private val crashed = AtomicBoolean()
    private val loading = AtomicBoolean()
    @Volatile private var pageReady = CompletableFuture<Unit>()
    @Volatile private var documentId = UUID.randomUUID().toString()
    @Volatile private var visible = false
    @Volatile private var agent = ""

    fun open() {
        current()
        if (WebRuntime.version() == null) throw unsupported()
        val profile = Files.createTempDirectory(
            Files.createDirectories(dataRoot.toAbsolutePath().normalize().resolve("WebView2")), "login-")
        thread(name = "Coda WebView2 STA", isDaemon = true) {
            try {
                val document = if (login == null) "page" else ""
                native.codaWeb(key, WindowsEvent { type, data ->
                    try {
                        if (event(type.toString(),data.toString())) 1 else 0
                    } catch (e: Exception) {
                        stop(e as? WebFailure ?: WebFailure("cancelled","网页权限已变更或页面响应无效"))
                        0
                    }
                }, WString(loaderPath), WString(profile.toString()), WString(document), WString(policy.agent),
                    WString(policy.title), WString(login?.confirmationLabel.orEmpty()), WString(policy.origin))
            } catch (_: LinkageError) {
                stop(unsupported())
            } finally {
                attached.set(false)
                stop(lost())
                clean(profile)
            }
        }
        ready.await(25)
        current()
        policy.seeds.forEach(::write)
        if (login == null) load() else send("navigate",login.raw)
    }

    private companion object {
        val pageScript by lazy { requireNotNull(WebWindow::class.java.getResource("/system/coda-page.js")).readText() }
    }

    private fun html(): String =
        """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none';
            worker-src 'none'; child-src 'none'; frame-src 'none'; connect-src 'none';
            script-src 'unsafe-inline' 'unsafe-eval' https:; style-src 'unsafe-inline' https:; img-src data: https:; font-src https:">
            <body><script data-document="$documentId" data-fetch="${policy.fetchHosts.isNotEmpty()}">$pageScript</script></body>"""

    private fun event(type: String, data: String): Boolean {
        if (type == "attached") attached.set(true)
        if (failure.get() != null) return false
        check()
        when (type) {
            "ready" -> { agent = data; ready.complete(Unit) }
            "error" -> stop(when (data) {
                "unsupported" -> unsupported()
                "cancelled" -> WebFailure(data,"登录窗口已关闭")
                "network" -> WebFailure(data,"登录网页加载失败，请检查网络和证书")
                "session-lost" -> WebFailure(data,"无法读取登录会话")
                else -> lost()
            })
            "lost" -> { crashed.set(true); invalidate() }
            "document" -> return runCatching { policy.permitted(data).originKey() == policy.origin }.getOrDefault(false)
            "resource", "frame" -> return runCatching {
                if (login == null) policy.permitted(data) else browserUrl(data)
                true
            }.getOrDefault(false)
            "scheme" -> if (login != null && !answer.isDone && login.callback.complete(data)) finish(data)
            "nav", "source" -> {
                if (type == "source" && data == "about:blank") return true
                if (login == null) return policy.permitted(data).originKey() == policy.origin
                if (answer.isDone) return false
                if (policy.reached(data)) {
                    finish(data)
                    return false
                }
                send("origin",browserUrl(data).originKey())
            }
            "confirm" -> if (login?.confirmButton == true) finish(policy.origin)
            "message" -> message(JSONObject(data))
            "dismiss" -> visible = false
            "shown" -> { visible = true; pending.remove(data)?.complete(Unit) }
            else -> when {
                type.startsWith("jar-") -> pending.remove(type)?.complete(JSONArray(data))
                type.startsWith("asset-") -> return resource(type,data)
            }
        }
        return true
    }

    private fun finish(url: String, cookies: JSONArray = JSONArray()) {
        answer.complete(JSONObject().put("url",url).put("cookies",cookies))
    }

    fun result(): JSONObject {
        if (login!!.finishCookies.isNotEmpty()) scope.launch {
            try {
                while (isActive && !answer.isDone) {
                    delay(450)
                    val rows = policy.export(read(policy.initial.toString()))
                    if (!rows.isEmpty) finish(policy.origin,rows)
                }
            } catch (e: Exception) {
                if (isActive) stop(e as? WebFailure ?: lost())
            }
        }
        return answer.await(240)
    }

    fun load() {
        if (!loading.compareAndSet(false,true)) busy()
        try {
            documentId = UUID.randomUUID().toString()
            invalidate()
            pageReady = CompletableFuture()
            crashed.set(false)
            current()
            send("navigate",policy.initial.toString(),html())
            pageReady.await(20)
        } finally { loading.set(false) }
    }

    private fun invalidate() {
        generation.incrementAndGet()
        calls.forEach { it.cancel() }
        pageReady.completeExceptionally(lost())
        reject(lost())
    }

    fun evaluate(script: String, values: JSONObject, global: Boolean): Any? {
        require(script.length <= 1_048_576 && values.length() <= 64)
        if (crashed.get()) throw lost()
        pageReady.await(20)
        val token = UUID.randomUUID().toString()
        val args = JSONObject.quote(values.toString())
        return request(token,if (visible) 600 else 45) {
            send("eval","window.codaEvaluate('$token',${JSONObject.quote(script)},JSON.parse($args),$global)")
        }
    }

    fun show(title: String?) {
        if (crashed.get()) throw lost()
        val token = UUID.randomUUID().toString()
        request(token,10) { send("show",title?.ifBlank { null } ?: policy.title,token) }
    }
    fun hide() { send("hide"); visible = false }
    fun cookies(): JSONArray {
        if (crashed.get()) throw lost()
        return policy.export(read(""))
    }

    private fun request(token: String, seconds: Long, start: () -> Unit): Any? {
        if (pending.size >= 16) busy()
        val reply = CompletableFuture<Any?>()
        pending[token] = reply
        return try {
            current()
            start()
            reply.await(seconds)
        } finally { pending.remove(token) }
    }

    private fun message(envelope: JSONObject) {
        if (envelope.optString("documentId") != documentId || crashed.get()) return
        val token = envelope.getString("id")
        require(token.length <= 64)
        when (val kind = envelope.getString("type")) {
            "ready" -> pageReady.complete(Unit)
            "ok", "error" -> if (!token.startsWith("jar-")) {
                val reply = pending.remove(token) ?: return
                if (kind == "ok") reply.complete(envelope.opt("data"))
                else reply.completeExceptionally(WebFailure("page-script","网页脚本执行失败"))
            }
            "fetch", "request" -> {
                val reply = JSONObject().put("id",token).put("documentId",documentId)
                if (!fetchLimit.tryAcquire()) {
                    send("reply",reply.put("error","busy").toString())
                    return
                }
                val epoch = generation.get()
                scope.launch {
                    try {
                        try {
                            reply.put("data",fetch(epoch,envelope.getJSONObject("data"),kind == "fetch"))
                        } catch (_: Exception) { reply.put("error","rejected") }
                        if (epoch == generation.get() && isActive) send("reply",reply.toString())
                    } catch (_: Exception) {
                        if (isActive) stop(lost())
                    } finally { fetchLimit.release() }
                }
            }
        }
    }

    private fun fetch(epoch: Long, data: JSONObject, bridge: Boolean): JSONObject {
        val request = policy.request(data,agent,bridge)
        val call = musicHttp.newCall(withCookies(request))
        calls.add(call)
        try {
            current(epoch)
            return call.execute().use { response ->
                current(epoch)
                val body = response.body.source().let {
                    require(!it.request(1_048_577))
                    it.readUtf8()
                }
                val headers = JSONObject()
                for (name in response.headers.names()) {
                    val key = name.lowercase()
                    if (key != "set-cookie" && key != "set-cookie2")
                        headers.put(key,response.headers.values(name).joinToString(", "))
                }
                Cookie.parseAll(request.url,response.headers).forEach { current(epoch); write(it) }
                JSONObject().put("url",request.url.toString()).put("status",response.code)
                    .put("body",body).put("headers",headers)
            }
        } finally { calls.remove(call) }
    }

    private fun asset(request: Request, epoch: Long, read: (Response) -> ByteArray): ByteArray {
        fun attempt(retry: Boolean): ByteArray? {
            val call = assetClient.newCall(request)
            calls.add(call)
            try {
                current(epoch)
                return call.execute().use { response ->
                    current(epoch)
                    if (retry && policy.retryScript(response)) null else read(response)
                }
            } finally { calls.remove(call) }
        }
        return attempt(true) ?: requireNotNull(attempt(false))
    }

    private fun resource(token: String, raw: String): Boolean {
        if (login != null || crashed.get()) return false
        val url = runCatching { policy.permitted(raw) }.getOrNull() ?: return false
        val epoch = generation.get()
        scope.launch(assets) {
            var type = "text/plain"
            var allowOrigin = false
            val content = try {
                current(epoch)
                val firstParty = url.originKey() == policy.origin
                val cors = !firstParty && token.startsWith("asset-cors-")
                val request = Request.Builder().url(url).header("User-Agent",agent)
                    .apply { if (cors) header("Origin", policy.origin) }
                    .header("Referer",policy.origin + "/").build()
                asset(if (firstParty) withCookies(request) else request, epoch) { response ->
                    require(response.isSuccessful)
                    allowOrigin = !firstParty && policy.allowsAnonymousAsset(response.headers)
                    val body = response.body
                    val mime = requireNotNull(body.contentType())
                    type = mime.type + "/" + mime.subtype
                    require(type.length <= 128 && type.all { it.code in 33..126 })
                    require(!body.source().request(4_194_305))
                    if (firstParty) Cookie.parseAll(url,response.headers).forEach { current(epoch); write(it) }
                    body.bytes()
                }
            } catch (_: Exception) { null }
            if (isActive && generation.get() == epoch &&
                !native.respondResource(key, token, type, content, allowOrigin)) stop(lost())
        }
        return true
    }

    private fun withCookies(request: Request): Request {
        val rows = read(request.url.toString())
        val count = rows.length()
        if (count == 0) return request
        val cookie = buildString {
            for (i in 0 until count) {
                val row = rows.getJSONObject(i)
                if (i > 0) append("; ")
                append(row.getString("name")).append('=').append(row.getString("value"))
            }
        }
        return if (cookie.isEmpty()) request else request.newBuilder().header("Cookie",cookie).build()
    }

    private fun read(url: String): JSONArray {
        val token = "jar-" + UUID.randomUUID()
        return request(token,10) { send("cookies",url,token) } as JSONArray
    }

    private fun write(cookie: Cookie) {
        val domain = if (cookie.hostOnly) cookie.domain else "." + cookie.domain
        current()
        if (!post("cookie",cookie.name,cookie.value,domain,cookie.path,
                if (cookie.secure) 1 else 0, if (cookie.httpOnly) 1 else 0,
                if (cookie.persistent) cookie.expiresAt.coerceAtLeast(1) else 0)) busy()
    }

    private fun send(op: String, a: String = "", b: String = "") {
        current()
        if (!post(op,a,b)) busy()
    }

    private fun current(epoch: Long = generation.get()) {
        failure.get()?.let { throw it }
        check()
        if (epoch != generation.get()) throw lost()
    }

    private fun reject(error: WebFailure) {
        pending.forEach { (token,promise) ->
            if (pending.remove(token,promise)) promise.completeExceptionally(error)
        }
    }

    private fun stop(error: WebFailure) {
        if (!failure.compareAndSet(null,error)) return
        ready.completeExceptionally(error)
        pageReady.completeExceptionally(error)
        answer.completeExceptionally(error)
        reject(error)
        calls.forEach { it.cancel() }
        scope.cancel()
        if (attached.get()) post("exit")
    }

    override fun close() = stop(WebFailure("cancelled","登录窗口已关闭"))

    private fun <T> CompletableFuture<T>.await(seconds: Long): T = try {
        get(seconds,TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw (e.cause as? WebFailure ?: lost())
    } catch (_: TimeoutException) {
        throw WebFailure("timeout","登录网页超时")
    }

    private fun clean(dir: Path) {
        // WebView2 child processes can hold handles briefly after controller.Close().
        repeat(12) {
            if (runCatching {
                Files.walk(dir).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                }
            }.isSuccess) return
            Thread.sleep(500)
        }
    }

    private fun busy(): Nothing = throw WebFailure("busy","登录页面正忙")
    private fun lost() = WebFailure("page-lost","登录页面已中断，请重新加载")
    private fun unsupported() = WebFailure("unsupported","请在设置中安装或更新 Microsoft Edge WebView2 运行时")
}

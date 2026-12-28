// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.originKey
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response

import org.apache.hc.core5.http.impl.EnglishReasonPhraseCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Own the redirect loop. A fresh, authorized hop is the only way to change the destination. */
internal class PluginHttp(
    private val cookies: PluginCookies,
    private val url: (String) -> HttpUrl,
    private val live: () -> Unit,
    private val targetIsLocal: (HttpUrl) -> Boolean = { false },
    private val consent: (Request, Boolean) -> Unit = { _, _ -> },
    private val client: ((HttpUrl, RequestBody?, () -> Unit) -> OkHttpClient)? = null,
) {
    private val active = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        active.forEach(::cancelCall)
    }

    private fun cancelCall(call: Call) {
        call.cancel()
        call.request().tag(PluginNetworkPolicy.RequestContext::class.java)?.closeSocket()
        (call.request().body as? PluginUpload)?.cancel()
    }

    fun check() {
        if (cancelled || Thread.currentThread().isInterrupted || CodaHostJob.cancellationReason() != null) cancelled()
        live()
    }

    fun execute(
        initial: Request, getBody: RequestBody?, useCookies: Boolean, redirect: String, timeout: Long,
        service: ServiceSpec? = null,
    ): JSONObject {
        val signer = service != null
        // An anonymous HTTP import must not read a domain cookie from HTTPS,
        // store an injected cookie, or opt into the jar after a redirect.
        val allowCookies = useCookies && initial.url.isHttps
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
        var current = initial
        var remainingBody = getBody
        var hop = 0
        while (hop <= 8) {
            check()
            // Finish and detach the previous call before a redirect can wait for user consent.
            if (hop > 0) url(current.url.toString())

            // A cookie jar is scoped to domains rather than origins. Do not reconstruct
            // credentials stripped by next() on a redirect to a different port or scheme.
            val request = if (allowCookies && current.header("Cookie") == null &&
                (hop == 0 || current.url.originKey() == initial.url.originKey())) {
                cookies.header(current.url)?.let { current.newBuilder().header("Cookie", it).build() } ?: current
            } else current
            consent(request, remainingBody != null)
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) expired()
            val body = remainingBody
            val connectMs = (remaining / 2).coerceIn(1L, 5_000L).toInt()
            val boundedRemaining = remaining.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
            var legacyRetryAfter: List<String>? = null
            var sharedCtx: PluginNetworkPolicy.RequestContext? = null
            val call = if (client == null) {
                val ctx = PluginNetworkPolicy.RequestContext(
                    url = request.url,
                    body = body,
                    check = {
                        check()
                        if (!request.url.isHttps || targetIsLocal(request.url)) {
                            url(request.url.toString())
                        }
                    },
                    connectMs = connectMs,
                    readWriteMs = boundedRemaining,
                )
                sharedCtx = ctx
                PluginNetworkPolicy.sharedCall(request, ctx)
            } else {
                val transport = client.invoke(request.url, body) {
                    check()
                    if (!request.url.isHttps || targetIsLocal(request.url)) {
                        url(request.url.toString())
                    }
                }.newBuilder()
                    .apply {
                        // Suppress OkHttp's automatic 408/503 follow-up but return the
                        // original status, body and Retry-After values to the script.
                        addNetworkInterceptor { chain ->
                            val response = chain.proceed(chain.request())
                            if (response.code == 408 || response.code == 503) {
                                legacyRetryAfter = response.headers("Retry-After")
                                response.newBuilder().header("Retry-After", "1").build()
                            } else response
                        }
                    }
                    .callTimeout(remaining, TimeUnit.MILLISECONDS)
                    .readTimeout(remaining, TimeUnit.MILLISECONDS)
                    .writeTimeout(remaining, TimeUnit.MILLISECONDS)
                    .connectTimeout(connectMs.toLong(), TimeUnit.MILLISECONDS)
                    .build()
                transport.newCall(request)
            }

            val cancellation = CodaHostJob.attach { cancelCall(call) }
            active.add(call)
            try {
                check()
                val reply = call.execute()
                reply.use { raw ->
                    val retryAfter = sharedCtx?.retryAfter ?: legacyRetryAfter
                    val response = retryAfter?.let { values ->
                        raw.newBuilder().removeHeader("Retry-After").apply {
                            values.forEach { addHeader("Retry-After", it) }
                        }.build()
                    } ?: raw

                    check()
                    if (System.nanoTime() >= deadline) expired()
                    if (call.isCanceled()) cancelled()
                    val location = response.header("Location")
                    if (allowCookies) cookies.receive(request.url, response.headers("Set-Cookie"))
                    if (signer) PluginSignerRoute.checkStatus(response.code, request.header("Authorization") != null)
                    if (response.code !in REDIRECT_CODES || location == null || redirect == "manual") {
                        val result = response.json(hop != 0, service)
                        check()
                        if (System.nanoTime() >= deadline) expired()
                        if (call.isCanceled()) cancelled()
                        return result
                    }
                    if (redirect == "error" || hop == 8) fail()
                    if (response.code == 303) remainingBody = null
                    current = next(current, remainingBody, response.code, location)
                    hop++
                }
            } catch (failure: IOException) {
                check()
                if (failure is PluginFailure) throw failure
                if (System.nanoTime() >= deadline || failure is InterruptedIOException) expired()
                if (call.isCanceled()) cancelled()
                throw PluginFailure("network", "插件网络请求失败")
            } finally {
                active.remove(call)
                cancellation.close()
            }
        }
        fail()
    }

    private fun next(request: Request, getBody: RequestBody?, status: Int, location: String): Request {
        if ('\\' in location || location.any { it.code < 32 }) fail()
        val target = request.url.resolve(location) ?: fail()
        val previous = request.url
        if (previous.isHttps && !target.isHttps) denyPlugin("不允许从 HTTPS 降级到 HTTP")
        val sameOrigin = previous.host == target.host && previous.port == target.port && previous.scheme == target.scheme
        val convert = status == 303 && request.method != "HEAD" || status in 301..302 && request.method == "POST"
        // Do not replay uploads or other side effects. A GET body is scoped to its original origin.
        if (!convert && request.method !in setOf("GET", "HEAD") || getBody != null && !sameOrigin) fail()
        val result = request.newBuilder().url(target)
        if (convert) result.get()
        for (header in request.headers.names()) {
            val key = header.lowercase()
            if ((!sameOrigin && key !in SAFE_FORWARD) || (convert && key.startsWith("content-"))) result.removeHeader(header)
        }
        return result.build()
    }

    private fun Response.json(redirected: Boolean, service: ServiceSpec?): JSONObject {
        val signer = service != null
        val raw = body.source().let {
            if (it.request(MAX_RESPONSE + 1)) throw PluginFailure("network", "插件网络响应过大")
            it.readByteArray()
        }
        val bytes = if (service != null) PluginSignerRoute.result(service, raw, request) else raw
        val fields = JSONObject()
        val pairs = JSONArray()
        for (name in headers.names()) {
            val key = name.lowercase()
            if (signer || !request.url.isHttps && key == "set-cookie") continue
            val values = headers(name)
            // Set-Cookie is not a comma list (Expires alone can contain a comma).
            fields.put(key, if (key == "set-cookie") values.firstOrNull() else values.joinToString(", "))
            if (key == "set-cookie") values.forEach { line ->
                val pair = line.substringBefore(';').trim()
                if (pair.indexOf('=') > 0) pairs.put(pair)
            }
        }
        if (signer) fields.put("content-type", "application/json; charset=utf-8")
        val reason = message.takeUnless { signer }.orEmpty().ifEmpty {
            if (code in 100..599) EnglishReasonPhraseCatalog.INSTANCE.getReason(code, Locale.US).orEmpty() else ""
        }
        return JSONObject().put("status", code).put("statusText", reason)
            .put("url", service?.route?.toString() ?: request.url.toString())
            .put("redirected", redirected).put("headers", fields).put("setCookies", pairs)
            .put("body", Base64.getEncoder().encodeToString(bytes))
    }

    private companion object {
        const val MAX_RESPONSE = 8L * 1024 * 1024
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val SAFE_FORWARD = setOf("user-agent", "accept", "accept-language", "range")
        fun expired(): Nothing = throw PluginFailure("timeout", "插件网络请求超时")
        fun cancelled(): Nothing = throw PluginFailure("cancelled", "插件请求已取消")
        fun fail(): Nothing = throw PluginFailure("network", "插件网络请求失败")
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal val anonymousHttpHeaders = setOf("accept", "user-agent", "range", "accept-language")

/** Called on bridge workers, never on the JS thread. Each activation owns its HTTP calls and jar. */
internal class PluginNetwork(
    val access: PluginAccess,
    private val authenticating: Boolean = false,
    client: ((HttpUrl, RequestBody?, () -> Unit) -> okhttp3.OkHttpClient)? = null,
) {
    private val cookies = PluginCookies(access::readCookies, access::writeCookies, ::cookieHost)
    private val http = PluginHttp(cookies, ::url, access::check, consent = { request, extra ->
        if (!request.url.isHttps && (extra || access.account != null || authenticating ||
            request.method != "GET" && request.method != "HEAD" || request.headers.names().any { it.lowercase() !in anonymousHttpHeaders }))
            denyPlugin("HTTP 仅支持匿名读取")
    }, client = client)
    fun cancel() = http.cancel()

    fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? {
        try {
            access.check()
            access.requirePermission("net")
            return when (method) {
                "cookies.list", "cookies.set", "cookies.remove" -> cookies.call(method, args)
                "net.fetch", "net.upload" -> fetch(args, method == "net.upload", progress)
                else -> throw PluginFailure("unsupported", "不支持的插件网络操作")
            }.also { access.check() }
        } catch (error: PluginFailure) {
            throw error
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw PluginFailure("cancelled", "插件请求已取消")
        } catch (e: org.json.JSONException) {
            throw PluginFailure("invalid-argument", "插件网络参数无效")
        } catch (e: IllegalArgumentException) {
            throw PluginFailure("invalid-argument", "插件网络参数无效")
        } catch (e: Exception) {
            // Exception messages from HTTP, parsers and storage can include URLs and credentials.
            throw PluginFailure("host-error", "插件宿主未能处理请求")
        }
    }

    private fun url(raw: String): HttpUrl {
        return PluginNetworkPolicy.url(raw, access::allowsHost, access.hosts, grants = access.grants,
            reviewHttp = { target ->
                checkService(target)
                access.requestHttp(target)
            }).also(::checkService)
    }

    private fun checkService(target: HttpUrl) {
        if (access.manifest.services.any { it.reserves(target) }) denyPlugin("签名请求不能通过普通网络或重定向发送")
    }

    private fun cookieHost(host: String): Boolean = try {
        url(HttpUrl.Builder().scheme("https").host(host).build().toString()).host == host
    } catch (_: Exception) { false }

    private fun fetch(args: JSONArray, upload: Boolean, progress: (Long, Long) -> Unit): JSONObject {
        val options = args.getJSONObject(0)
        val raw = options.getString("url")
        val timeout = options.optLong("timeout", 0).takeIf { it > 0 }
            ?.coerceAtMost(if (upload) 1_800_000L else 60_000L) ?: if (upload) 1_800_000L else 20_000L
        val bytes = if (upload || args.isNull(1)) null else Base64.getDecoder().decode(args.getString(1))
        val spec = access.manifest.services.firstOrNull { raw == it.route.toString() }
        if (spec != null) {
            require(!upload && bytes != null)
            return PluginSignerRoute.exchange(access, spec, options, bytes, timeout) { request, remaining ->
                http.execute(request, null, false, "error", remaining, service = spec)
            }
        }
        var verb = options.getString("method").uppercase()
        // Never ask about a request we cannot send. Recheck the built request on every hop.
        if (raw.startsWith("http://", ignoreCase = true) && (upload || bytes != null ||
            access.account != null || authenticating || verb !in setOf("GET", "HEAD") ||
            options.optJSONObject("headers")?.keySet()?.any { it.lowercase() !in anonymousHttpHeaders } == true))
            denyPlugin("HTTP 仅支持匿名读取")
        val target = url(raw)
        require(verb in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"))
        val body: RequestBody? = when {
            upload -> {
                access.requirePermission("files.pick")
                if (verb == "GET") verb = "POST"
                PluginUpload(access.file(options.getString("file")), options.optLong("offset", 0),
                    options.optLong("length", -1), http::check, progress)
            }
            bytes != null -> bytes.toRequestBody()
            verb in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody()
            else -> null
        }
        val request = requestBuilder(options, target).method(verb, if (verb == "GET") null else body).build()
        return http.execute(request, body.takeIf { verb == "GET" }, options.optBoolean("cookies", true),
            options.optString("redirect", "follow"), timeout)
    }

    private fun requestBuilder(options: JSONObject, target: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(target)
            .header("User-Agent", options.opt("userAgent") as? String ?: DEFAULT_AGENT)
        options.optJSONObject("headers")?.let { headers ->
            for (item in headers.keys()) {
                val key = item as String
                if (!scriptHeaderAllowed(key)) continue
                builder.header(key, headers.getString(key))
            }
        }
        return builder
    }

    private companion object {
        val DEFAULT_AGENT = coda.core.Product.userAgent
    }
}

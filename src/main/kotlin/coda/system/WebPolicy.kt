// SPDX-License-Identifier: AGPL-3.0-or-later
// Based on FeoEarth/CodaAndroid PluginWebPolicy and PluginPageTransport.
package coda.system

import coda.network.coversHost
import coda.network.originKey
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class WebFailure(val code: String, message: String) : Exception(message)

internal fun closed(): Nothing = throw WebFailure("cancelled", "登录窗口已关闭")
internal fun denied(): Nothing = throw WebFailure("permission-denied", "网页地址未获授权")
internal fun String.safeLabel() = filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(100)

internal class WebPolicy(
    private val hosts: Set<String>,
    private val reserved: (HttpUrl) -> Boolean,
    options: JSONObject,
    val login: LoginDestination? = null,
) {
    fun permitted(raw: String): HttpUrl {
        val url = browserUrl(raw)
        if (!hosts.coversHost(url.host) || reserved(url)) denied()
        return url
    }

    val initial = permitted(options.getString("url"))
    val origin = initial.originKey()
    // Only expose the document's own origin when the asset server expressly allows it.
    fun allowsAnonymousAsset(headers: okhttp3.Headers): Boolean =
        headers.values("Access-Control-Allow-Origin").singleOrNull()?.let { it == "*" || it == origin } == true

    fun retryScript(response: Response): Boolean = with(response) {
        request.method == "GET" && request.url.originKey() != origin && request.header("Cookie") == null &&
            request.url.encodedPath.endsWith(".js", ignoreCase = true) && header("Retry-After") == null &&
            code in setOf(502, 503, 504)
    }

    val title = options.optString("title").safeLabel().ifEmpty { "登录验证" }
    val agent = agent(options)
    private val prefixes = login?.declarations?.filterNot(login.callback::declared)?.map(::permitted).orEmpty()
    val fetchHosts = buildSet {
        if (login != null || options.isNull("fetchHosts")) return@buildSet
        val list = options.getJSONArray("fetchHosts")
        require(list.length() <= 16)
        repeat(list.length()) {
            val host = list.getString(it).lowercase()
            val target = permitted(if (host.startsWith("https://")) host else "https://$host")
            require(host == target.host || host.removeSuffix("/") == target.originKey())
            add(target.host)
        }
    }

    private fun agent(data: JSONObject) = (data.opt("userAgent") as? String).orEmpty().also {
        require(it.length <= 512 && it.all { c -> c.code in 32..126 })
    }

    fun reached(raw: String): Boolean {
        if (login == null) return false
        if (login.callback.complete(raw)) return true
        val target = browserUrl(raw)
        return prefixes.any {
            it.host == target.host && target.encodedPath.startsWith(it.encodedPath) &&
                (it.encodedQuery == null || target.encodedQuery?.startsWith(it.encodedQuery!!) == true) &&
                (it.encodedFragment == null || target.encodedFragment?.startsWith(it.encodedFragment!!) == true)
        }
    }

    val seeds = buildList {
        if (login == null || options.isNull("cookies")) return@buildList
        val rows = options.getJSONArray("cookies")
        require(rows.length() <= 128)
        repeat(rows.length()) {
            val item = rows.getJSONObject(it)
            val domain = item.optString("domain", initial.host).trimStart('.').lowercase()
            if (domain != initial.host && !initial.host.endsWith(".$domain")) denied()
            val target = permitted("https://$domain/")
            require(target.host == domain)
            val cookie = Cookie.Builder().domain(domain).name(item.getString("name")).value(item.getString("value"))
                .path(item.optString("path", "/")).secure().build()
            require(cookie.name.isNotEmpty() && cookie.name.none { c -> c <= ' ' || c in ";=," })
            require(cookie.toString().length <= 4096 && (cookie.value + cookie.path).none { c -> c.isISOControl() || c == ';' })
            add(cookie)
        }
    }

    /** A login may visit external identity providers. Only the requested cookie
     * names applicable to the initial address may leave that browser. */
    fun export(rows: JSONArray): JSONArray {
        val result = JSONArray()
        val seen = mutableSetOf<String>()
        repeat(rows.length()) {
            val row = rows.getJSONObject(it)
            val domain = row.getString("domain").trimStart('.').lowercase()
            val name = row.getString("name")
            if (!hosts.coversHost(domain) || reserved(initial.newBuilder().host(domain).build())) return@repeat
            if (login != null && (name !in login.finishCookies || row.getString("value").isEmpty() ||
                    domain != initial.host && !initial.host.endsWith(".$domain") || !seen.add(name))) return@repeat
            result.put(row.put("domain",domain))
        }
        return result
    }

    fun request(data: JSONObject, browserAgent: String, bridge: Boolean): Request {
        val url = permitted(data.getString("url"))
        if (url.host !in fetchHosts && (bridge || url.host != initial.host) || url.fragment != null) denied()
        val method = data.optString("method", "GET").uppercase()
        require(method == "GET" || method == "POST" || !bridge && method == "HEAD")
        val body = if (method == "POST") (data.opt("body") as? String).orEmpty().toRequestBody() else null
        val builder = Request.Builder().url(url).method(method,body)
            .header("Origin",origin).header("Referer","$origin/").header("User-Agent",agent(data).ifEmpty { browserAgent })
        data.optJSONObject("headers")?.let { fields ->
            require(fields.length() <= 64)
            for (name in fields.keySet()) {
                val key = name.lowercase()
                if (key in setOf("accept","accept-language","content-type") ||
                    key.startsWith("x-") && !key.startsWith("x-forwarded") && key != "x-http-method-override")
                    builder.header(name,fields.getString(name))
            }
        }
        return builder.build()
    }
}

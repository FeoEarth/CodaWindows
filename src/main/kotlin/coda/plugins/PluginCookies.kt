// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import okhttp3.Cookie
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/**
 * The backing store is bound to one plugin and login scope. Never use Android's WebView jar
 * or the application's HTTP client. Reload under the lock so parallel responses merge.
 */
internal class PluginCookies(
    private val read: () -> JSONArray,
    private val write: (JSONArray) -> Unit,
    private val allowed: (String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Synchronized
    fun call(method: String, args: JSONArray): Any? {
        val (all, pruned) = snapshotWithExpiry()
        var mutated = pruned
        when (method) {
            "cookies.list" -> {
                if (all.isEmpty()) return JSONArray()
                val domain = (args.opt(0) as? String)?.let(::domain)
                val result = JSONArray()
                for (cookie in all) {
                    if (domain == null || cookie.domain == domain || cookie.domain.endsWith(".$domain") || domain.endsWith("." + cookie.domain)) {
                        result.put(json(cookie, false))
                    }
                }
                return result
            }
            "cookies.set" -> {
                val input = args.getJSONObject(0)
                val host = domain(input.getString("domain"))
                val cookie = Cookie.Builder().name(input.getString("name")).value(input.opt("value")?.toString().orEmpty())
                    .domain(host).path(input.optString("path", "/")).apply {
                        if (!input.isNull("expires")) expiresAt(input.getLong("expires"))
                    }.build()
                require(cookie.name.isNotEmpty() && cookie.name.none { it <= ' ' || it in ";=," })
                require(cookie.value.none { it.code < 32 || it.code == 127 || it == ';' })
                if (put(all, cookie)) mutated = true
            }
            "cookies.remove" -> {
                val name = args.opt(0) as? String
                val domain = (args.opt(1) as? String)?.let(::domain)
                if (all.removeAll { (name == null || it.name == name) && (domain == null || it.domain == domain) }) {
                    mutated = true
                }
            }
            else -> throw PluginFailure("unsupported", "不支持的 Cookie 操作")
        }
        if (mutated) save(all)
        return null
    }

    private fun domain(raw: String): String {
        val domain = raw.trim('.').lowercase()
        if (domain.isBlank() || !allowed(domain)) throw PluginFailure("permission-denied", "插件无权访问此域的 Cookie")
        return domain
    }

    @Synchronized
    fun header(url: HttpUrl): String? {
        val all = snapshot()
        if (all.isEmpty()) return null
        val matched = ArrayList<Cookie>(minOf(all.size, 8))
        for (cookie in all) {
            if (cookie.matches(url)) matched.add(cookie)
        }
        if (matched.isEmpty()) return null
        if (matched.size > 1) matched.sortByDescending { it.path.length }
        return buildString {
            for (i in matched.indices) {
                if (i > 0) append("; ")
                append(matched[i].name).append('=').append(matched[i].value)
            }
        }
    }

    @Synchronized
    fun receive(url: HttpUrl, headers: List<String>) {
        if (headers.isEmpty()) return
        val (all, pruned) = snapshotWithExpiry()
        var mutated = pruned
        for (line in headers) {
            val cookie = Cookie.parse(url, line) ?: continue
            if (allowed(cookie.domain) && put(all, cookie)) mutated = true
        }
        if (mutated) save(all)
    }

    private fun put(all: MutableList<Cookie>, cookie: Cookie): Boolean {
        val keep = cookie.expiresAt > now() && cookie.toString().length <= 8192
        val existingIdx = all.indexOfFirst { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
        if (existingIdx >= 0) {
            val existing = all[existingIdx]
            if (keep && existing == cookie && existingIdx >= all.size - 256) return false
            all.removeAt(existingIdx)
            if (keep) all.add(cookie)
            return true
        }
        if (!keep) return false
        all.add(cookie)
        return true
    }

    private fun snapshot(): MutableList<Cookie> = snapshotWithExpiry().first

    private fun snapshotWithExpiry(): Pair<MutableList<Cookie>, Boolean> {
        val data = read()
        val length = data.length()
        if (length == 0) return mutableListOf<Cookie>() to false
        val result = ArrayList<Cookie>(length)
        var dropped = false
        val currentMs = now()
        for (i in 0 until length) {
            val item = data.optJSONObject(i) ?: continue
            val host = item.opt("domain") as? String ?: continue
            if (!allowed(host)) continue
            // A single malformed persisted entry must not poison every subsequent
            // fetch. Never suppress a vault read error or broaden the domain.
            val cookie = try {
                Cookie.Builder().name(item.getString("name")).value(item.getString("value"))
                    .path(item.getString("path")).apply {
                        if (item.optBoolean("hostOnly")) hostOnlyDomain(host) else domain(host)
                        if (item.optBoolean("secure")) secure()
                        if (item.optBoolean("httpOnly")) httpOnly()
                        if (!item.isNull("expires")) expiresAt(item.getLong("expires"))
                    }.build()
            } catch (_: org.json.JSONException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (cookie.expiresAt > currentMs) result.add(cookie) else dropped = true
        }
        return result to dropped
    }

    private fun save(all: List<Cookie>) {
        // Stay within the encrypted cookie section quota, evicting oldest entries first.
        var remaining = 500 * 1024
        val entries = mutableListOf<JSONObject>()
        for (cookie in all.asReversed().take(256)) {
            val item = json(cookie, true)
            remaining -= item.toString().toByteArray().size + 1
            if (remaining < 0) break
            entries.add(item)
        }
        write(JSONArray(entries.asReversed()))
    }

    private fun json(cookie: Cookie, internal: Boolean) = JSONObject()
        .put("name", cookie.name).put("value", cookie.value).put("domain", cookie.domain).put("path", cookie.path)
        .apply {
            if (cookie.persistent) put("expires", cookie.expiresAt)
            if (internal) put("hostOnly", cookie.hostOnly).put("secure", cookie.secure).put("httpOnly", cookie.httpOnly)
        }
}

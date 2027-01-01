// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.Locale

private const val internetSettings = """Software\Microsoft\Windows\CurrentVersion\Internet Settings"""

private val cachedBypassMatchers = java.util.concurrent.ConcurrentHashMap<String, List<(String) -> Boolean>>()

private fun compileBypassRules(scheme: String, bypass: String): List<(String) -> Boolean> {
    if (bypass.isBlank()) return emptyList()
    val key = "$scheme\u0000$bypass"
    cachedBypassMatchers[key]?.let { return it }
    val defaultPort = if (scheme == "https") ":443" else ":80"
    val matchers: List<(String) -> Boolean> = bypass.split(';').mapNotNull { rule ->
        val pattern = rule.trim().lowercase(Locale.ROOT).removePrefix("$scheme://").removeSuffix(defaultPort)
        if (pattern.isEmpty()) null
        else if ('*' !in pattern) {
            val eq: (String) -> Boolean = { host -> host == pattern }
            eq
        } else {
            val regex = Regex(pattern.split('*').joinToString(".*") { Regex.escape(it) })
            val matches: (String) -> Boolean = { host -> regex.matches(host) }
            matches
        }
    }
    if (cachedBypassMatchers.size > 32) cachedBypassMatchers.clear()
    cachedBypassMatchers[key] = matchers
    return matchers
}

internal fun parseProxyEndpoint(raw: String, defaultType: Proxy.Type = Proxy.Type.HTTP): Proxy? {
    val trimmed = raw.trim().removeSuffix("/")
    if (trimmed.isEmpty()) return null
    val (type, hostPort) = when {
        trimmed.startsWith("socks5h://", ignoreCase = true) -> Proxy.Type.SOCKS to trimmed.substring(10)
        trimmed.startsWith("socks5://", ignoreCase = true) -> Proxy.Type.SOCKS to trimmed.substring(9)
        trimmed.startsWith("socks4://", ignoreCase = true) -> Proxy.Type.SOCKS to trimmed.substring(9)
        trimmed.startsWith("socks://", ignoreCase = true) -> Proxy.Type.SOCKS to trimmed.substring(8)
        trimmed.startsWith("http://", ignoreCase = true) -> Proxy.Type.HTTP to trimmed.substring(7)
        "://" in trimmed -> return null
        else -> defaultType to trimmed
    }
    val authority = hostPort.trim().removeSuffix("/")
    val endpoint = runCatching { URI("http://$authority") }.getOrNull() ?: return null
    if (endpoint.host == null || endpoint.port !in 1..65535 || endpoint.rawUserInfo != null ||
        endpoint.rawPath.isNotEmpty() || endpoint.rawQuery != null || endpoint.rawFragment != null) return null
    val proxyHost = endpoint.host.removeSurrounding("[", "]")
    return Proxy(type, InetSocketAddress.createUnresolved(proxyHost, endpoint.port))
}

// Windows manual proxy only. Never evaluate a PAC script or read proxy credentials.
internal fun manualProxy(scheme: String, host: String, servers: String, bypass: String): Proxy? {
    val proto = scheme.lowercase(Locale.ROOT)
    if (proto != "https" && proto != "http") return null
    val normalizedHost = host.lowercase(Locale.ROOT)
    if (compileBypassRules(proto, bypass).any { it(normalizedHost) }) return null
    if ('=' !in servers) return parseProxyEndpoint(servers)
    val entries = servers.split(';').mapNotNull { part ->
        val eq = part.indexOf('=')
        if (eq <= 0) null else part.substring(0, eq).trim().lowercase(Locale.ROOT) to part.substring(eq + 1)
    }
    entries.firstOrNull { it.first == proto }?.let { return parseProxyEndpoint(it.second, Proxy.Type.HTTP) }
    entries.firstOrNull { it.first == "socks" }?.let { return parseProxyEndpoint(it.second, Proxy.Type.SOCKS) }
    return null
}

internal fun manualHttpsProxy(host: String, servers: String, bypass: String): Proxy? =
    manualProxy("https", host, servers, bypass)

// Non-Windows development hosts often use HTTPS_PROXY / HTTP_PROXY / ALL_PROXY.
// Never read credentials from the URI or consult a plugin.
internal fun environmentProxy(scheme: String, host: String, server: String?, exclusions: String?): Proxy? {
    val proto = scheme.lowercase(Locale.ROOT)
    if (proto != "https" && proto != "http") return null
    val endpoint = server?.trim()?.removeSuffix("/")?.takeIf { it.isNotEmpty() } ?: return null
    if ('=' in endpoint || ';' in endpoint) return null
    val domain = host.lowercase(Locale.ROOT)
    val defaultPort = if (proto == "https") ":443" else ":80"
    if (exclusions.orEmpty().split(',').any { item ->
            val rule = item.trim().lowercase(Locale.ROOT).removeSuffix(defaultPort).removePrefix("*.").removePrefix(".")
            rule == "*" || rule.isNotEmpty() && (domain == rule || domain.endsWith(".$rule"))
        }) return null
    return parseProxyEndpoint(endpoint)
}

internal fun environmentHttpsProxy(host: String, server: String?, exclusions: String?): Proxy? =
    environmentProxy("https", host, server, exclusions)

// Pass only the authorized scheme and DNS name to proxy selection. No query,
// signed path, session data, or plugin-selected proxy configuration is involved.
internal fun systemProxy(scheme: String, host: String): Proxy? = runCatching {
    val proto = scheme.lowercase(Locale.ROOT)
    if (proto != "https" && proto != "http") return@runCatching null
    if (!Platform.isWindows()) {
        val hasJvmProxy = !System.getProperty("$proto.proxyHost").isNullOrBlank() ||
            !System.getProperty("socksProxyHost").isNullOrBlank()
        if (hasJvmProxy) {
            val origin = URI(proto, null, host, -1, "/", null, null)
            return@runCatching ProxySelector.getDefault()?.select(origin)?.firstOrNull()
                ?.takeIf { it.type() == Proxy.Type.HTTP || it.type() == Proxy.Type.SOCKS }
        }
        val env = when (proto) {
            "https" -> System.getenv("https_proxy") ?: System.getenv("HTTPS_PROXY")
            else -> System.getenv("http_proxy") ?: System.getenv("HTTP_PROXY")
        } ?: System.getenv("all_proxy") ?: System.getenv("ALL_PROXY")
        return@runCatching environmentProxy(proto, host, env, System.getenv("no_proxy") ?: System.getenv("NO_PROXY"))
    }
    val user = WinReg.HKEY_CURRENT_USER
    if (Advapi32Util.registryGetIntValue(user, internetSettings, "ProxyEnable") != 1) return@runCatching null
    val servers = Advapi32Util.registryGetStringValue(user, internetSettings, "ProxyServer")
    val bypass = if (Advapi32Util.registryValueExists(user, internetSettings, "ProxyOverride"))
        Advapi32Util.registryGetStringValue(user, internetSettings, "ProxyOverride") else ""
    manualProxy(proto, host, servers, bypass)
}.getOrNull()

internal fun systemHttpsProxy(host: String): Proxy? = systemProxy("https", host)

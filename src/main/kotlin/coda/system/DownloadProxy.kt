// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

private const val internetSettings = """Software\Microsoft\Windows\CurrentVersion\Internet Settings"""

private val cachedBypassMatchers = java.util.concurrent.ConcurrentHashMap<String, List<(String) -> Boolean>>()

private fun compileBypassRules(bypass: String): List<(String) -> Boolean> {
    if (bypass.isBlank()) return emptyList()
    cachedBypassMatchers[bypass]?.let { return it }
    val matchers: List<(String) -> Boolean> = bypass.split(';').mapNotNull { rule ->
        val pattern = rule.trim().lowercase().removePrefix("https://").removeSuffix(":443")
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
    cachedBypassMatchers[bypass] = matchers
    return matchers
}

// Windows manual proxy only. Never evaluate a PAC script or read proxy credentials.
internal fun manualHttpsProxy(host: String, servers: String, bypass: String): Proxy? {
    val normalizedHost = host.lowercase()
    if (compileBypassRules(bypass).any { it(normalizedHost) }) return null
    val value = if ('=' !in servers) servers else servers.split(';')
        .firstOrNull { it.substringBefore('=').trim().equals("https", true) }?.substringAfter('=') ?: return null
    val target = value.trim().removePrefix("http://")
    val endpoint = runCatching { URI("http://$target") }.getOrNull() ?: return null
    if (endpoint.host == null || endpoint.port !in 1..65535 || endpoint.rawUserInfo != null ||
        endpoint.rawPath.isNotEmpty() || endpoint.rawQuery != null || endpoint.rawFragment != null) return null
    return Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(endpoint.host, endpoint.port))
}

// Non-Windows development hosts often have only HTTPS_PROXY. Never read
// credentials from the URI, use HTTP_PROXY for HTTPS or consult a plugin.
internal fun environmentHttpsProxy(host: String, server: String?, exclusions: String?): Proxy? {
    val endpoint = server?.trim()?.removeSuffix("/")?.takeIf { it.isNotEmpty() } ?: return null
    if ('=' in endpoint || ';' in endpoint) return null
    val domain = host.lowercase()
    if (exclusions.orEmpty().split(',').any { item ->
            val rule = item.trim().lowercase().removeSuffix(":443").removePrefix("*.").removePrefix(".")
            rule == "*" || rule.isNotEmpty() && (domain == rule || domain.endsWith(".$rule"))
        }) return null
    return manualHttpsProxy(host, endpoint, "")
}

// Pass only the authorized DNS name to proxy selection. No query, signed
// path, session data, or plugin-selected proxy configuration is involved.
internal fun systemHttpsProxy(host: String): Proxy? = runCatching {
    if (!Platform.isWindows()) {
        if (!System.getProperty("https.proxyHost").isNullOrBlank()) {
            val origin = URI("https", null, host, -1, "/", null, null)
            return@runCatching ProxySelector.getDefault()?.select(origin)?.firstOrNull()?.takeIf { it.type() == Proxy.Type.HTTP }
        }
        return@runCatching environmentHttpsProxy(host, System.getenv("https_proxy") ?: System.getenv("HTTPS_PROXY"),
            System.getenv("no_proxy") ?: System.getenv("NO_PROXY"))
    }
    val user = WinReg.HKEY_CURRENT_USER
    if (Advapi32Util.registryGetIntValue(user, internetSettings, "ProxyEnable") != 1) return@runCatching null
    val servers = Advapi32Util.registryGetStringValue(user, internetSettings, "ProxyServer")
    val bypass = if (Advapi32Util.registryValueExists(user, internetSettings, "ProxyOverride"))
        Advapi32Util.registryGetStringValue(user, internetSettings, "ProxyOverride") else ""
    manualHttpsProxy(host, servers, bypass)
}.getOrNull()

// Package downloads are a different trust boundary from authorized music
// requests. Only the existing raw GitHub origin is eligible here.
internal fun githubDownloadProxy(address: URI): Proxy? {
    if (address.scheme != "https" || !address.host.equals("raw.githubusercontent.com", true) ||
        address.port !in setOf(-1, 443) || address.rawUserInfo != null) return null
    return systemHttpsProxy(address.host)
}

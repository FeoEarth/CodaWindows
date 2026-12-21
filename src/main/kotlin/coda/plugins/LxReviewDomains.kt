// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.parseNetworkAddress
// Only inspect the authority of a quoted HTTPS literal. A path may contain JS
// interpolation, but the hostname must be complete and static. Never evaluate JS.
private val lxLiteral = Regex("""(["'`])([Hh][Tt][Tt][Pp][Ss]://[a-zA-Z0-9.-]{3,253}(?::443)?)(?=[/?#]|\1)""")

private fun lxHttpsDomain(value: String): String? {
    if (!value.startsWith("https://", ignoreCase = true) || value.any { it.isWhitespace() }) return null
    val authority = value.drop(8).takeWhile { it !in "/?#" }
    val host = authority.removeSuffix(":443").lowercase()
    if (authority.any { it.code > 127 } || !SourceAddresses.domain(host)) return null
    val url = parseNetworkAddress(value) ?: return null
    return host.takeIf { url.isHttps && url.port == 443 && url.host == host }
}

internal fun lxSuggestedDomains(source: String): List<String> =
    lxLiteral.findAll(source).take(128).mapNotNull { lxHttpsDomain(it.groupValues[2]) }
        .distinct().take(6).toList()

internal class LxDomainInput(raw: String) {
    // A comma in a URL path or query must never introduce another grant (even "*").
    private val entries = raw.lineSequence().flatMap { line ->
        if ("://" in line) sequenceOf(line) else line.splitToSequence(',', '，')
    }.map { it.trim() }.filter { it.isNotEmpty() }.map { entry ->
        if ("://" in entry) lxHttpsDomain(entry) ?: entry else entry.lowercase()
    }.toCollection(linkedSetOf())

    operator fun contains(domain: String) = domain in entries

    fun toggle(domain: String, checked: Boolean): String =
        (if (checked) entries + domain else entries - domain).joinToString("\n")

    fun validate(): Set<String> {
        require(entries.isNotEmpty()) { "请勾选或填写至少一个公网域名" }
        require(entries.size <= 256) { "最多允许 256 个域名" }
        require(entries.all { it == "*" || SourceAddresses.domain(it.removePrefix("*.")) }) {
            "请填写公网域名，或单独一行粘贴不含账号密码的 HTTPS 链接（默认端口 443）"
        }
        return entries
    }
}

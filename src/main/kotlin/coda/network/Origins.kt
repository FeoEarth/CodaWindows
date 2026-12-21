// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun HttpUrl.originKey() =
    newBuilder()
        .encodedPath("/")
        .query(null)
        .fragment(null)
        .build()
        .toString()
        .removeSuffix("/")

/** Bare names and bracketed IPv6 default to HTTP, including port 80. Display the canonical
 * result before saving. Paths, fragments and query parameters never enter the permission store. */
internal fun networkOrigin(
    input: String,
    defaultScheme: String = "http",
): HttpUrl? =
    parseNetworkAddress(input, defaultScheme)
        ?.newBuilder()
        ?.encodedPath("/")
        ?.query(null)
        ?.fragment(null)
        ?.build()

internal fun parseNetworkAddress(
    input: String,
    defaultScheme: String? = null,
): HttpUrl? {
    val raw = if (defaultScheme == null) input else input.trim()
    if (raw.isEmpty() || defaultScheme != null && raw.length > 16384 ||
        raw.any { it.isISOControl() || it == '\\' }
    ) {
        return null
    }
    val first = raw.takeWhile { it !in "/?#" }
    val full =
        when {
            first.endsWith(':') && raw.startsWith("$first//") -> raw
            defaultScheme == null -> return null
            first.count { it == ':' } > 1 && !first.startsWith("[") ->
                "$defaultScheme://[$first]" + raw.drop(first.length)
            else -> "$defaultScheme://$raw"
        }
    val authority = full.substringAfter("://").takeWhile { it !in "/?#" }
    if (authority.isEmpty() || authority.endsWith(':') || authority.any { it in "@%* " }) return null
    // OkHttp also accepts a leading '+' in ports. Only accept decimal digits.
    val port = authority.substringAfterLast(']').substringAfterLast(':', "")
    if (port.any { it !in '0'..'9' }) return null
    val url = full.toHttpUrlOrNull() ?: return null
    if (!SourceAddresses.validHost(url.host)) return null
    return url
}

internal fun Set<String>.coversHost(host: String) =
    host in this ||
        (
            SourceAddresses.literal(host) == null &&
                any {
                    it == "*" ||
                        it.startsWith("*.") &&
                        (
                            host.length == it.length - 2 && host.regionMatches(0, it, 2, host.length) ||
                                host.length > it.length - 1 && host.regionMatches(host.length - (it.length - 1), it, 1, it.length - 1)
                            )
                }
            )

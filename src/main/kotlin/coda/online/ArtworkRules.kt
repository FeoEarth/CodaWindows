// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.network.SourceAddresses
import coda.network.parseNetworkAddress
import coda.plugins.*
import okhttp3.HttpUrl

// Host image rendering only. Never pass these rules to PluginHost, audio or script HTTP.
// Pin the entire unpacked package, not an untrusted manifest name or version.
private data class DisplayRule(
    val digests: Set<String>, val source: String, val api: String, val images: Regex,
    val grant: String = api, val path: String = "/",
)

private val displayRules = listOf(
    // GJY1026 / meizijiu-18 bodian 1.0.1 and 1.0.2 index.js cover(): single-level Kuwo
    // image hosts over TLS. Include only the numbered image servers, never API hosts.
    DisplayRule(setOf("cebc7423cfbd1274d53ee79add8bef47106690d17280e1f1faebc18505d6b6ec",
        "fb4a8bbf54c80b183a04a4e1b0081306f251dcc1ce3933e7bf6ced149518fbd0"),
        "bodian", "bd-api.kuwo.cn", Regex("""img[0-9]{1,2}\.kuwo\.cn""")),
    // qishui 1.1.1 imageURL() and KNOWN_CHARTS use p3, public url_cover.urls also lists p6.
    DisplayRule(setOf("6e72190e6bf96eec5a428945b2b1c7f9e2b43a2fab7dc8afd0c2cf7be0d5c130"),
        "qishui", "api.qishui.com", Regex("""p[36]-luna\.douyinpic\.com"""), "*.qishui.com", "/img/"),
)

internal fun displayOrigin(digest: String, source: String, grants: PluginGrants, url: HttpUrl): Boolean {
    if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
        url.fragment != null || "net" !in grants.permissions || grants.addresses.entry(url)?.publicAccess == false) return false
    return displayRules.any { rule ->
        digest in rule.digests && rule.source == source && rule.grant in grants.hosts &&
            grants.addresses["https://${rule.api}"]?.publicAccess != false && rule.images.matches(url.host) &&
            url.encodedPath.startsWith(rule.path)
    }
}

// Coda Android SongComments.commentAvatar / CodaScreen.coverUrl and
// Coda 1e8deb6 Models.resizedImageURL. Keep opaque query fields in their original order.
internal fun artworkUrl(raw: String?): HttpUrl? {
    val text = raw?.trim()?.takeIf { it.length in 1..16384 } ?: return null
    val url = parseNetworkAddress(if (text.startsWith("//")) "https:$text" else text) ?: return null
    if (url.fragment != null || !SourceAddresses.domain(url.host) || SourceAddresses.localName(url.host)) return null
    return if (url.isHttps) url else url.newBuilder().scheme("https").apply {
        if (url.port == 80) port(443)
    }.build()
}

internal fun HttpUrl.sizedArtwork(): HttpUrl = when {
    host.endsWith(".music.126.net") -> newBuilder().setQueryParameter("param","960y960").build()
    host.endsWith(".kugou.com") || host == "kugou.com" ->
        newBuilder().encodedPath(encodedPath.replace("%7Bsize%7D","800",ignoreCase = true)).build()
    else -> this
}

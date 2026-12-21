// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid (AGPL-3.0-or-later).
package coda.system

import coda.network.SourceAddresses
import coda.network.parseNetworkAddress
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Only validate the launch envelope here. No host grants, DNS, requests or credentials
 * are shared with the browser. The original URL, including PKCE fields, is opened verbatim. */
internal fun browserUrl(raw: String): HttpUrl {
    val url = raw.takeIf { it.length <= MAX_CALLBACK_LENGTH && it.none(Char::isWhitespace) }
        ?.let { parseNetworkAddress(it) }
    if (url == null || url.port != 443 || !url.isHttps || !(SourceAddresses.domain(url.host) ||
            SourceAddresses.literal(url.host)?.let(SourceAddresses::publicAddress) == true))
        throw WebFailure("invalid-argument", "请使用有效的 HTTPS 登录地址")
    return url
}

internal class LoginDestination(options: JSONObject) {
    val raw = options.getString("url")
    val initial = browserUrl(raw)
    private val finish = options.optJSONObject("finish") ?: options.optJSONObject("finishWhen") ?: JSONObject()
    private fun list(key: String): List<String> = when (val value = finish.opt(key)) {
        is String -> listOf(value)
        is JSONArray -> {
            require(value.length() <= 64)
            List(value.length()) { value.getString(it) }
        }
        else -> emptyList()
    }.filter { it.isNotBlank() }
    val finishCookies = list("cookie").toSet()
    val declarations = list("urlPrefix")
    // Never let a manual challenge act as a substitute for a declared OAuth state or cookie.
    val confirmationLabel = (finish.opt("button") as? String)?.trim()
        ?.takeIf { declarations.isEmpty() && finishCookies.isEmpty() && it.isNotEmpty() }
        ?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        ?.take(80)?.takeIf(String::isNotBlank)
    val confirmButton get() = confirmationLabel != null
    val callback = WebSessionCallback(initial, declarations)
    val browserTarget = callback.externalTarget?.takeIf {
        finishCookies.isEmpty() && (options.optJSONArray("cookies")?.length() ?: 0) == 0 &&
            options.optString("userAgent").isBlank()
    }
    init {
        require(confirmButton || finishCookies.isNotEmpty() || declarations.isNotEmpty())
        require(finishCookies.all { name -> name.length <= 128 && name.all { it in '!'..'~' && it !in "=;," } })
    }
}

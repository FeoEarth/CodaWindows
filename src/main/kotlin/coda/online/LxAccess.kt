// SPDX-License-Identifier: AGPL-3.0-or-later
// Per-source policy follows Coda Android, LxNetworkPolicy and SourceAccess.
package coda.online

import coda.network.SourceAddresses
import coda.network.coversHost
import coda.network.originKey
import coda.network.parseNetworkAddress
import coda.plugins.*
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** Explicit host entries are legacy user grants. A first-use decision covers just one origin. */
internal data class LxAccess(
    val mode: LxAccessMode,
    val hosts: Set<String> = emptySet(),
    val approved: Set<String> = emptySet(),
    val denied: Set<String> = emptySet(),
    val offlineStartup: Boolean = false,
    val askHttp: Boolean = false,
) {
    init {
        require(hosts.size <= 256 && hosts.all { SourceAddresses.domain(it.removePrefix("*.")) })
        require(!askHttp || online)
        require(mode == LxAccessMode.Strict || hosts.isEmpty() && approved.all { it.startsWith("http://") })
        require(askHttp || approved.none { it.startsWith("http://") })
        require(approved.size + denied.size <= 256 && approved.none { it in denied })
        require((approved + denied).all { origin ->
            val url = parseNetworkAddress(origin)
            url != null && SourceAddresses.domain(url.host) && origin == url.originKey()
        })
    }

    val online get() = mode != LxAccessMode.Offline
    val displayHosts get() = if (mode == LxAccessMode.Public) setOf("*") else hosts

    // null means the user has not decided yet. Never ask about an unsafe address.
    fun decision(target: HttpUrl): Boolean? {
        val origin = target.originKey()
        return when {
            !online || !SourceAddresses.domain(target.host) || origin in denied -> false
            // Neither a wildcard nor an existing HTTPS decision grants cleartext access.
            !target.isHttps -> when {
                !askHttp -> false
                origin in approved -> true
                else -> null
            }
            mode == LxAccessMode.Public || hosts.coversHost(target.host) || origin in approved -> true
            else -> null
        }
    }

    fun remember(origin: String, allow: Boolean) =
        if (allow) copy(approved = approved + origin) else copy(denied = denied + origin)

    fun write(row: JSONObject): JSONObject = row.put("access", mode.name)
        .put("offlineStartup",offlineStartup)
        // Never give older clients broader access when they cannot enforce a denied origin.
        .put("hosts", JSONArray(if (denied.isEmpty()) displayHosts.toList() else emptyList<String>()))
        .put("grantedHosts", JSONArray(hosts.toList()))
        .put("allowedOrigins", JSONArray(approved.filter { it.startsWith("https://") }))
        .put("deniedOrigins", JSONArray(denied.filter { it.startsWith("https://") }))
        .put("askHttp", askHttp)
        .put("allowedHttp", JSONArray(approved.filter { it.startsWith("http://") }))
        .put("deniedHttp", JSONArray(denied.filter { it.startsWith("http://") }))

    companion object {
        val offline = LxAccess(LxAccessMode.Offline)
        fun from(row: JSONObject): LxAccess {
            fun entries(key: String) = row.getJSONArray(key).map { it as String }.toSet()
            if (!row.has("access")) {
                val legacy = entries("hosts")
                return when {
                    "*" in legacy -> LxAccess(LxAccessMode.Public)
                    legacy.isEmpty() -> offline
                    else -> LxAccess(LxAccessMode.Strict, legacy)
                }
            }
            fun origins(key: String, scheme: String) = entries(key).also { values ->
                require(values.all { it.startsWith("$scheme://") })
            }
            fun http(key: String) = if (row.has(key)) origins(key, "http") else emptySet()
            return LxAccess(LxAccessMode.valueOf(row.getString("access")), entries("grantedHosts"),
                origins("allowedOrigins", "https") + http("allowedHttp"),
                origins("deniedOrigins", "https") + http("deniedHttp"),
                row.optBoolean("offlineStartup"), row.optBoolean("askHttp"))
        }
        fun reviewed(choice: LxChoice, previous: LxAccess, same: Boolean, listedHttp: Set<String> = emptySet()): LxAccess {
            val strict = choice.mode == LxAccessMode.Strict
            val askHttp = choice.askHttp && choice.mode != LxAccessMode.Offline
            val retained = if (!same || choice.resetApproved) emptySet() else previous.approved.filterTo(mutableSetOf()) {
                if (it.startsWith("http://")) askHttp else strict
            }
            val approved = when {
                !askHttp || choice.allowListedHttp == null -> retained
                choice.allowListedHttp -> retained + (listedHttp - previous.denied)
                else -> retained - listedHttp
            }
            return LxAccess(choice.mode,
                if (strict) choice.hosts.toSet() else emptySet(),
                approved,
                if (strict && choice.resetDenied) emptySet() else previous.denied,
                choice.offlineStartup, askHttp)
        }
    }
}

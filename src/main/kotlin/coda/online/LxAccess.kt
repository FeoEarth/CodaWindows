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

/** Explicit host entries are legacy user grants. HTTP trust is separate from HTTPS host grants. */
internal data class LxAccess(
    val mode: LxAccessMode,
    val hosts: Set<String> = emptySet(),
    val approved: Set<String> = emptySet(),
    val denied: Set<String> = emptySet(),
    val offlineStartup: Boolean = false,
    val httpMode: HttpMode = HttpMode.Blocked,
) {
    init {
        require(hosts.size <= 256 && hosts.all { SourceAddresses.domain(it.removePrefix("*.")) })
        require(httpMode == HttpMode.Blocked || online)
        require(mode == LxAccessMode.Strict || hosts.isEmpty() && approved.all { it.startsWith("http://") })
        require(httpMode != HttpMode.Blocked || approved.none { it.startsWith("http://") })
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
                httpMode == HttpMode.Blocked -> false
                httpMode == HttpMode.Public || origin in approved -> true
                else -> null
            }
            mode == LxAccessMode.Public || hosts.coversHost(target.host) || origin in approved -> true
            else -> null
        }
    }

    fun remember(origin: String, choice: AddressChoice) = when (choice) {
        AddressChoice.Allow -> copy(approved = approved + origin)
        AddressChoice.Deny -> copy(denied = denied + origin)
        AddressChoice.PublicHttps -> {
            require(mode == LxAccessMode.Strict && origin.startsWith("https://"))
            copy(mode = LxAccessMode.Public, hosts = emptySet(), approved = approved.filterTo(mutableSetOf()) { it.startsWith("http://") })
        }
        AddressChoice.PublicHttp -> {
            require(httpMode == HttpMode.Ask && origin.startsWith("http://"))
            copy(httpMode = HttpMode.Public)
        }
    }

    fun write(row: JSONObject): JSONObject = row.put("access", mode.name)
        .put("offlineStartup",offlineStartup)
        // Never give older clients broader access when they cannot enforce a denied origin.
        .put("hosts", JSONArray(if (denied.isEmpty()) displayHosts.toList() else emptyList<String>()))
        .put("grantedHosts", JSONArray(hosts.toList()))
        .put("allowedOrigins", JSONArray(approved.filter { it.startsWith("https://") }))
        .put("deniedOrigins", JSONArray(denied.filter { it.startsWith("https://") }))
        .put("askHttp", httpMode != HttpMode.Blocked)
        .put("httpMode", httpMode.name)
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
                row.optBoolean("offlineStartup"), when (row.opt("httpMode")) {
                    HttpMode.Public.name -> HttpMode.Public
                    HttpMode.Ask.name -> HttpMode.Ask
                    null -> if (row.optBoolean("askHttp")) HttpMode.Ask else HttpMode.Blocked
                    else -> HttpMode.Blocked
                })
        }
        fun reviewed(choice: LxChoice, previous: LxAccess, same: Boolean, listedHttp: Set<String> = emptySet()): LxAccess {
            val strict = choice.mode == LxAccessMode.Strict
            val http = if (choice.mode == LxAccessMode.Offline) HttpMode.Blocked else choice.httpMode
            val retained = if (!same || choice.resetApproved) emptySet() else previous.approved.filterTo(mutableSetOf()) {
                if (it.startsWith("http://")) http != HttpMode.Blocked else strict
            }
            val approved = when {
                http != HttpMode.Ask || choice.allowListedHttp == null -> retained
                choice.allowListedHttp -> retained + (listedHttp - previous.denied)
                else -> retained - listedHttp
            }
            val denied = when {
                choice.mode == LxAccessMode.Offline -> previous.denied
                choice.resetDenied -> emptySet()
                else -> previous.denied - choice.forget
            }
            return LxAccess(choice.mode,
                if (strict) choice.hosts.toSet() else emptySet(),
                approved - choice.forget, denied,
                choice.offlineStartup, http)
        }
    }
}

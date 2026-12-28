// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.coversHost
import coda.network.networkOrigin
import coda.network.originKey
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/** One origin. A null attribute inherits the caller's existing scope. False is a remembered refusal.
 * A private DNS name is pinned to one user-reviewed literal, never to its next DNS answer. */
internal data class AddressGrant(
    val origin: String,
    val publicAccess: Boolean? = null,
    val localIp: String? = null,
    val cleartext: Boolean? = null,
    val audio: Boolean? = null,
    val credentials: Boolean = false,
) {
    val target = requireNotNull(networkOrigin(origin))
    init {
        require(target.originKey() == origin)
        require(!target.isHttps || cleartext == null && !credentials)
        require(!credentials || cleartext == true)
        require(localIp == null || publicAccess != true)
        require(localIp == null || SourceAddresses.privateLiteral(localIp) != null &&
            (SourceAddresses.literal(target.host) == null || target.host == localIp))
        require(publicAccess != true || !SourceAddresses.localName(target.host))
    }

    fun encode() = JSONObject().put("origin", origin).put("public", publicAccess).put("local", localIp)
        .put("http", cleartext).put("audio", audio).put("credentials", credentials)

    companion object {
        fun allow(url: HttpUrl, audio: Boolean? = null): AddressGrant {
            val privateIp = SourceAddresses.privateLiteral(url.host)
            return AddressGrant(url.originKey(), publicAccess = !SourceAddresses.localName(url.host),
                localIp = url.host.takeIf { privateIp != null }, cleartext = true.takeUnless { url.isHttps }, audio = audio)
        }

        fun deny(origin: String) = AddressGrant(origin, publicAccess = false, audio = false)
    }
}

internal typealias AddressBook = Map<String, AddressGrant>

internal fun AddressBook.legacyHttpMode() = if (values.any { it.cleartext == true }) HttpMode.Ask else HttpMode.Blocked

internal fun AddressBook.encodeAddresses() = JSONArray(values.map(AddressGrant::encode))

internal fun JSONArray.readAddresses(): AddressBook = objects().map { row ->
    AddressGrant(row.getString("origin"), row.opt("public") as? Boolean, row.opt("local") as? String,
        row.opt("http") as? Boolean, row.opt("audio") as? Boolean, row.optBoolean("credentials"))
}.associateBy { it.origin }

internal fun AddressBook.changed(grant: AddressGrant) = this + (grant.origin to grant)

// Revoking a source or plugin must never discard explicit refusals. A removed pin cannot
// fall back to a public DNS answer, even after the parent permission is enabled again.
internal fun AddressBook.refusals(): AddressBook = buildMap {
    for ((origin, grant) in this@refusals) {
        if (grant.publicAccess == false || grant.localIp != null) put(origin, AddressGrant.deny(origin))
        else if (grant.cleartext == false || grant.audio == false) put(origin, AddressGrant(origin,
            cleartext = false.takeIf { grant.cleartext == false }, audio = false.takeIf { grant.audio == false }))
    }
}

internal fun AddressBook.entry(url: HttpUrl): AddressGrant? = if (isEmpty()) null else get(url.originKey())

/** Only legacy, verified host names, never wildcards, IP addresses or new ports. */
internal fun migratePluginAddresses(hosts: Set<String>, api: Set<String>, media: Set<String>): AddressBook = buildMap {
    for (host in api + media) {
        val url = networkOrigin(host) ?: continue
        if (url.host != host || url.port != 80 || !SourceAddresses.domain(host)) continue
        val http = true.takeIf { host in api && hosts.coversHost(host) }
        val audio = true.takeIf { host in media }
        if (http != null || audio != null) put(url.originKey(), AddressGrant(url.originKey(), publicAccess = http, cleartext = http ?: audio, audio = audio))
    }
}

internal fun PluginGrants.decideHttp(origin: String, media: Boolean, choice: AddressChoice): PluginGrants {
    require(httpMode == HttpMode.Ask && origin.startsWith("http://"))
    require(choice != AddressChoice.PublicHttps)
    if (choice == AddressChoice.PublicHttp) return copy(httpMode = HttpMode.Public)
    require(origin in addresses || addresses.keys.count { it.startsWith("http://") } < 256) {
        "HTTP 地址记录已满，请在插件权限中清理"
    }
    val rule = addresses[origin] ?: AddressGrant(origin)
    val next = when {
        choice == AddressChoice.Deny -> AddressGrant.deny(origin)
        media -> rule.copy(cleartext = true, audio = true)
        else -> rule.copy(cleartext = true, publicAccess = true)
    }
    return copy(addresses = addresses.changed(next))
}

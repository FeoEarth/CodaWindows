// SPDX-License-Identifier: AGPL-3.0-or-later
// AccountSyncSource and LoginTransfer, FeoEarth/CodaAndroid.
// SyncedAccount and SyncedCollection, Coda v0.1.7.
package coda.library

import coda.core.Account
import org.json.JSONObject

private val providerID = Regex("[a-z0-9._-]{1,64}")
private val deviceOnly = setOf(
    "devicebindingkey", "devicekey", "deviceprivatekey", "privatekey", "signingkey",
    "signertoken", "signingservicetoken", "networkgrants", "pkceverifier", "codeverifier",
    "password", "passphrase", "clientsecret", "privatekeypem",
)

internal val Account.syncID get() = "$sourceId:$id"

private fun validAccount(provider: String, user: String) = providerID.matches(provider) &&
    user.isNotBlank() && user != "0" && user.length <= 512 &&
    user.none { it.isISOControl() || it.category == CharCategory.FORMAT }

/** Normalize the legacy Swift variant that omits userid in its [String: String] dictionary. */
internal object SyncedAccountCodec {
    fun fields(data: JSONObject, id: String, outbound: Boolean): JSONObject {
        require(data.length() in 1..2048)
        val result = JSONObject()
        var material = false
        for (name in data.keySet()) {
            require(name.isNotBlank() && name.none(Char::isISOControl))
            val normalized = name.lowercase().filter(Char::isLetterOrDigit)
            if (normalized in deviceOnly) {
                require(outbound)
                continue
            }
            val value = data.get(name) as? String ?: error("无效的登录数据")
            if (normalized == "userid") require(value == id || name == "userid" && value.isEmpty())
            else if (value.isNotBlank()) material = true
            result.put(name, value)
        }
        require(material)
        result.put("userid", id)
        require(result.length() <= 2048 && result.toString().toByteArray().size <= 512 * 1024)
        return result
    }

    fun encode(account: Account, credentials: JSONObject): JSONObject {
        require(validAccount(account.sourceId, account.id))
        return JSONObject().put("provider", account.sourceId).put("userID", account.id)
            .put("nickname", account.name).put("avatarURL", account.avatar.publicArt())
            .put("credentials", fields(credentials, account.id, true))
    }

    fun decode(key: String, value: JSONObject): Account {
        val provider = value.getString("provider")
        val id = value.getString("userID")
        require(validAccount(provider, id) && key == "$provider:$id")
        val name = value.getString("nickname")
        require(name.length <= 1024)
        val avatar = if (value.isNull("avatarURL")) null else value.getString("avatarURL").publicArt()
        fields(value.getJSONObject("credentials"), id, false)
        return Account(provider, id, name, avatar)
    }

    fun digest(value: JSONObject): String =
        syncDigest(fields(value.getJSONObject("credentials"), value.getString("userID"), false))
}

/** UI retains identity hints and a change detector, never the credential document. */
internal class AccountReview(
    val location: String, val destination: String, val fingerprint: String,
    val published: List<Account>, val offered: List<Account>,
)

/** Short-lived, scoped to one operation under the library sync mutex. */
internal class AccountExchange(private val files: SyncRepository, destination: String, location: String) {
    private class Entry(val revision: SettingRevision, val account: Account?, val value: JSONObject?)
    private val latest = sortedMapOf<String, Entry>()
    private var own = JSONObject()
    val review: AccountReview

    init {
        val records = files.records(SyncDomain.Accounts)
        // Missing or damaged peers can hide a newer revocation. Require a complete view.
        require(files.failures == 0)
        val published = mutableListOf<Account>()
        val revisions = JSONObject()
        for (record in records) {
            val stamp = requireNotNull(SettingRevision.decode(record.getJSONObject("revision")))
            revisions.put(stamp.deviceID, syncDigest(record))
            if (record.isNull("payload")) continue
            val entries = record.getJSONObject("payload").getJSONObject("entries")
            val isOwn = stamp.deviceID == files.deviceID
            if (isOwn) own = entries
            require(entries.length() <= 2048)
            for (id in entries.keySet()) {
                require(validAccount(id.substringBefore(':'), id.substringAfter(':', "")))
                val row = entries.getJSONObject(id)
                val revision = requireNotNull(SettingRevision.decode(row.getJSONObject("revision")))
                files.observe(revision)
                val value = if (row.isNull("value")) null else row.getJSONObject("value")
                val account = value?.let { SyncedAccountCodec.decode(id, it) }
                if (isOwn && account != null) published.add(account)
                val prev = latest[id]
                if (prev != null && revision == prev.revision) {
                    // Replicas may refresh display metadata without revising credentials.
                    require(value?.let(SyncedAccountCodec::digest) == prev.value?.let(SyncedAccountCodec::digest))
                }
                if (prev == null || revision > prev.revision) latest[id] = Entry(revision, account, value)
            }
        }
        review = AccountReview(location, destination, syncDigest(revisions), published.sortedBy { it.syncID },
            latest.values.mapNotNull { it.account })
    }

    fun publish(account: Account, raw: JSONObject) {
        val value = SyncedAccountCodec.encode(account, raw)
        val latestEntry = latest[account.syncID]
        val revision = if (latestEntry?.value != null &&
            SyncedAccountCodec.digest(latestEntry.value) == SyncedAccountCodec.digest(value))
            latestEntry.revision else files.nextRevision()
        val row = JSONObject().put("revision", revision.encode()).put("value", value)
        if (own.optJSONObject(account.syncID)?.similar(row) == true) return
        own.put(account.syncID, row)
        files.publish(SyncDomain.Accounts, JSONObject().put("entries", own))
    }

    fun withdraw(account: Account) {
        require(account in review.published)
        // Only remove the caller's replica. Publishing an entry tombstone could sign peers out.
        own.remove(account.syncID)
        files.publish(SyncDomain.Accounts, JSONObject().put("entries", own))
    }

    suspend fun receive(account: Account, accept: suspend (Account, JSONObject) -> Unit) {
        val item = requireNotNull(latest[account.syncID])
        require(item.account == account)
        val credentials = requireNotNull(item.value).getJSONObject("credentials")
        files.checkActive()
        accept(account, SyncedAccountCodec.fields(credentials, account.id, false))
    }
}

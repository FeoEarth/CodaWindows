// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 MusicAccountManager.LoginTransfer and Coda Android plugins/LoginTransfer.kt.
package coda.library

import coda.core.Account
import org.json.JSONArray
import org.json.JSONParserConfiguration
import org.json.JSONObject

/** Parse the complete untrusted document before letting the user select a recipient. */
internal object LoginTransfer {
    private const val LIMIT = 5_000_000
    private val membershipLabels = setOf("会员状态未知", "非会员", "汽水会员", "波点会员", "波点大会员", "音乐包",
        "黑胶VIP", "黑胶SVIP", "绿钻", "豪华绿钻", "超级会员", "VIP会员", "豪华VIP", "超级VIP")

    fun encode(accounts: List<Account>, export: (Account) -> JSONObject): String {
        require(accounts.size in 1..100 && accounts.distinctBy { it.syncID }.size == accounts.size)
        val rows = JSONArray()
        var remaining = LIMIT
        for (item in accounts) {
            val row = SyncedAccountCodec.encode(item, export(item)).put("id", item.syncID)
            remaining -= row.toString().toByteArray().size
            require(remaining > 0)
            rows.put(row)
        }
        return JSONObject().put("format", "coda-login").put("version", 1).put("accounts", rows)
            .toString().also { require(it.toByteArray().size <= LIMIT) }
    }

    class Document internal constructor(val accounts: List<Account>, private val fields: Map<String, JSONObject>) {
        fun credentials(account: Account): JSONObject {
            require(account in accounts)
            return fields.getValue(account.syncID)
        }
    }

    fun decode(text: String): Document = try {
        require(text.length <= LIMIT && text.toByteArray().size <= LIMIT)
        val doc = JSONObject(text, JSONParserConfiguration().withStrictMode().withMaxNestingDepth(4))
        require(doc.opt("format") == "coda-login" && doc.opt("version") == 1)
        val rows = doc.getJSONArray("accounts")
        require(rows.length() in 1..100)
        val fields = mutableMapOf<String, JSONObject>()
        val accounts = List(rows.length()) { n ->
            val row = rows.getJSONObject(n)
            val key = row.getString("id")
            val account = SyncedAccountCodec.decode(key, row)
            if (!row.isNull("membership")) {
                val member = row.getJSONObject("membership")
                require(member.getString("membership") in membershipLabels && member.get("checkedAt") is Number)
            }
            require(key !in fields)
            fields[key] = SyncedAccountCodec.fields(row.getJSONObject("credentials"), account.id, false)
            account
        }
        Document(accounts, fields)
    } catch (_: Exception) {
        // Never expose a JSON exception quoting credentials to the screen or diagnostic log.
        throw IllegalArgumentException("剪贴板中的 Coda 登录数据无效或版本不兼容")
    }
}

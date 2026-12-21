// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.Account
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject

/** Pin the plugin reviewed by the user until credentials have been validated. */
internal class LoginSharing(
    private val gateway: Gateway,
) {
    fun export(account: Account): JSONObject = gateway.host.exportLogin(account.sourceId, account.id)

    fun recipient(account: Account): Recipient {
        val owner = gateway.owner(account.sourceId)
        return Recipient(owner.id) { fields ->
            runInterruptible(Dispatchers.IO) {
                gateway.host.importLogin(
                    account.sourceId,
                    account.id,
                    account.name,
                    account.avatar,
                    fields.toString(),
                    owner,
                )
            }
            gateway.changed(listOf(account.sourceId))
        }
    }

    class Recipient(
        val pluginId: String,
        val receive: suspend (JSONObject) -> Unit,
    )
}

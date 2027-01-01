// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Account
import kotlin.test.*
import org.json.JSONObject

class LoginTransferTest {
    @Test fun iphoneAccountAndArrayPreserveCredentialTextAndRejectMixedInput() {
        val space = '\u00a0'
        val token = "one\"$space two"
        val row = JSONObject().put("avatarURL", "https://images.example.org/a")
            .put("userID", "007").put("nickname", "听众").put("provider", "demo")
            .put("credentials", JSONObject().put("token", token))
        val text = row.toString(2).replace("\":", "\"$space:")
        for (input in listOf("\uFEFF$text", "[$text]", row.put("id", "demo:007").toString())) {
            val decoded = LoginTransfer.decode(input)
            val account = decoded.accounts.single()
            assertEquals("demo:007", account.syncID)
            assertEquals(token, decoded.credentials(account).getString("token"))
        }
        for (bad in listOf("[$text,$text]", "[$text]{}", "$text{}", row.put("id","demo:8").toString(),
            row.put("id","demo:007").put("format","unknown").toString(),
            text.replace("token", "privateKey"), text.replace("token", "userid"))) {
            assertFailsWith<IllegalArgumentException> { LoginTransfer.decode(bad) }
        }
    }

    @Test fun macV1AndUntrustedClipboard() {
        val legacy = """{"format":"coda-login","version":1,"accounts":[{"provider":"demo","userID":"007","id":"demo:007","nickname":"听众","credentials":{"token":"secret-test"}}]}"""
        val user = Account("demo","007","听众",null)
        val doc = LoginTransfer.decode(legacy)
        assertEquals(user,doc.accounts.single())
        assertEquals("007",doc.credentials(user).getString("userid"))
        val text = LoginTransfer.encode(doc.accounts) { doc.credentials(it).put("deviceKey","local") }
        assertFalse(text.contains("deviceKey"))
        assertEquals("secret-test",LoginTransfer.decode(text).credentials(user).getString("token"))
        val row = JSONObject(legacy).getJSONArray("accounts").getJSONObject(0)
        for (bad in listOf(legacy+"{}", legacy.replace("demo:007","demo:7"), legacy.replace("token","privateKey"),
            legacy.replace("token","userid"),legacy.replace("\"format\":","\"format\":null,\"format\":"),
            legacy.replace("]}"," ,$row]}"),legacy.replace("1,","2,"))) {
            assertFalse(assertFailsWith<IllegalArgumentException> { LoginTransfer.decode(bad) }.message.orEmpty().contains("secret-test"))
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Account
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.*

class AccountExchangeTest {
    private val root = Files.createTempDirectory("AccountExchange")
    private val user = Account("test.dynamic", "007", "Music", null)
    private fun library(name: String) = DesktopLibrary(root.resolve(name), root) { _, _, _ -> error("offline") }
    @AfterTest fun clear() { root.toFile().deleteRecursively() }

    // SyncedAccountCodecTest.swiftDigestRestoresMissingUseridAndIgnoresDisplayMetadata
    // and rejectsMismatchedIdentitiesAndDeviceOnlyFieldsBeforeValidation from Android.
    @Test fun swiftLegacyCredentials() {
        fun apple() = JSONObject().put("provider", "test.dynamic").put("userID", "007")
            .put("nickname", "Music").put("credentials", JSONObject().put("session", "sample/path"))
        val input = apple()
        assertEquals(user, SyncedAccountCodec.decode(user.syncID, input))
        val digest = sha256("""{"session":"sample\/path","userid":"007"}""")
        assertEquals(digest, SyncedAccountCodec.digest(input))
        input.put("nickname", "changed").getJSONObject("credentials").put("userid", "007")
        assertEquals(digest, SyncedAccountCodec.digest(input))
        assertFails { SyncedAccountCodec.decode("other:007", input) }
        for ((bad, field) in listOf("userid" to "7", "token" to 123, "devicePrivateKey" to "invalid")) {
            val wrong = apple()
            wrong.getJSONObject("credentials").put(bad, field)
            assertFails { SyncedAccountCodec.decode(user.syncID, wrong) }
        }
    }

    @Test fun explicitPerAccountConsentNoAutomaticImportOrPersistedSecret() = runBlocking<Unit> {
        library("a").use { a ->
            library("b").use { b ->
                var exports = 0
                var imports = 0
                a.accounts = { listOf(user) }
                a.exportAccount = {
                    exports++
                    JSONObject().put("session", "synthetic-value").put("signerToken","excluded")
                        .put("networkGrants","excluded").put("deviceBindingKey","excluded")
                }
                b.importAccount = { received, fields ->
                    assertEquals(user, received)
                    assertEquals(setOf("session","userid"), fields.keySet())
                    assertEquals("007", fields.getString("userid"))
                    assertEquals("synthetic-value", fields.getString("session"))
                    imports++
                }
                val dir = root.toString()
                a.sync(dir)
                val id = JSONObject(Files.readString(root.resolve("a/device.json"))).getString("device")
                val document = root.resolve("Coda/Devices/$id/accounts.json")
                assertFalse(Files.exists(document))
                val snapshot = a.reviewAccounts(a.accountDestination())
                assertEquals(0, exports)
                a.publishAccount(snapshot, user)
                val contents = Files.readString(document)
                assertFalse("excluded" in contents)
                assertTrue("synthetic-value" in contents)
                assertEquals(1, exports)
                a.sync(dir)
                b.sync(dir)
                assertEquals(1, exports)
                val review = b.reviewAccounts(b.accountDestination())
                assertEquals(0, imports)
                assertEquals(user, review.offered.single())
                b.receiveAccount(review, user)
                assertEquals(1, imports)
                b.accounts = { listOf(user) }
                assertFails { b.receiveAccount(review, user) }
                b.accounts = { emptyList() }
                for (name in listOf("a", "b")) {
                    assertFalse("synthetic-value" in Files.readString(root.resolve("$name/catalog.json")))
                }
                val current = a.reviewAccounts(a.accountDestination())
                a.publishAccount(current, user)
                assertEquals(contents, Files.readString(document))
                a.withdrawAccount(current, user)
                assertFalse("synthetic-value" in Files.readString(document))
                assertFails { b.receiveAccount(review, user) }
                assertEquals(1, imports)
                assertTrue(b.reviewAccounts(b.accountDestination()).offered.isEmpty())
            }
        }
    }

    @Test fun scopeChangeAndTombstoneInvalidateConsent() = runBlocking<Unit> {
        library("win").use { win ->
            win.sync(root.toString())
            val device = uuid()
            val folder = Files.createDirectory(root.resolve("Coda/Devices/$device"))
            val value = SyncedAccountCodec.encode(user, JSONObject().put("token","only-fixture"))
            val row = JSONObject().put("value", value).put("revision", SettingRevision(1, device).encode())
            val record = JSONObject().put("schemaVersion", 1).put("deviceName", "sample").put("updatedAt", 700000000)
                .put("revision", SettingRevision(2, device).encode())
                .put("payload", JSONObject().put("entries", JSONObject().put(user.syncID, row)))
            val doc = folder.resolve("accounts.json")
            Files.writeString(doc,record.toString())
            val review = win.reviewAccounts(win.accountDestination())
            win.importAccount = { _, _ -> error("only-fixture") }
            assertFalse("only-fixture" in assertFails { win.receiveAccount(review, user) }.toString())
            row.remove("value")
            row.put("revision",SettingRevision(3,device).encode())
            record.put("revision",SettingRevision(4,device).encode())
            Files.writeString(doc,record.toString())
            assertTrue(win.reviewAccounts(win.accountDestination()).offered.isEmpty())
            assertFails { win.receiveAccount(review, user) }
            win.sync(Files.createDirectory(root.resolve("another")).toString())
            assertFails { win.reviewAccounts(review.destination) }
        }
    }
}

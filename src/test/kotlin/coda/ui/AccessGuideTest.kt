// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.accessHelp
import coda.core.*
import coda.plugins.PluginFailure
import java.nio.file.AccessDeniedException
import kotlin.test.*

class AccessGuideTest {
    private val source = Source("music","音乐","bundle",setOf("webLogin","getAudioSource"))
    private val declared = ExtensionSource("音乐",setOf("auth@1","playback.audio@1","search@1"),null,
        null,emptyList(),null,source.id,null,emptySet(),null)
    private val details = ExtensionDetails(true,null,null,"digest",null,"local",setOf("secrets","net","ui.web"),
        emptySet(),emptyList(),true,true,emptySet(),mapOf(source.id to declared),emptyMap())
    private val music = Extension("bundle","音乐","1",true,details.declaredPermissions,emptySet(),
        listOf(source.id),false,false,details = details)

    @Test fun onlyKnownCodesCanOfferHelp() {
        val unsafe = "signer-permission http://example.org/private"
        for (failure in listOf(IllegalStateException(unsafe),AccessDeniedException(unsafe),
            PluginFailure("no-stream",unsafe),PluginFailure("signer-unavailable",unsafe),
            PluginFailure("network",unsafe),PluginFailure("account-new",unsafe))) {
            assertNull(failure.accessHelp("a"))
        }
        for ((code,issue) in mapOf("signer-account" to AccessIssue.SignerAccount,
            "signer-config" to AccessIssue.Signer,"signer-permission" to AccessIssue.SignerGuest,
            "signer-token-required" to AccessIssue.SignerToken,"signer-token-rejected" to AccessIssue.SignerToken,
            "auth-required" to AccessIssue.SignIn,"membership-required" to AccessIssue.Membership)) {
            val target = PluginFailure(code,unsafe).atProvider("music").atProvider("script")
            assertEquals(AccessHelp(issue,"music"),target.accessHelp("qq"))
            assertFalse(target.accessHelp("qq").toString().contains("private"))
        }
        val denial = PluginFailure("permission-denied",unsafe)
        assertEquals(AccessIssue.Login,denial.accessHelp("a",login = true)?.issue)
        assertEquals(AccessIssue.Plugin,denial.accessHelp("a")?.issue)
    }

    @Test fun missingAccessIsScopedToAnActiveDeclaredCapability() {
        fun state(plugin: Extension) = PlatformState(listOf(source),listOf(plugin))
        val login = music.copy(details = details.copy(loginPage = false))
        assertNotNull(state(login).missingAccess("music",AccessIssue.Login))
        assertNull(state(music).missingAccess("music",AccessIssue.Login))
        val denied = music.copy(details = details.copy(deniedFeatures = setOf("download")))
        assertNull(state(denied).missingAccess("music",AccessIssue.Playback))
        assertNull(state(denied).missingAccess("other",AccessIssue.Download))
        assertEquals(AccessIssue.Download,state(denied).missingAccess("music",AccessIssue.Download)?.issue)
        assertNull(state(music).missingAccess("music",AccessIssue.Download))
        assertNull(state(denied.copy(details = details.copy(sources = emptyMap()))).missingAccess("music",AccessIssue.Download))
    }
}

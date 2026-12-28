// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.AccessIssue
import coda.plugins.*
import coda.ui.ImportDefault
import coda.ui.LxDraft
import coda.ui.ReviewDraft
import java.util.prefs.Preferences
import kotlin.test.*
import org.json.JSONObject

class ImportDefaultsTest {
    private fun manifest(interactive: Boolean = true) = PluginManifest.parse(JSONObject("""
        {"coda":1,"id":"radio","version":"1.0.0","main":"entry.js","name":"测试",
         "permissions":["net","ui.web"],"hosts":["*","example.org"],
         "android":{"interactiveLogin":$interactive},
         "network":{"origins":["https://live.example.org:8443","http://plain.example.org","https://127.0.0.1"],
                    "mediaHttp":["music.example.org"]},
         "sources":[{"id":"radio","name":"音乐","requires":["auth@1","search@1","playback.audio@1","reports@1"]}]}
    """)).inspectEntry("""coda.ui.openPage("https://unlisted.example.org")""")

    @Test fun freshReviewPrefillsPublicHttpsAndDeclaredLoginOnly() {
        val p = packageReviewInfo(manifest(),null,null,emptyList(),true)
        val draft = ReviewDraft(p)
        val grants = draft.read().grants
        assertEquals(setOf("example.org"),grants.hosts)
        assertEquals(setOf("https://live.example.org:8443"),grants.addresses.keys)
        assertTrue(grants.loginPage && grants.dynamicMedia)
        assertTrue(grants.deniedFeatures.containsAll(setOf("automatic","probe","prefetch","reports","upload")))
        assertFalse(ReviewDraft(packageReviewInfo(manifest(false),null,null,emptyList(),true)).login)
        val minimal = ReviewDraft(p,emptySet()).read().grants
        assertFalse(minimal.dynamicMedia || minimal.loginPage)
        assertTrue(minimal.addresses.isEmpty() && minimal.hosts.isEmpty())
        val expanded = ReviewDraft(p,ImportDefault.entries.toSet()).read().grants
        assertEquals(setOf("reports","upload"), expanded.deniedFeatures)
        assertEquals(grants.addresses,expanded.addresses)
    }

    @Test fun aGuideOnlyReordersTheRelevantControlsAndCannotGrantPermissions() {
        val m = manifest()
        val grants = PluginGrants(permissions = setOf("net"), deniedFeatures = PluginGrants().deniedFeatures +
            setOf("download","playback","search"))
        val record = PluginRecord(m,"digest",null,"local",null,true,true,mapOf("radio" to SourceMode.Enabled),grants)
        val draft = ReviewDraft(packageReviewInfo(m,null,record,listOf(record),false))
        assertEquals(listOf("download","playback"),draft.guidedFeatures(AccessIssue.Download))
        assertEquals(listOf("search","automatic"),draft.guidedFeatures(AccessIssue.Catalog))
        assertEquals(listOf("probe"),draft.guidedFeatures(AccessIssue.Probe))
        assertTrue(draft.guidedFeatures(AccessIssue.Login).isEmpty())
        assertEquals(grants,draft.read().grants)
        val limited = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"only","version":"1.0.0","main":"main.js","name":"只读",
             "sources":[{"id":"only","name":"音乐","requires":["search@1"]}]}
        """))
        val search = ReviewDraft(packageReviewInfo(limited,null,null,emptyList(),true))
        assertTrue(search.guidedFeatures(AccessIssue.Playback).isEmpty())
        assertEquals(listOf("automatic"),search.guidedFeatures(AccessIssue.Automatic))
    }

    @Test fun preferencesNeverApplyToAnUpgradeAnEditOrSync() {
        val m = manifest()
        val grants = PluginGrants(permissions = setOf("net"))
        val record = PluginRecord(m,"digest",null,"local",null,true,true,mapOf("radio" to SourceMode.Enabled),grants)
        for (install in listOf(true,false)) {
            val info = packageReviewInfo(m,null,record,listOf(record),install)
            assertEquals(grants,ReviewDraft(info,ImportDefault.entries.toSet()).read().grants)
        }
        val synced = PackageReviewInfo(m,null,true,null,mapOf("radio" to SourceMode.Enabled),
            null,null,"sync",false,"",null,true)
        val selection = ReviewDraft(synced,ImportDefault.entries.toSet()).read().grants
        assertFalse(selection.dynamicMedia || selection.loginPage)
        assertTrue(selection.addresses.isEmpty() && "automatic" in selection.deniedFeatures)
    }

    @Test fun askingForHttpDoesNotApproveHttpOrApplyToReplacements() {
        val site = "http://example.org"
        fun lx(fresh: Boolean) = LxReview("demo",emptySet(),null,false,false,httpOrigins = setOf(site),firstImport = fresh)
        val fresh = assertNotNull(LxDraft(lx(true)).read())
        assertEquals(HttpMode.Ask, fresh.httpMode)
        assertFalse(fresh.automatic || fresh.allowListedHttp == true)
        assertTrue(LxAccess.reviewed(fresh,LxAccess.offline,false,setOf(site)).approved.isEmpty())
        val all = ImportDefault.entries.toSet()
        val changed = assertNotNull(LxDraft(lx(false),all).read())
        assertEquals(HttpMode.Blocked, changed.httpMode)
        assertFalse(changed.automatic || changed.offlineStartup)
        val chosen = assertNotNull(LxDraft(lx(true),all).read())
        assertTrue(chosen.automatic && chosen.offlineStartup)
        assertEquals(HttpMode.Ask, chosen.httpMode)
        assertNull(chosen.allowListedHttp)
    }

    @Test fun publicHttpRequiresOptInEvenWhenNothingIsDeclaredAndOnlyPrefillsFreshImports() {
        val defaults = setOf(ImportDefault.LxPublicHttp, ImportDefault.PluginPublicHttp)
        val empty = LxReview("demo",emptySet(),null,false,false,firstImport = true)
        val lx = LxDraft(empty, defaults)
        assertTrue(lx.request.httpOrigins.isEmpty())
        assertEquals(HttpMode.Public, lx.read()?.httpMode)
        lx.mode = LxAccessMode.Offline
        assertEquals(HttpMode.Blocked, lx.read()?.httpMode)
        val m = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"demo","version":"1.0.0","main":"main.js","name":"测试","permissions":["net"],
             "sources":[{"id":"demo","name":"音乐","requires":["playback.audio@1"]}]}
        """))
        val info = packageReviewInfo(m,null,null,emptyList(),true)
        val draft = ReviewDraft(info, defaults)
        assertTrue(draft.httpTargets.isEmpty())
        assertEquals(HttpMode.Ask, ReviewDraft(info).httpMode)
        val granted = draft.read().grants
        assertEquals(HttpMode.Public, granted.httpMode)
        assertTrue(granted.addresses.isEmpty())
        val record = PluginRecord(m,"digest",null,"local",null,true,true,mapOf("demo" to SourceMode.Enabled),granted)
        val next = ReviewDraft(packageReviewInfo(m,null,record,listOf(record),true),defaults)
        assertEquals(HttpMode.Ask, next.read().grants.httpMode)
        draft.setPermission("net", false)
        assertEquals(HttpMode.Blocked, draft.read().grants.httpMode)
        val previous = record.encodeRecord().apply { remove("httpMode") }
        assertEquals(HttpMode.Blocked, decodePluginRecord(previous).grants.httpMode)
        val legacy = record.copy(grants = granted.copy(httpMode = HttpMode.Ask)
            .decideHttp("http://old.example.org", media = true, AddressChoice.Allow))
        val recovered = decodePluginRecord(legacy.encodeRecord().apply { remove("httpMode") })
        assertEquals(legacy.grants, recovered.grants)
    }

    @Test fun clearingHttpHistoryDoesNotRequireChangingTheHttpsMode() {
        val origin = "http://edge.example.org"
        val previous = LxAccess(LxAccessMode.Public, denied = setOf(origin), httpMode = HttpMode.Public)
        val page = LxReview("demo", emptySet(), null, false, false, editing = true,
            mode = previous.mode, denied = previous.denied, httpMode = previous.httpMode)
        val lx = LxDraft(page)
        assertEquals(previous, LxAccess.reviewed(requireNotNull(lx.read()), previous, true))
        lx.resetDenied = true
        assertEquals(previous.copy(denied = emptySet()), LxAccess.reviewed(requireNotNull(lx.read()), previous, true))

        val manifest = manifest()
        val grants = PluginGrants(setOf("net"), addresses = mapOf(origin to AddressGrant.deny(origin)), httpMode = HttpMode.Public)
        val record = PluginRecord(manifest,"digest",null,"local",null,true,true,mapOf("radio" to SourceMode.Enabled),grants)
        val plugin = ReviewDraft(packageReviewInfo(manifest,null,record,listOf(record),false))
        assertEquals(setOf(origin), plugin.deniedHttp)
        assertEquals(grants.addresses, plugin.read().grants.addresses)
        plugin.resetHttpDenials = true
        assertEquals(HttpMode.Public, plugin.read().grants.httpMode)
        assertTrue(plugin.read().grants.addresses.isEmpty())
    }

    @Test fun undoingOneDenialDoesNotRevokeOthersOrGrantHttp() {
        val first = "http://one.example.org"
        val second = "http://one.example.org:8080"
        val blocked = setOf(first, second)
        val old = LxAccess(LxAccessMode.Strict, denied = blocked, httpMode = HttpMode.Ask)
        val page = LxReview("demo",emptySet(),null,false,false,editing = true,denied = blocked,httpMode = HttpMode.Ask)
        val draft = LxDraft(page)
        draft.forget = setOf(first)
        val next = LxAccess.reviewed(assertNotNull(draft.read()), old, true)
        assertEquals(old.copy(denied = setOf(second)), next)
        val public = next.remember("https://music.example.org", AddressChoice.PublicHttps)
        assertEquals(LxAccessMode.Public,public.mode)
        assertEquals(HttpMode.Ask,public.httpMode)
        assertEquals(setOf(second),public.denied)
        assertFailsWith<IllegalArgumentException> { next.remember(first,AddressChoice.PublicHttps) }
        val grants = PluginGrants(setOf("net"),addresses = blocked.associateWith { AddressGrant.deny(it) },httpMode = HttpMode.Ask)
        assertFailsWith<IllegalArgumentException> { grants.decideHttp(first,false,AddressChoice.PublicHttps) }
        val manifest = manifest()
        val record = PluginRecord(manifest,"digest",null,"local",null,true,true,mapOf("radio" to SourceMode.Enabled),grants)
        val review = ReviewDraft(packageReviewInfo(manifest,null,record,listOf(record),false))
        review.forgetHttp = setOf(first)
        val result = review.read().grants
        assertEquals(grants.addresses - first,result.addresses)
        assertEquals(HttpMode.Ask,result.httpMode)
    }

    @Test fun defaultSelectionsAreLocalAndIndependent() {
        val prefs = Preferences.userRoot().node("test-" + pluginNonce())
        try {
            assertEquals(ImportDefault.standard,ImportDefault.read(prefs))
            prefs.putBoolean(ImportDefault.LxAutomatic.key,true)
            prefs.putBoolean(ImportDefault.LoginPage.key,false)
            assertEquals(ImportDefault.standard + ImportDefault.LxAutomatic - ImportDefault.LoginPage,ImportDefault.read(prefs))
        } finally { prefs.removeNode() }
    }
}

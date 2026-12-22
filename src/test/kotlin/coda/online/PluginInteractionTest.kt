// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.plugins.*
import coda.ui.ReviewDraft
import coda.ui.reviewedChoices
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import kotlin.test.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PluginInteractionTest {
    private fun page(id:String,source:String=id,requires:String="\"search@1\",\"lyrics@1\""): ReviewDraft {
        val manifest = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"$id","version":"1.0.0","main":"main.js","name":"测试",
             "permissions":["net","storage","ui.web"],"hosts":["*","example.org"],
             "sources":[{"id":"$source","name":"测试","requires":[$requires]}]}
        """))
        return ReviewDraft(packageReviewInfo(manifest,null,null,emptyList(),true))
    }

    @Test fun disablingOnlineChangesIsOneWayAndCannotGrantAdditionalAccess() {
        val draft = page("review", requires = "\"search@1\",\"mutations@1\",\"reports@1\",\"coda.cloud@1\"")
        val actions = setOf("mutations", "reports", "upload")
        assertTrue(actions.all { it in draft.features })
        actions.forEach { draft.features[it] = true }
        draft.features["search"] = false
        draft.setPermission("net", false)
        val before = draft.read().grants
        assertTrue(draft.allowsOnlineChanges)
        draft.disableOnlineChanges()
        draft.disableOnlineChanges()
        assertFalse(draft.allowsOnlineChanges)
        assertEquals(before.copy(deniedFeatures = before.deniedFeatures + actions), draft.read().grants)
        val minimal = page("other")
        val keys = minimal.features.keys.toSet()
        minimal.disableOnlineChanges()
        assertEquals(keys, minimal.features.keys.toSet())
    }

    @Test fun batchPresetsOnlyAllowDeclaredPublicAccessAndRespectTheSelection() {
        val declared = "http://api.example.org:8080"
        val blocked = "http://blocked.example.org"
        val audio = "http://audio.example.org"
        val manifest = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"music","version":"1.0.0","main":"main.js","name":"音乐",
             "permissions":["net","storage","ui.web"],"hosts":["*", "media.example.org"],
             "network":{"http":["api.example.org:8080","blocked.example.org"],"mediaHttp":["audio.example.org"]},
             "sources":[{"id":"music","name":"音乐","requires":["auth@1","search@1","playback.audio@1"]}]}
        """)).inspectEntry("""const test = "http://not-declared.example.org/path?token=secret";""")
        val grants = PluginGrants(addresses = mapOf(blocked to AddressGrant.deny(blocked)))
        val old = PluginRecord(manifest,"digest",null,"local",null,true,true,
            mapOf("music" to SourceMode.Enabled),grants)
        val first = ReviewDraft(packageReviewInfo(manifest,null,old,listOf(old),true))
        val second = page("other")
        second.selected = false
        val pages = listOf(first,second)
        val previous = second.read()
        assertFalse(first.requestedSelected)
        assertFalse(first.declaredSelected)
        pages.filter { it.selected }.forEach { it.allowRequested() }
        assertTrue(first.requestedSelected)
        assertTrue(first.declaredSelected)
        val approved = reviewedChoices(pages) { fail() }
        assertEquals(setOf("music"), approved.keys)
        assertEquals(previous,second.read())
        val choice = approved.getValue("music").grants
        assertEquals(setOf("media.example.org"),choice.hosts)
        assertEquals(manifest.permissions, choice.permissions)
        assertTrue(choice.loginPage && choice.dynamicMedia)
        assertTrue("automatic" !in choice.deniedFeatures && "probe" !in choice.deniedFeatures)
        assertEquals(setOf(declared,blocked,audio),choice.addresses.keys)
        assertEquals(AddressGrant.deny(blocked),choice.addresses[blocked])
        assertEquals(true,choice.addresses[declared]?.publicAccess)
        assertNull(choice.addresses[declared]?.audio)
        assertEquals(true,choice.addresses[audio]?.audio)
        assertNull(choice.addresses[audio]?.publicAccess)
        assertFalse(blocked in first.publicNetwork)
        assertFalse(blocked in first.httpSuggestions)
        first.setAllHttp(true)
        val http = first.read().grants.addresses
        assertEquals(AddressGrant.deny(blocked),http[blocked])
        assertEquals(true,http["http://not-declared.example.org"]?.publicAccess)
        assertEquals(true,http["http://not-declared.example.org"]?.audio)
        assertTrue(http.keys.none { "secret" in it })
        first.setAllHttp(false)
        assertFalse(first.declaredSelected)
        assertFalse(first.requestedSelected)
        first.allowDeclaredNetwork()
        assertTrue(first.requestedSelected)
        first.disableOnlineChanges()
        assertTrue(first.declaredSelected)
        first.setPermission("net",false)
        assertFalse(first.requestedSelected)
        assertFalse(first.declaredSelected)
        assertEquals(grants,old.grants)
        second.allowRequested()
        assertFalse(second.login || second.cdn)
        assertTrue("upload" in second.read().grants.deniedFeatures)
    }

    @Test fun reviewOffersOnlyPublicHttpOriginsAndKeepsPlaybackSeparate() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"review","version":"1.0.0","main":"main.js","name":"测试",
             "permissions":["net"],"hosts":["*"],"network":{"http":["api.example.org:8080"],
             "mediaHttp":["audio.example.org"]},
             "sources":[{"id":"review","name":"测试","requires":["playback.audio@1"]}]}
        """)).inspectEntry("""
            const first = "http://api.example.org:8080/data?secret=never";
            const extra = 'http://cdn.example.org/path?token=secret';
            const local = 'http://localhost/test';
            const ip = 'http://127.0.0.1/test';
        """)
        val draft = ReviewDraft(packageReviewInfo(manifest, null, null, emptyList(), true))
        val api = "http://api.example.org:8080"
        val audio = "http://audio.example.org"
        assertEquals(setOf(api, audio, "http://cdn.example.org"), draft.httpTargets.toSet())
        assertTrue(draft.read().grants.addresses.isEmpty())
        draft.hosts["*"] = true
        draft.origins = "https://keep.example.org"
        draft.setAllHttp(true)
        val cdn = "http://cdn.example.org"
        assertEquals(setOf(api, cdn, "https://keep.example.org"), draft.selectedOrigins(false))
        assertEquals(setOf(audio, cdn), draft.selectedOrigins(true))
        assertTrue(draft.allHttpSelected(draft.selectedOrigins(false), draft.selectedOrigins(true)))
        draft.setHttp(cdn, audio = true, enabled = false)
        assertFalse(draft.allHttpSelected(draft.selectedOrigins(false), draft.selectedOrigins(true)))
        draft.setAllHttp(false)
        assertEquals("https://keep.example.org", draft.origins)
        assertEquals("", draft.media)
        draft.features["playback"] = false
        draft.setAllHttp(true)
        assertEquals(setOf(api, cdn), draft.httpSuggestions)
        assertTrue(draft.selectedOrigins(true).isEmpty())
        draft.setAllHttp(false)
        draft.features["playback"] = true
        draft.setHttp(api, audio = false, enabled = true)
        draft.setHttp(audio, audio = true, enabled = true)
        val grants = draft.read().grants
        fun access(url: String, media: Boolean) = PluginNetworkPolicy.url(url, { true }, grants = grants, media = media)
        assertEquals(8080, access(api, false).port)
        assertFalse(access(audio, true).isHttps)
        assertFailsWith<PluginFailure> { access(audio, false) }
        assertFailsWith<PluginFailure> { access(api, true) }
        assertFailsWith<PluginFailure> { access("http://api.example.org", false) }
        draft.origins += "\nhttp://API.example.org:8080/"
        draft.setHttp(api, audio = false, enabled = false)
        assertEquals("https://keep.example.org", draft.origins)
        assertEquals(setOf(audio), draft.selectedOrigins(true))
        draft.setPermission("net", false)
        assertTrue(draft.read().grants.addresses.isEmpty())
    }

    @Test fun sourceChangeNeedsIndividualApprovalEvenForDisabledImports() {
        val manifest = page("review").manifest
        val first = "https://example.org/private/1.zip?key=secret"
        val next = "https://example.org/private/2.zip?key=secret"
        val old = PluginRecord(manifest,"old",null,first,null,true,true,
            mapOf("review" to SourceMode.Enabled),PluginGrants())
        fun review(previous: PluginRecord, address: String, index: String? = null): ReviewDraft {
            val staged = StagedPlugin(manifest,java.io.File("."),"new",null,address,index)
            return ReviewDraft(packageReviewInfo(manifest,null,previous,listOf(previous),true,staged=staged))
        }
        val changed = review(old,next)
        assertTrue(changed.info.changedOrigin)
        assertNotEquals(changed.info.previousOrigin,changed.info.origin)
        changed.enable = false
        assertFailsWith<IllegalArgumentException> { reviewedChoices(listOf(changed)) {} }
        changed.confirmOrigin = true
        assertFalse(changed.read().enabled)
        assertFalse(review(old,first).info.changedOrigin)
        assertTrue(review(old,"file.zip").info.changedOrigin)
        assertTrue(review(old.copy(origin="old.zip"),"new.zip").info.changedOrigin)
        val indexed = old.copy(indexUrl=first)
        assertFalse(review(indexed,next,first).info.changedOrigin)
        assertTrue(review(indexed,next,next).info.changedOrigin)
        assertTrue(review(indexed,first).info.changedOrigin)
        assertEquals(packageSourceLabel(next),review(indexed,next,next).info.origin)
    }

    @Test fun requestSnapshotsRedactedSyncInfoAndSharesNoDraftEdits() {
        val manifest = page("sync").manifest
        val modes = mutableMapOf("sync" to SourceMode.MatchOnly)
        val url = "https://example.org/private?key=secret"
        val staged = StagedPlugin(manifest, java.io.File("."), "new", null, url, url)
        val incoming = IncomingPackage(staged, modes, approved = false)
        val pages = mutableListOf(packageReviewInfo(manifest, null, null, emptyList(), true, incoming))
        val request = PackageReview(pages)
        pages.clear()
        modes.clear()
        val info = request.pages.single()
        assertSame(manifest, info.manifest)
        assertEquals(SourceMode.MatchOnly, info.syncModes?.get("sync"))
        assertFalse(info.enabled)
        assertFalse("secret" in info.origin || "private" in info.origin)
        val first = ReviewDraft(info)
        first.enable = true
        first.setPermission("net", false)
        val next = ReviewDraft(info)
        assertFalse(next.enable)
        assertTrue(next.permissions.getValue("net"))
        assertTrue("net" in next.read().grants.permissions)
    }

    @Test fun takeoverRequiresConfirmationOnlyWhenEnablingAndCannotBypassGrantValidation() {
        val owner = PluginRecord(page("owner", "shared").manifest, "old", null, "local", null, true, true,
            mapOf("shared" to SourceMode.Enabled), PluginGrants())
        val info = packageReviewInfo(page("other", "shared").manifest, null, null, listOf(owner), true)
        val draft = ReviewDraft(info)
        assertTrue("owner" in info.conflict)
        assertFailsWith<IllegalArgumentException> { draft.read() }
        draft.enable = false
        assertFalse(draft.read().enabled)
        draft.enable = true
        draft.takeover = true
        assertTrue(draft.read().enabled)
        draft.permissions["secrets"] = true
        assertFailsWith<IllegalArgumentException> { draft.read() }
    }

    @Test fun canonicalSubscriptionKeysAndDistinctRedactedLabels() {
        val key = coda.ui.subscriptionKey("https://Example.org")
        assertEquals("https://example.org/",key)
        val uri = "https://example.org/中文?key=secret"
        assertEquals(lxHttpsUrl(uri).toASCIIString(),coda.ui.subscriptionKey(uri))
        assertFails { coda.ui.subscriptionKey("http://example.org") }
        val local = "local:private.json#001"
        assertEquals(local,coda.ui.subscriptionKey(local))
        val labels = listOf(local,"local:private.json#002",uri,"https://example.org/中文?key=other")
            .map { packageSourceLabel(it) }
        assertEquals(4,labels.distinct().size)
        labels.forEach { label ->
            assertTrue(listOf("private","secret","key","中文","other","?").none { it in label })
        }
        val first = serviceAccountRef("private-account")
        assertEquals(first,serviceAccountRef("private-account"))
        assertNotEquals(first,serviceAccountRef("private-account-2"))
        assertFalse("private" in first)
    }

    @Test fun automaticMatchingRequiresExplicitConsentEvenWithoutPlayback() {
        val search = page("search")
        assertEquals(false,search.features["automatic"])
        assertTrue("automatic" in search.read().grants.deniedFeatures)
        search.features["automatic"] = true
        assertFalse("automatic" in search.read().grants.deniedFeatures)
        val noSearch = page("lyrics",requires="\"lyrics@1\"")
        assertNull(noSearch.features["automatic"])
        assertTrue(noSearch.read().grants.deniedFeatures.containsAll(PluginGrants().deniedFeatures))
    }

    @Test fun draftValidationFocusesSelectedFailuresAndRevokesDependentGrants() {
        val first = page("first")
        val second = page("second","first","\"auth@1\",\"playback.audio@1\"")
        val pages = listOf(first,second)
        var focus = -1
        assertFailsWith<IllegalArgumentException> { reviewedChoices(pages) { focus=it } }
        assertEquals(1,focus)
        assertEquals(setOf("example.org"),first.read().grants.hosts)
        second.enable = false
        second.origins = "https://example.org/path"
        assertFailsWith<IllegalArgumentException> { reviewedChoices(pages) { focus=it } }
        second.selected = false
        assertEquals(setOf("first"),reviewedChoices(pages) {}.keys)
        second.selected = true
        second.login = true
        second.cdn = true
        second.setPermission("net",false)
        val grants = reviewedChoices(pages) {}.getValue("second").grants
        assertFalse(grants.loginPage || grants.dynamicMedia)
        assertTrue(grants.hosts.isEmpty() && grants.addresses.isEmpty())
    }

    @Test fun staleSheetCannotApproveNextCaller() = runBlocking {
        val queue = InteractionQueue()
        val first = BrowserReview("1","https://example.org")
        val next = BrowserReview("2","https://example.org")
        val workers = Executors.newFixedThreadPool(2)
        try {
            val old = workers.submit<Unit> { queue.await(first) }
            withTimeout(5000) { queue.current.first { it === first } }
            val current = workers.submit<Unit> { queue.await(next) }
            assertTrue(old.cancel(true))
            withTimeout(5000) { queue.current.first { it === next } }
            first.accept(Unit)
            assertFalse(current.isDone)
            next.accept(Unit)
            current.get(5,TimeUnit.SECONDS)
            assertNull(queue.current.value)
            queue.stop()
            assertFailsWith<CancellationException> { queue.await(BrowserReview("3","https://example.org")) }
            Unit
        } finally {
            queue.stop()
            workers.shutdownNow()
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.Diagnostics
import coda.plugins.*
import coda.ui.LxDraft
import coda.ui.reviewedScripts
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import kotlin.test.*

class PluginImportFlowTest {
    private val root = Files.createTempDirectory("intake").toFile()
    private suspend inline fun <reified T> awaiting() = withTimeout(5000) { pluginInteractions.current.first { it is T } as T }
    @AfterTest fun cleanup() { root.deleteRecursively() }

    private fun script(index: Int) = """
        // @name Source$index
        // @version $index
        const privateUrl = 'http://media$index.example.org/sample?token=never-show';
        lx.on('request', async () => 'https://example.org/song');
        lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}});
    """.trimIndent()

    @Test fun multiImportWaitsForOneApprovalAndEditingTheSameScriptsDoesNotReimportThem() = runBlocking<Unit> {
        val store = root.resolve("lx")
        val files = (1..14).map { n -> root.resolve("$n.js").apply { writeText(script(n)) }.path }
        pluginInteractions.start()
        try {
            PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                LxRegistry(store).use { lx ->
                    val manager = Management(Gateway(host,lx))
                    val cancel = async(Dispatchers.IO) { manager.installBatch(files) }
                    awaiting<LxBatchReview>().dismiss()
                    assertFailsWith<CancellationException> { cancel.await() }
                    assertTrue(lx.list().isEmpty())
                    val install = async(Dispatchers.IO) { manager.installBatch(files) }
                    val batch = awaiting<LxBatchReview>()
                    assertEquals(14,batch.pages.size)
                    val drafts = batch.pages.map(::LxDraft)
                    drafts.last().selected = false
                    drafts.last().value = "*"
                    for ((i,page) in drafts.take(13).withIndex()) {
                        assertTrue(page.strict && !page.automatic && !page.allListed)
                        assertEquals(setOf("http://media${i + 1}.example.org"),page.request.httpOrigins)
                        assertFalse(page.request.text.contains("never-show"))
                        page.mode = LxAccessMode.Public
                        page.automatic = true
                        page.listedHttp = true
                    }
                    drafts[2].mode = LxAccessMode.Strict
                    drafts[2].value = "*"
                    var bad = -1
                    assertNull(reviewedScripts(drafts) { bad = it })
                    assertEquals(2,bad)
                    drafts[2].value = ""
                    drafts[2].mode = LxAccessMode.Offline
                    assertTrue(lx.list().isEmpty())
                    batch.accept(assertNotNull(reviewedScripts(drafts) { fail() }))
                    val result = awaiting<InstallSummary>()
                    assertEquals(13,result.installed.size)
                    assertTrue(result.errors.isEmpty())
                    result.accept(Unit)
                    install.await()
                    val entries = lx.list().sortedBy { it.version.toInt() }
                    assertEquals(13,entries.size)
                    assertFalse(entries[2].enabled || entries[2].lxAutomatic)
                    assertEquals(12,entries.count { it.lxAutomatic && "*" in it.hosts })
                    val revision = lx.revisions()
                    val edit = async(Dispatchers.IO) { manager.permissionsBatch(entries.map { it.id }) }
                    val next = awaiting<LxBatchReview>()
                    assertTrue(next.pages.all { it.editing })
                    assertEquals(LxAccessMode.Offline,next.pages[2].mode)
                    assertEquals(setOf("http://media1.example.org"),next.pages.first().approved)
                    val changed = next.pages.map(::LxDraft)
                    changed.first().automatic = false
                    next.accept(assertNotNull(reviewedScripts(changed) { fail() }))
                    assertEquals(13,edit.await())
                    assertEquals(11,lx.list().count { it.lxAutomatic })
                    val after = lx.revisions()
                    assertEquals(listOf(entries.first().id),revision.keys.filter { revision[it] != after[it] })
                }
            }
        } finally { pluginInteractions.stop() }
    }

    @Test fun nonInteractiveImportsKeepUsingTheInjectedReviewer() = runBlocking<Unit> {
        val files = (1..3).map { n -> root.resolve("$n.js").apply { writeText(script(n)) }.path }
        var reviewed = 0
        PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
            LxRegistry(root.resolve("sources")) { reviewed++; LxChoice(emptySet(),false) }.use { lx ->
                Management(Gateway(host,lx)) { _,_,_ -> PluginGrants() }.installBatch(files)
                assertEquals(3,reviewed)
                assertEquals(3,lx.list().size)
            }
        }
    }

    @Test fun duplicateAndFailedScriptsDoNotTakeTheRemainingApprovals() = runBlocking<Unit> {
        val files = listOf(script(1),script(1),"// @name Invalid\nthrow Error('invalid')",script(3)).mapIndexed { i,text ->
            root.resolve("$i.js").apply { writeText(text) }.path
        }
        pluginInteractions.start()
        try {
            PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                LxRegistry(root.resolve("lx")).use { lx ->
                    val manager = Management(Gateway(host,lx))
                    val install = async(Dispatchers.IO) { manager.installBatch(files) }
                    val batch = awaiting<LxBatchReview>()
                    assertEquals(3,batch.pages.size)
                    batch.accept(batch.pages.indices.associateWith { i ->
                        LxChoice(emptySet(),false,automatic = i == 2)
                    })
                    val result = awaiting<InstallSummary>()
                    assertEquals(2, result.errors.size)
                    assertFalse(result.errors.any { "token=" in it || "invalid" in it })
                    result.accept(Unit)
                    install.await()
                    assertEquals(mapOf("1" to false, "3" to true), lx.list().associate { it.version to it.lxAutomatic })
                }
            }
        } finally { pluginInteractions.stop() }
    }

    @Test fun aStaleScriptReviewCannotRestoreRevokedPermissionsOrClearRefusals() {
        val choice = LxChoice(emptySet(),false,true,LxAccessMode.Public,httpMode = HttpMode.Ask,allowListedHttp = true)
        LxRegistry(root.resolve("lx")) { choice }.use { lx ->
            lx.install(script(1))
            val id = lx.list().single().id
            val review = lx.prepareEdit(id)
            lx.revoke(id)
            assertFailsWith<IllegalStateException> { review.commit(choice) }
            assertTrue(lx.list().single().permissions.isEmpty())
        }
        val host = "http://blocked.example.org"
        val previous = LxAccess.offline.copy(denied = setOf(host))
        val after = LxAccess.reviewed(choice,previous,true,setOf(host,"http://allowed.example.org"))
        assertEquals(previous.denied,after.denied)
        assertEquals(setOf("http://allowed.example.org"),after.approved)
    }

    @Test fun importLinksPromptOncePerBatchWithoutExposingTheQueryOrTransferringTrust() = runBlocking<Unit> {
        val links = listOf("http://one.example.org/song?token=private", "http://two.example.org:8080/lx",
            "http://one.example.org/another", "http://one.example.org/another", "https://elsewhere.example.org/file")
        pluginInteractions.start()
        try {
            PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                LxRegistry(root.resolve("sources")).use { lx ->
                    val manager = Management(Gateway(host,lx))
                    for (paste in listOf(false,true)) {
                        val job = async(Dispatchers.IO) {
                            if (paste) manager.importLxClipboard(links.joinToString("\n")) else manager.installBatch(links)
                        }
                        val request = awaiting<HttpImportReview>()
                        assertEquals(3, request.count)
                        assertEquals(mapOf("http://one.example.org" to 2, "http://two.example.org:8080" to 1),request.addresses)
                        request.dismiss()
                        assertFailsWith<CancellationException> { job.await() }
                        assertTrue(lx.list().isEmpty() && host.list().isEmpty())
                    }
                }
            }
        } finally { pluginInteractions.stop() }
    }

    @Test fun subscriptionIsReviewedBeforeSavingAndCancelDoesNotSubscribe() = runBlocking<Unit> {
        val input = root.resolve("catalog.json")
        input.writeText("""{"name":"Example","plugins":[{"id":"radio","name":"Radio","version":"1.0.0","url":"https://example.org/test?token=private"}]}""")
        pluginInteractions.start()
        try {
            PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                LxRegistry(root.resolve("sources")).use { lx ->
                    val gate = Gateway(host,lx)
                    val management = Management(gate)
                    val first = async(Dispatchers.IO) { management.install(input.path) }
                    val prompt = awaiting<PluginIndexReview>()
                    assertTrue(host.packages.indexes().isEmpty())
                    assertEquals("radio",prompt.offers.single().id)
                    assertFalse("private" in prompt.sourceLabel)
                    prompt.dismiss()
                    assertFailsWith<CancellationException> { first.await() }
                    assertTrue(gate.state.value.subscriptions.isEmpty())
                    val second = async(Dispatchers.IO) { management.install(input.path) }
                    awaiting<PluginIndexReview>().accept(emptyList())
                    val result = awaiting<InstallSummary>()
                    assertTrue(result.errors.isEmpty())
                    result.accept(Unit)
                    second.await()
                    assertEquals("radio",gate.state.value.indexes.values.single().offers.single().id)
                    assertTrue(host.list().isEmpty())
                }
            }
        } finally { pluginInteractions.stop() }
    }

    @Test fun clipboardExportNeverImportsNetworkOrAutomaticPermissions() = runBlocking<Unit> {
        val script = """
            lx.on('request', async () => 'https://example.org/private');
            lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}});
        """.trimIndent()
        val export = JSONObject().put("format","coda.custom-sources").put("version",1)
            .put("sources", JSONArray().put(JSONObject().put("script",script).put("sourceURL","https://example.org/?token=private")
                .put("isEnabled",false).put("network","public").put("automatic",true)))
        Diagnostics(root).use { log ->
            PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                LxRegistry(root.resolve("sources"),log) { review ->
                    assertFalse(review.automatic)
                    assertTrue(review.hosts.isEmpty())
                    assertNull(review.origin)
                    assertEquals(LxAccessMode.Strict,review.mode)
                    LxChoice(emptySet(),false)
                }.use { lx ->
                    val gate = Gateway(host,lx,log)
                    val management = Management(gate) { _,_,_ -> PluginGrants() }
                    management.importLxClipboard(export.toString())
                    val row = gate.state.value.plugins.single()
                    assertTrue(row.lx)
                    assertFalse(row.enabled || row.updateable || row.lxAutomatic)
                    management.enable(row.id,true)
                    assertTrue(gate.state.value.plugins.single().enabled)
                    val entries = log.read()
                    assertTrue(entries.any { "plugins.clipboard.completed" in it })
                    assertFalse(entries.any { "private" in it || "example.org" in it || "token=" in it })
                }
            }
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.Diagnostics
import coda.plugins.*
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

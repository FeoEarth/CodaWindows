// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.Diagnostics
import coda.plugins.*
import coda.ui.LogFilter
import coda.ui.eventCategory
import java.time.Instant
import coda.ui.isFailedEvent
import kotlinx.coroutines.runBlocking
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.*

class PluginDiagnosticsTest {
    private val dir = Files.createTempDirectory("private-name").toFile()
    private val log = Diagnostics(dir)
    @AfterTest fun close() { log.close(); dir.deleteRecursively() }

    @Test fun exportIncludesStageAndStatusButNeverPrivateDetails() {
        val privateLink = "https://example.org/sub?token=private-name"
        val failures = listOf(
            PackageReadFailure("http", privateLink, status = 403),
            PackageReadFailure("package-hash", privateLink),
            PackageReadFailure("private-name", privateLink),
            PluginFailure("private-name", privateLink),
            UnknownHostException(privateLink)
        )
        for (error in failures) {
            assertSame(error, assertFails { PluginTrace(log).step(PluginStep.Download) { throw error } })
        }
        val target = dir.resolve("output.zip")
        log.export(target)
        val text = ZipFile(target).use { it.getInputStream(it.getEntry("coda.log")).bufferedReader().readText() }
        assertContains(text, "plugins.download.failed.http")
        assertContains(text, "HTTP=403")
        assertContains(text, "plugins.download.failed.package-hash")
        assertContains(text, "plugins.download.failed.dns")
        assertFalse("private-name" in text || "example.org" in text || "token=" in text)
        assertTrue(log.read().all { eventCategory(it) == "插件" })
        assertEquals(failures.size, log.read().count(::isFailedEvent))
    }

    @Test fun traceIncludesTransportAndRetryWithoutMixingOtherOperationsOrSessions() {
        val trace = PluginTrace(log)
        trace.step(PluginStep.Download, 3) {
            val transfer = trace.transfer(3)
            transfer.response(false, false, 302, 15)
            transfer.response(true, true, 200, 70)
        }
        PluginTrace(log).step(PluginStep.Download, 3) { }
        Diagnostics(dir).use { other -> PluginTrace(other).step(PluginStep.Download, 3) { } }
        val all = log.snapshot().entries
        val operation = assertNotNull(all.last().operation)
        val selected = LogFilter(operation = operation).select(all, log.session, Instant.now())
        assertEquals(4, selected.size)
        assertTrue(selected.all { it.item == 3 })
        assertEquals("15ms HTTP=302", selected.single { it.name == "plugins.http.direct" }.details)
        assertEquals("70ms HTTP=200", selected.single { it.name == "plugins.http.proxy.retry" }.details)
        assertEquals(2, all.map { it.session }.distinct().size)
    }

    @Test fun batchFailureSurvivesSuccessfulSubscriptionAndRemoval() = runBlocking {
        PluginHost(dir.resolve("host"),PluginCipher(ByteArray(32))).use { host ->
            LxRegistry(dir.resolve("lx")).use { lx ->
                val gate = Gateway(host,lx,log)
                val management = Management(gate) { _,_,_ -> PluginGrants() }
                val broken = dir.resolve("private-name.json").apply { writeText("{") }
                val valid = dir.resolve("also-private.json").apply {
                    writeText("""{"plugins":[{"id":"demo","name":"demo","version":"1.0.0","url":"https://example.org/pkg?token=secret"}]}""")
                }
                management.installBatch(listOf(broken.path, valid.path))
                val key = gate.state.value.subscriptions.single()
                assertEquals("demo", management.offers(key).single().id)
                management.unsubscribe(key)
                assertTrue(gate.state.value.subscriptions.isEmpty())
                val lines = log.read()
                assertTrue(lines.any { "plugins.file.failed.package-index" in it })
                assertTrue(lines.any { "plugins.save-index.completed" in it && !isFailedEvent(it) })
                val rows = log.snapshot().entries
                fun event(name: String) = rows.single { it.name == name }
                val failed = event("plugins.file.failed.package-index")
                val saved = event("plugins.save-index.completed")
                val partial = event("plugins.batch.partial")
                val batch = assertNotNull(failed.operation)
                assertEquals(1, failed.item)
                assertEquals(2, saved.item)
                assertEquals(batch, saved.operation)
                assertEquals(batch, partial.operation)
                assertEquals("count=1", partial.details)
                assertNotEquals(assertNotNull(failed.span), assertNotNull(saved.span))
                val read = assertNotNull(event("plugins.subscription.completed").operation)
                val removed = assertNotNull(event("plugins.unsubscribe.completed").operation)
                assertEquals(3, setOf(batch, read, removed).size)
                assertTrue(batch.number < read.number && read.number < removed.number)
                assertFalse(lines.any { "private" in it || "secret" in it })
            }
        }
    }
}

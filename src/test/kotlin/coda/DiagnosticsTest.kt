// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.plugins.PluginFailure
import coda.ui.LogFilter
import coda.ui.LogRange
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.zip.ZipFile
import kotlin.test.*

class DiagnosticsTest {
    @Test fun backgroundTrimRequiresPressureAndGrowth() {
        val mib = 1024L * 1024
        assertFalse(needsBackgroundTrim(null, 260 * mib))
        assertFalse(needsBackgroundTrim(160 * mib, null))
        assertFalse(needsBackgroundTrim(110 * mib, 150 * mib))
        assertFalse(needsBackgroundTrim(160 * mib, 165 * mib))
        assertTrue(needsBackgroundTrim(160 * mib, 168 * mib))
        assertFalse(needsBackgroundTrim(200 * mib, 171 * mib))
    }

    private val folder = Files.createTempDirectory("coda-diagnostics").toFile()
    private val log = Diagnostics(folder)
    private val zip = folder.resolve("logs.zip")
    @AfterTest fun clean() { log.close(); folder.deleteRecursively() }

    private fun contents() = ZipFile(zip).use { reader ->
        reader.entries().asSequence().associate { it.name to reader.getInputStream(it).bufferedReader().readText() }
    }

    @Test fun stagesKeepCausesAndHttpStatusButNeverMessageDetailsOrRawStackFields() {
        val secret = "secret-query"
        val outer = IllegalStateException("C:\\Users\\$secret", java.net.UnknownHostException("$secret.example.com"))
        outer.stackTrace = arrayOf(StackTraceElement("coda.Work", "load", "$secret.kt", 37),
            StackTraceElement("coda.Other", "call\n$secret", "file", 2))
        log.event("library.scan.failed", outer)
        log.event("login.web.failed", PluginFailure("permission-denied", "Bearer $secret", mapOf("status" to 418), 401))
        log.event("login.web.failed", PluginFailure(secret, "Cookie: $secret", mapOf("status" to 403)))
        log.record("plugins.download.failed", httpStatus = 998)
        log.event("file.\n$secret")
        log.export(zip)
        val files = contents()
        val text = files.values.joinToString()
        assertContains(text, "coda.Work.load (37)")
        assertContains(text, "java.net.UnknownHostException")
        assertContains(text, "HTTP=401 reason=permission-denied")
        assertFalse(listOf(secret, "Cookie", "Bearer", "HTTP=418", "HTTP=403", "HTTP=998").any { it in text })
        assertContains(files.getValue("summary.txt"), "错误 4")
        assertContains(files.getValue("environment.txt"), "diagnostics.format 2")
        assertEquals(4, log.snapshot().entries.size)
    }

    @Test fun cancelledAndTimedOutOperationsHaveDifferentOutcomes() = runBlocking<Unit> {
        val cancellation = CancellationException("secret")
        assertSame(cancellation, assertFails { log.measure("sync") { throw cancellation } })
        assertFailsWith<TimeoutCancellationException> {
            log.measure("login.qr") { withTimeout(10) { awaitCancellation() } }
        }
        val rows = log.snapshot().entries
        assertEquals(listOf(LogLevel.ERROR, LogLevel.INFO, LogLevel.CANCEL, LogLevel.INFO), rows.map { it.level })
        assertContains(rows.first().raw, "reason=timeout")
        assertFalse(rows.any { "secret" in it.raw })
        assertTrue(rows[2].raw.contains("op=1 ") && rows[3].raw.contains("op=1 "))
    }

    @Test fun filtersRetainExactSevenDayBoundaryAndReadLegacyMultilineRows() {
        log.setLimits(14, 20, 1024)
        val now = Instant.now()
        val lastWeek = now.minus(7, ChronoUnit.DAYS)
        val file = folder.resolve("logs/previous.log")
        file.parentFile.mkdirs()
        file.writeText("""${lastWeek.minusMillis(1)}  startup
$lastWeek  plugins.refresh  java.io.IOException
    coda.online.Gateway.call (44)
    https://example.com/private
$now  sync.cancelled  java.util.concurrent.CancellationException
$now  download.cover.timeout
$now  login.validate
$now  resolution.getaudiosource
$now  artwork.retry  java.io.IOException
""")
        log.event("performance.ui.slow")
        val all = log.snapshot().entries
        assertEquals(8, all.size)
        assertEquals("performance.ui.slow", LogFilter(range = LogRange.Current).select(all, log.session, now).single().name)
        val week = LogFilter(range = LogRange.Week).select(all, log.session, now)
        assertEquals(6, week.size)
        assertEquals(listOf("封面","音源","账号","下载","同步","插件"), week.map { it.category })
        assertEquals(2, week.count { it.level == LogLevel.ERROR })
        assertEquals(LogLevel.CANCEL, week.single { it.category == "同步" }.level)
        val rows = LogFilter("gateway", "插件", LogLevel.ERROR, LogRange.Week).select(all, log.session, now)
        assertContains(rows.single().raw, "(44)")
        log.export(zip, rows)
        val selected = contents()
        assertEquals(setOf("summary.txt","environment.txt","previous.log","coda.jsonl"), selected.keys)
        assertContains(selected.getValue("previous.log"), "plugins.refresh")
        assertFalse(selected.values.any { "example.com" in it || "login.validate" in it })
        log.clear()
        log.export(zip, rows)
        assertFalse(contents().values.any { "plugins.refresh" in it })
    }

    @Test fun queuedWritesFinishBeforeSnapshotClearAndClose() = runBlocking<Unit> {
        coroutineScope {
            repeat(6) {
                launch(Dispatchers.Default) { repeat(60) {
                    log.record("plugins.refresh.completed", operation = log.nextOperation())
                } }
            }
        }
        val before = log.snapshot()
        assertEquals(360, before.entries.size)
        assertEquals(360, before.entries.map { it.raw.substringAfter("op=").substringBefore(' ') }.distinct().size)
        assertEquals(0L, before.dropped)
        log.clear()
        log.event("shutdown")
        log.close()
        assertEquals(listOf("shutdown"), Diagnostics(folder).use { it.snapshot().entries.map { row -> row.name } })
    }

    @Test fun rotationPreservesWholeRecordsAndProtectsTheActiveFiles() {
        val failure = IllegalStateException("private").apply {
            stackTrace = Array(6) { StackTraceElement("coda.RepeatedFrame", "longOperationName", "unused", 100 + it) }
        }
        repeat(16) {
            repeat(100) { log.record("library.scan.failed", failure, operation = log.nextOperation()) }
            log.snapshot() // flush every 100 records to distinguish rotation from overload
        }
        val rows = log.snapshot()
        assertEquals(setOf("coda.log", "previous.log"), rows.files.keys)
        assertContains(rows.entries.first().raw, "op=1600 ")
        for ((name, entries) in rows.files) {
            val file = File(folder, "logs/$name")
            assertTrue(file.length() in 1..512L * 1024)
            assertTrue(entries.all { it.raw.endsWith("(105)") })
            assertFailsWith<IllegalArgumentException> { log.export(file) }
        }
        log.export(zip)
        assertTrue(contents().keys.containsAll(rows.files.keys))
        log.clear()
        assertTrue(log.read().isEmpty())
    }

    @Test fun loggingCannotBreakBusinessOperationsWhenLogFolderIsUnavailable() {
        folder.resolve("logs").writeText("blocked")
        assertEquals(12, log.measure("plugins.subscription") { 12 })
        assertEquals(2L, log.snapshot().writeErrors)
        log.export(zip)
        assertContains(contents().getValue("summary.txt"), "未能写入 2")
        assertTrue(folder.resolve("logs").delete())
        log.event("startup")
        assertEquals("startup", log.snapshot().entries.single().name)
    }

    @Test fun shortUiDelaysAreSampledWithoutHidingStallsOrCountingSuspendTime() {
        val reporter = UiDelayReporter(log)
        fun sample(second: Long, delay: Long, waited: Long = 2_000, stalled: Boolean = false) =
            reporter.completed(second * 1_000_000_000L, waited, delay, stalled)
        sample(0, 99)
        sample(2, 100)
        sample(4, 999)
        sample(6, 1_000)
        sample(8, 3_100, stalled = true)
        sample(31, 202)
        sample(32, 333)
        sample(62, 5_900, waited = 6_000)
        val rows = log.snapshot().entries.reversed()
        assertEquals(listOf("performance.ui.brief.slow", "performance.ui.slow", "performance.ui.recovered",
            "performance.ui.brief.slow"), rows.map { it.name })
        assertEquals(listOf("100ms", "1000ms", "3100ms", "333ms"), rows.map { it.details })
        assertEquals(LogLevel.WARN, rows.first().level)
        assertEquals("性能", rows.first().category)
    }
}

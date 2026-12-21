// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.test.*

class DiagnosticExportTest {
    private val dir = Files.createTempDirectory("private-export-name").toFile()
    private val target = dir.resolve("diagnostics")
    private val stamp = "2026-01-01T00:00:00Z"
    private val previous = checkNotNull(DiagnosticEntry.parse("$stamp  startup"))
    private val error = checkNotNull(DiagnosticEntry.parse(
        "$stamp [ERROR] run=012345abcdef op=42 item=2  plugins.call.failed 12ms HTTP=401 reason=permission count=3  java.io.IOException\n" +
            "    coda.Example.call (7)\n    https://example.com/private-token"
    )).copy(pluginId = "demo", member = "searchSongs", span = 5L, parent = 3L)
    private val snapshot = LogSnapshot(linkedMapOf("coda.log" to listOf(error), "previous.log" to listOf(previous)), 4, 2)

    @AfterTest fun clean() { dir.deleteRecursively() }

    private fun zipContents() = ZipFile(target).use { zip ->
        zip.entries().asSequence().associate { entry ->
            entry.name to zip.getInputStream(entry).bufferedReader().use { it.readText() }
        }
    }

    @Test fun standaloneAndArchivedJsonUseOneLinePerRecordAndPreserveSafeTraceFields() {
        exportDiagnostics(target, snapshot, null, LogFormat.JSONL)
        val text = target.readText()
        assertFalse("private-token" in text || "private-export-name" in text)
        val lines = target.readLines().map { JSONObject(it) }
        assertEquals(3, lines.size)
        assertEquals("environment", lines.first().getString("type"))
        val event = lines[1]
        assertEquals("event", event.getString("type"))
        assertEquals("012345abcdef:42", event.getString("traceId"))
        assertEquals(5L, event.getLong("spanId"))
        assertEquals(3L, event.getLong("parentId"))
        assertEquals(2, event.getInt("item"))
        assertEquals(12L, event.getLong("elapsedMs"))
        assertEquals(401, event.getInt("httpStatus"))
        assertEquals("permission", event.getString("reason"))
        assertEquals(3, event.getInt("count"))
        assertEquals("demo", event.getJSONObject("plugin").getString("id"))
        assertEquals("searchSongs", event.getJSONObject("plugin").getString("member"))
        assertContains(event.getString("detail"), "coda.Example.call (7)")
        assertFalse(lines.last().has("traceId"))
        assertEquals("startup", lines.last().getString("name"))
        exportDiagnostics(target, snapshot, null)
        val archive = zipContents()
        assertEquals(text, archive.getValue("coda.jsonl"))
        assertContains(archive.getValue("summary.txt"), "记录 2  错误 1")
        assertEquals(error.raw + "\n", archive.getValue("coda.log"))
        assertEquals(previous.raw + "\n", archive.getValue("previous.log"))
    }

    @Test fun streamingRespectsFreshSelectionAndDoesNotCollectEnvironmentWhenDisabled() {
        val saved = snapshot.copy(files = emptyMap(), includeEnvironment = false)
        for (format in LogFormat.entries) {
            var reads = 0
            exportDiagnostics(target, saved, listOf(previous, error), format) {
                reads++
                sequenceOf("previous.log" to listOf(previous))
            }
            assertEquals(if (format == LogFormat.ZIP) 2 else 1, reads)
            val json = when (format) {
                LogFormat.ZIP -> {
                    val files = zipContents()
                    assertFalse("coda.log" in files)
                    assertFalse(files.values.any { "plugins.call.failed" in it || "os.name" in it })
                    assertContains(files.getValue("summary.txt"), "记录 1  错误 0")
                    files.getValue("coda.jsonl")
                }
                LogFormat.JSONL -> target.readText()
                LogFormat.TXT -> {
                    assertEquals(previous.raw + "\n", target.readText())
                    continue
                }
            }
            assertEquals("startup", JSONObject(json.trim().lines().single()).getString("name"))
        }
        exportDiagnostics(target, saved, listOf(error), LogFormat.JSONL)
        assertEquals(0L, target.length())
        exportDiagnostics(target, snapshot, listOf(previous), LogFormat.TXT)
        assertTrue(target.readLines().first().startsWith("# Coda type=environment "))
        assertEquals(previous.raw, target.readLines().last())
    }

    @Test fun invalidationDuringExportNeverReplacesAnExistingFileOrLeavesPartialData() {
        for (format in LogFormat.entries) {
            target.writeText("original")
            var valid = true
            val current = snapshot.copy(valid = { valid }, includeEnvironment = false)
            assertFailsWith<IOException> {
                exportDiagnostics(target, current, null, format) {
                    sequence {
                        yield("coda.log" to listOf(error))
                        valid = false
                    }
                }
            }
            assertEquals("original", target.readText())
            assertEquals(listOf(target), dir.listFiles()!!.toList())
        }
    }
}

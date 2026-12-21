// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.test.*

class LxClipboardTest {
    private val script = "/** @name 测试 */\nconst token = \"secret\"; window.lx.send('inited', {});"
    private val url = "https://api.example.org/source.js?token=secret"

    private fun export(vararg rows: Any) = JSONObject().put("format", "coda.custom-sources")
        .put("version", 1).put("sources", JSONArray(rows.toList()))

    @Test fun plainHttpIsAvailableOnlyForInteractiveImports() {
        val url = "http://public.example.org:8080/script.js?token=private"
        assertEquals(listOf(url), pluginLinks(url, manual = true))
        assertEquals(url, assertIs<LxClipboardItem.Link>(parseLxClipboard(url, manual = true).single()).url)
        for (bad in listOf("http://localhost", "http://127.0.0.1", "http://8.8.8.8",
            "http://user@public.example.org", "http://public.example.org/file#fragment")) {
            assertFails { pluginLinks(bad, manual = true) }
            assertFails { parseLxClipboard(bad, manual = true) }
        }
    }

    @Test fun plainScriptIsOneUntrustedItem() {
        for (raw in listOf("\uFEFF$script\r\n","  $script\n",script)) {
            val item = assertIs<LxClipboardItem.Script>(parseLxClipboard(raw).single())
            assertEquals(CustomSourceScript.decode(raw.toByteArray()), item.text)
            assertNull(item.origin)
            assertTrue(item.enabled)
            assertFalse(item.toString().contains("secret"))
        }
    }

    @Test fun linksPreserveOrderAndQueryWithoutPrintingThem() {
        val items = parseLxClipboard("  $url\r\n\r\n HTTPS://CDN.EXAMPLE.ORG/other.js ")
        assertEquals(listOf(url, "https://cdn.example.org/other.js"), items.map { assertIs<LxClipboardItem.Link>(it).url })
        assertFalse(items.toString().contains("secret"))
        assertEquals(16, parseLxClipboard(List(16) { url }.joinToString("\n")).size)
        rejected(List(17) { url }.joinToString("\n"))
    }

    @Test fun unsafeAddressesNeverFallBackToScripts() {
        for (bad in listOf("http://api.example.org", "https://192.168.1.2", "https://localhost",
            "https://user:secret@api.example.org", "file:///C:/source.js", "C:\\source.js", "/tmp/script.js")) {
            rejected(bad)
            rejected("$url\n$bad")
            rejected(export(JSONObject().put("script", script).put("sourceURL", bad)).toString())
        }
    }

    @Test fun androidExportKeepsScriptOriginAndEnablementOnly() {
        val rows = export(
            JSONObject().put("name", "测试").put("script", script).put("sourceURL", url).put("isEnabled", false),
            JSONObject().put("script", "  $script").put("sourceURL", JSONObject.NULL).put("isEnabled", true),
            JSONObject().put("script", script).put("automatic", true).put("hosts", "*")
        )
        val items = parseLxClipboard(rows.toString()).map { assertIs<LxClipboardItem.Script>(it) }
        assertEquals(listOf(script, "  $script", script), items.map { it.text })
        assertEquals(listOf(url, null, null), items.map { it.origin })
        assertEquals(listOf(false, true, false), items.map { it.enabled })
        assertFalse(items.toString().contains("secret"))
    }

    @Test fun malformedBatchesFailBeforeReturningAnyItems() {
        val row = JSONObject().put("script", script)
        for (bad in listOf("", "  ", "[]", "<html>", "{secret", export().toString(),
            export(row).put("format", "secret").toString(), export(row).put("version", 2).toString(),
            export(row).put("version", "1").toString(), export(row).toString() + " secret",
            export(row, "secret").toString(), export(row, JSONObject().put("script", 1)).toString(),
            export(row, JSONObject().put("script", " ")).toString(),
            export(JSONObject().put("script", script).put("isEnabled", "true")).toString(),
            export(*Array(17) { row }).toString())) rejected(bad)
        assertEquals(16, parseLxClipboard(export(*Array(16) { row }).toString()).size)
    }

    @Test fun scriptLimitCountsUtf8Bytes() {
        val limit = "é".repeat(CustomSourceScript.MAX_BYTES / 2)
        assertEquals(1, parseLxClipboard(limit).size)
        rejected(limit + "a")
        rejected(export(JSONObject().put("script", limit + "a")).toString())
    }

    private fun rejected(input: String) {
        val failure = assertFailsWith<IOException> { parseLxClipboard(input) }
        assertFalse(failure.stackTraceToString().contains("secret"))
    }

    @Test fun pluginLinkBatchValidatesAllLinesAndKeepsSignedQueriesPrivate() {
        val other = "https://example.org/package.codaplugin"
        val data = "\uFEFF$url\r\n\n $other \n HTTPS://EXAMPLE.ORG/package.codaplugin \n$url&next=1"
        assertEquals(listOf(url, other, "$url&next=1"), pluginLinks(data))
        for (bad in listOf("http://example.org", "https://127.0.0.1", "file:///script.js", "https://user@example.org")) {
            val issue = assertFailsWith<IllegalArgumentException> { pluginLinks("$url\n\n$bad?token=secret") }
            assertTrue(issue.message.orEmpty().contains("第 3 行"))
            assertFalse(issue.message.orEmpty().contains("secret"))
        }
        assertFailsWith<IllegalArgumentException> { pluginLinks(List(PLUGIN_BATCH_LIMIT + 1) { url }.joinToString("\n")) }
        assertFailsWith<IllegalArgumentException> { pluginLinks("x".repeat(LINK_INPUT_LIMIT + 1)) }
        for (ext in listOf("codaplug", "CODAPLUGIN", "js", "ZIP", "json")) assertTrue(pluginFile("test.$ext"))
        assertFalse(pluginFile("test.js.mp3"))
    }
}

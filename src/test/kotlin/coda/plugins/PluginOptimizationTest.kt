// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.*

class PluginOptimizationTest {
    @Test fun largeStorageStillSkipsNoOpsAndDoesNotReuseAnOldEncoding() {
        var saves = 0
        val data = PluginData(JSONObject()) { saves++ }
        val large = "歌".repeat(100_000)
        for (value in listOf("small", large, large, "small", "small")) {
            data.edit("storage") { it.put("items", value) }
        }
        assertEquals(3, saves)
        assertEquals("small", data.readKey("storage", "items"))
    }

    @Test
    fun pluginDataSkipsUnchangedSavesAndIsolatesClonedValues() {
        var saves = 0
        val initial = JSONObject().put(
            "storage",
            JSONObject()
                .put("count", 1)
                .put("nested", JSONObject().put("items", JSONArray().put("a"))),
        )
        val data = PluginData(initial) { saves++ }

        assertEquals(listOf("count", "nested").toSet(), data.keys("storage").toSet())
        val nestedRead = assertIs<JSONObject>(data.readKey("storage", "nested"))
        nestedRead.getJSONArray("items").put("tampered")
        assertEquals(1, (data.readKey("storage", "nested") as JSONObject).getJSONArray("items").length())

        // No-op edit should skip redundant persistence encryption/writes.
        data.edit("storage") { section ->
            section.put("count", 1)
        }
        assertEquals(0, saves)

        // Mutating a section saves once, while subsequent identical edits skip again.
        data.edit("storage") { section ->
            section.put("count", 2)
        }
        assertEquals(1, saves)

        data.edit("storage") { section ->
            section.put("count", 2)
        }
        assertEquals(1, saves)
    }

    @Test
    fun pluginCookiesSkipsUnchangedWritesAndFormatsOrderedHeader() {
        var jar = JSONArray()
        var writes = 0
        val cookies = PluginCookies(
            read = { jar },
            write = { updated ->
                jar = updated
                writes++
            },
            allowed = { host -> host == "example.org" || host.endsWith(".example.org") },
            now = { 1_000L },
        )

        val apiUrl = "https://api.example.org/v1/search".toHttpUrl()
        assertNull(cookies.header(apiUrl))
        assertEquals(0, (cookies.call("cookies.list", JSONArray()) as JSONArray).length())
        assertEquals(0, writes)

        // Setting two cookies persists them once per change.
        cookies.call(
            "cookies.set",
            JSONArray().put(
                JSONObject()
                    .put("name", "root")
                    .put("value", "1")
                    .put("domain", "example.org")
                    .put("path", "/")
                    .put("expires", 60_000L),
            ),
        )
        cookies.call(
            "cookies.set",
            JSONArray().put(
                JSONObject()
                    .put("name", "v1")
                    .put("value", "2")
                    .put("domain", "example.org")
                    .put("path", "/v1")
                    .put("expires", 60_000L),
            ),
        )
        assertEquals(2, writes)
        assertEquals("v1=2; root=1", cookies.header(apiUrl))
        assertEquals(2, writes)

        // Repeating identical cookies.set or missing cookies.remove must not rewrite the vault.
        cookies.call(
            "cookies.set",
            JSONArray().put(
                JSONObject()
                    .put("name", "v1")
                    .put("value", "2")
                    .put("domain", "example.org")
                    .put("path", "/v1")
                    .put("expires", 60_000L),
            ),
        )
        cookies.call("cookies.remove", JSONArray().put("missing").put("example.org"))
        assertEquals(2, writes)

        // Updating via Set-Cookie writes once; re-receiving identical Set-Cookie skips rewriting.
        val setHeader = "v1=3; Domain=example.org; Path=/v1; Expires=Fri, 01 Jan 2027 00:00:00 GMT"
        cookies.receive(apiUrl, listOf(setHeader))
        assertEquals(3, writes)
        assertEquals("v1=3; root=1", cookies.header(apiUrl))

        cookies.receive(apiUrl, listOf(setHeader))
        assertEquals(3, writes)
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import kotlin.test.*

class LxScriptHttpTest {
    @Test fun pluginCleartextDoesNotTouchCookiesOrAcceptHttpsDowngrades() {
        val saved = JSONArray()
        val cookies = PluginCookies({ saved }, { fail("Unexpected cookie write") }, { true })
        val calls = mutableListOf<String>()
        val origin = "http://media.example.org"
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor {
            val request = it.request()
            calls.add(request.url.scheme)
            assertNull(request.header("Cookie"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                .body("music".toResponseBody()).apply {
                    if (request.url.isHttps) code(302).header("Location", origin)
                    else code(200).header("Set-Cookie", "private=bad; Path=/")
                }.build()
        }.build()
        val http = PluginHttp(cookies, { it.toHttpUrl() }, {}, client = { _, _, _ -> client })
        fun read(url: String) = http.execute(Request.Builder().url(url).build(), null, true, "follow", 5_000)
        val result = read(origin)
        assertEquals(200, result.getInt("status"))
        assertTrue(result.getJSONArray("setCookies").isEmpty)
        assertFalse(result.getJSONObject("headers").has("set-cookie"))
        assertFailsWith<PluginFailure> { read("https://media.example.org") }
        assertEquals(listOf("http", "https"), calls)
    }

    @Test fun trustedPluginAllowsOnlyAnonymousPublicReadsAcrossRedirects() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"demo","name":"Demo","main":"entry.js","version":"1.0.0","permissions":["net"],
             "sources":[{"id":"demo","name":"Demo","requires":["search@1","playback.audio@1"]}]}
        """))
        val denied = "http://blocked.example.org"
        val grants = PluginGrants(setOf("net"), addresses = mapOf(denied to AddressGrant.deny(denied)), httpMode = HttpMode.Public)
        val record = PluginRecord(manifest,"digest",null,"local",null,true,true,mapOf("demo" to SourceMode.Enabled),grants)
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor {
            val request = it.request()
            assertNull(request.header("Cookie"))
            assertNull(request.header("Authorization"))
            requests += request.url.host
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("OK")
                .body("response".toResponseBody()).apply {
                    when (request.url.encodedPath) {
                        "/go" -> code(302).header("Location", "http://new.example.org:8080/next")
                        "/blocked" -> code(302).header("Location", denied)
                        else -> code(200)
                    }
                }.build()
        }.build()
        fun request(url: String, verb: String = "GET", header: String = "Accept", login: Boolean = false, account: String? = null) {
            val access = PluginAccess(record,"demo",account,emptyMap(),PluginData(JSONObject()) {}) { true }
            val net = PluginNetwork(access,login) { _, _, check -> check(); client }
            val options = JSONObject().put("url",url).put("method",verb).put("headers",JSONObject().put(header,"test"))
            net.call("net.fetch",JSONArray().put(options)) { _,_ -> }
        }
        val start = "http://api.example.org"
        request("$start/go")
        request(start, verb = "HEAD")
        assertFailsWith<PluginFailure> { request("$start/blocked") }
        for (target in listOf("http://127.0.0.1","http://10.1.2.3","http://8.8.8.8","http://host.local",
            "http://user:pass@api.example.org",denied,"https://api.example.org")) {
            assertFailsWith<PluginFailure> { request(target) }
        }
        for (header in listOf("Authorization","Cookie","X-Api-Key")) {
            assertFailsWith<PluginFailure> { request(start,header = header) }
        }
        assertFailsWith<PluginFailure> { request(start,verb = "POST") }
        assertFailsWith<PluginFailure> { request(start,login = true) }
        assertFailsWith<PluginFailure> { request(start,account = "account") }
        assertEquals(listOf("api.example.org","new.example.org","api.example.org","api.example.org"), requests)
    }

    @Test fun cleartextIsAnonymousAndCannotBeReachedByDowngrade() {
        val address = "http://media.example.org/path"
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor {
            calls++
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("music".toResponseBody()).build()
        }.build()
        fun request(method: String, header: String) = LxScriptHttp.exchange(
            JSONObject().put("method", method).put("url", address)
                .put("headers", JSONObject().put(header, "value")),
            "id", { assertEquals(address, it.toString()) }, { _, _ -> }, {}, { _, _ -> },
            { System.nanoTime() + 5_000_000_000L }, client,
        )
        assertEquals("music", request("GET", "Accept").getJSONObject("response").getString("body"))
        for (name in listOf("Authorization", "cookie", "X-Api-Key")) {
            assertFailsWith<PluginFailure> { request("GET", name) }
        }
        assertFailsWith<PluginFailure> { request("POST", "Accept") }
        assertFailsWith<PluginFailure> {
            lxRedirect(302, "GET", address, lxHttpsUrl("https://media.example.org")) { fail("Unexpected prompt") }
        }
        assertEquals(1, calls)
    }
}

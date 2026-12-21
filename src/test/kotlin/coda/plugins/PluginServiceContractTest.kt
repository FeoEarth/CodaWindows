// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

/** Exercise the production host bridge through the last OkHttp request, without sending credentials. */
class PluginServiceContractTest {
    private val endpoint = "https://gate.example.org/tenant/custom"
    private val captured = mutableListOf<Request>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        captured.add(request)
        val response = if (request.url.toString() == endpoint)
            """{"ok":true,"x-helios":"abc","x-medusa":"def","signature":"sign","debug":"ignored"}"""
        else """{"result_groups":[],"has_more":false}"""
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response.toResponseBody()).build()
    }.build()

    private fun network(record: PluginRecord, credentials: Map<String, String> = emptyMap()): PluginNetwork {
        val source = record.manifest.sources.first().id
        val access = PluginAccess(record, source, record.active(source), credentials, PluginData(JSONObject()) {}) { true }
        return PluginNetwork(access) { _, _, check -> check(); client }
    }

    private fun document() = JSONObject("""
        {"coda":1,"id":"atlas","version":"8.9.0","name":"Atlas","main":"test.js","permissions":["net"],
         "hosts":["*.example.org"],"sources":[{"id":"radio","name":"R","requires":["search@1"]}],
         "android":{"services":[{"id":"first","protocol":"http-signature@1","source":"radio",
           "route":"https://origin.example.org/sign","target":"https://api.example.org/search"},
           {"id":"second","protocol":"http-signature@1","source":"radio",
           "route":"https://origin.example.org/second","target":"https://api.example.org/radio"}]}}
    """)

    @Test fun independentSignerCannotEscapeSourcePathConsentOrRedirectPolicy() {
        val m = PluginManifest.parse(document())
        val spec = m.services.first()
        val config = ServiceBinding(spec, "bytes", endpoint, null, true)
        val record = PluginRecord(m, "bytes", null, "local", null, true, true,
            mapOf("radio" to SourceMode.Enabled), PluginGrants(m.permissions,m.hosts), mapOf(spec.id to config))
        val host = network(decodePluginRecord(record.encodeRecord()))
        val payload = """{"url":"https://api.example.org/search?q=music","method":"GET","body":"","headers":{},"ts_ms":1721234567890}"""
        fun call(text: String, route: String = spec.route.toString(), verb: String = "POST"): JSONObject {
            val options = JSONObject().put("url", route).put("method", verb).put("cookies", false)
                .put("redirect", "manual").put("headers", JSONObject().put("Content-Type", "application/json"))
            val args = JSONArray().put(options).put(Base64.getEncoder().encodeToString(text.toByteArray()))
            return host.call("net.fetch", args) { _, _ -> } as JSONObject
        }
        val encoded = call(payload).getString("body")
        assertEquals("""{"signature":"sign"}""", Base64.getDecoder().decode(encoded).decodeToString())
        assertEquals(endpoint, captured.single().url.toString())
        for (changed in listOf(payload.replace("search", "admin"), payload.replace("q=", "token="),
                payload.replace("{}", """{"Cookie":"session=unbound"}"""), payload.replace("GET", "POST"),
                payload.replace("GET", """GET","method":"GET"""), payload + "{}")) {
            assertThrows(PluginFailure::class.java) { call(changed) }
        }
        for (route in listOf("https://origin.example.org:443/sign", "https://origin.example.org/sign?other=1",
                "https://origin.example.org/%73ign", "https://origin.example.org/second")) {
            assertThrows(PluginFailure::class.java) { call(payload, route) }
        }
        assertThrows(PluginFailure::class.java) { call(payload, verb = "PUT") }
        assertEquals(1, captured.size)
        assertThrows(PluginFailure::class.java) {
            network(record.copy(grants = record.grants.copy(hosts = emptySet()))).access.apply {
                PluginNetworkPolicy.url(spec.target.toString(), ::allowsHost, hosts)
            }
        }
    }

    @Test fun undeclaredTargetDuplicateRouteOrUnknownProtocolFailsAtIntake() {
        for ((key, value) in listOf("id" to "second", "source" to "other", "target" to "https://unknown.example/path",
                "route" to "https://origin.example.org/second", "protocol" to "unknown@2",
                "endpoint" to "https://127.0.0.1/sign", "endpoint" to "https://user:secret@abc.example.org/")) {
            val doc = document()
            doc.getJSONObject("android").getJSONArray("services").getJSONObject(0).put(key, value)
            assertThrows(IllegalArgumentException::class.java) { PluginManifest.parse(doc) }
        }
    }

    @Test fun redirectAuthorizesEachHopAndNeverReplaysSensitiveHeadersOrBody() {
        val m = PluginManifest.parse(document())
        val record = PluginRecord(m, "bytes", null, "local", null, true, true,
            mapOf("radio" to SourceMode.Enabled), PluginGrants(m.permissions,m.hosts))
        val access = PluginAccess(record,"radio",null,emptyMap(),PluginData(JSONObject()) {}) { true }
        var location = "https://music.example.org/next"
        var status = 302
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            captured += request
            val first = request.url.encodedPath == "/start"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (first) status else 200).body("".toResponseBody()).apply {
                    if (first) header("Location",location)
                }.build()
        }.build()
        val network = PluginNetwork(access) { _, _, _ -> transport }
        val headers = JSONObject().put("Authorization","Bearer private").put("Cookie","private=1")
            .put("Host","bogus").put("X-Token","private").put("Range","bytes=0-")
        fun request(method:String = "GET", redirect: String = "follow"):JSONObject {
            captured.clear()
            val options = JSONObject().put("url","https://api.example.org/start").put("method",method)
                .put("headers",headers).put("redirect",redirect)
            val args = JSONArray().put(options).put(if (method == "GET") JSONObject.NULL else "YQ==")
            return network.call("net.fetch",args) { _, _ -> } as JSONObject
        }
        assertTrue(request().getBoolean("redirected"))
        assertEquals(2,captured.size)
        assertNull(captured.first().header("Host"))
        for (name in listOf("Authorization","Cookie","X-Token")) assertNull(captured.last().header(name))
        assertEquals("bytes=0-",captured.last().header("Range"))
        assertEquals(302,request(redirect="manual").getInt("status"))
        assertEquals(1,captured.size)
        for (target in listOf("https://unreviewed.example.net/","https://origin.example.org/sign",
            "https://127.0.0.1/admin","http://api.example.org/path")) {
            location = target
            assertThrows(PluginFailure::class.java) { request() }
            assertEquals(1,captured.size)
        }
        status = 307
        location = "https://api.example.org/next"
        assertThrows(PluginFailure::class.java) { request("POST") }
        assertEquals(1,captured.size)
    }

    @Test fun signedServiceStatusAndTokenIsolation() {
        for ((status,code) in listOf(401 to "signer-token-required",403 to "signer-forbidden",
                429 to "rate-limited",500 to "signer-unavailable",307 to "signer-protocol")) {
            assertEquals(code,assertThrows(PluginFailure::class.java) { PluginSignerRoute.checkStatus(status) }.code)
        }
        assertEquals("signer-token-rejected",assertThrows(PluginFailure::class.java) {
            PluginSignerRoute.checkStatus(401,true)
        }.code)
        val m = PluginManifest.parse(document())
        val request = Request.Builder().url(endpoint).header("Authorization","Bearer private-fixture").build()
        assertThrows(PluginFailure::class.java) {
            PluginSignerRoute.result(m.services.first(),"""{"signature":"private-fixture"}""".toByteArray(),request)
        }
        val spec = m.services.first().copy(protocol="sodam@1")
        val result = PluginSignerRoute.result(spec,
            """{"headers":{"X-Helios":"abc","X-Medusa":"xyz"},"log":"private-fixture"}""".toByteArray(),request)
        val fields = JSONObject(result.decodeToString())
        assertEquals(setOf("x-helios","x-medusa"),fields.keySet())
        assertEquals("rate-limited",assertThrows(PluginFailure::class.java) {
            PluginSignerRoute.result(spec,"""{"ok":false,"code":"RATE_LIMITED"}""".toByteArray(),request)
        }.code)
    }

    @Test fun uploadedSliceReportsExactBytesAndInvalidatesWhenChanged() {
        val file = kotlin.io.path.createTempFile().toFile()
        try {
            file.writeText("abcdef")
            val handles = PluginHandles()
            val id = handles.register(file)
            val progress = mutableListOf<Pair<Long,Long>>()
            val upload = PluginUpload(handles[id],1,4,{}) { sent, total -> progress += sent to total }
            val buffer = okio.Buffer()
            upload.writeTo(buffer)
            assertEquals("bcde",buffer.readUtf8())
            assertEquals(4L to 4L,progress.last())
            assertTrue(upload.isOneShot())
            assertThrows(IllegalArgumentException::class.java) { PluginUpload(handles[id],4,3,{}) { _, _ -> } }
            file.writeText("changed")
            file.setLastModified(System.currentTimeMillis()+2000)
            assertThrows(Exception::class.java) { upload.writeTo(buffer) }
            handles.release(id)
            assertThrows(PluginFailure::class.java) { handles[id] }
        } finally { file.delete() }
    }
}

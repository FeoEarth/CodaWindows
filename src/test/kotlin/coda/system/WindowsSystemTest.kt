// SPDX-License-Identifier: AGPL-3.0-or-later
// Includes cases adapted from FeoEarth/CodaAndroid PluginWebPageTest.
package coda.system

import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Platform
import com.sun.jna.WString
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.*

class WindowsSystemTest {
    private val hosts = setOf("auth.example.org", "*.verify.example.org")
    private val options = JSONObject().put("url","https://auth.example.org/login?private=1")
        .put("fetchHosts",JSONArray().put("One.Verify.Example.org"))
    private fun policy() = WebPolicy(hosts, { it.encodedPath == "/signer" }, options)

    @Test fun singleInstanceForwardsUnicodeAndReleasesLock() {
        val dir = Files.createTempDirectory("coda-launch")
        val args = listOf("C:\\音乐\\hello world.flac", "coda://open?name=a%20b")
        val received = CompletableFuture<List<String>>()
        try {
            SingleInstance(dir).use { first ->
                assertTrue(first.start(emptyList()) { received.complete(it) })
                SingleInstance(dir).use { second ->
                    assertFalse(second.start(args) { fail() })
                }
                assertEquals(args,received.get(2,TimeUnit.SECONDS))
            }
            SingleInstance(dir).use { assertTrue(it.start(emptyList()) { fail() }) }
            assertFalse(Files.exists(dir.resolve("desktop.endpoint")))
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun nativeCallbackUsesWideStringsAndIntegerDecision() {
        val callback = WindowsEvent { type, data ->
            if (type.toString() == "nav" && data.toString() == "登录 🎵") 1 else 0
        }
        val entry = Function.getFunction(CallbackReference.getFunctionPointer(callback))
        assertEquals(1,entry.invokeInt(arrayOf(WString("nav"),WString("登录 🎵"))))
        assertEquals(0,entry.invokeInt(arrayOf(WString("resource"),WString("登录 🎵"))))
        java.lang.ref.Reference.reachabilityFence(callback)
    }

    @Test fun emptyAndRejectedResourcesHaveDifferentNativeStatuses() {
        val commands = mutableListOf<List<Any?>>()
        val native = java.lang.reflect.Proxy.newProxyInstance(
            WindowsNative::class.java.classLoader, arrayOf(WindowsNative::class.java)
        ) { _, method, args ->
            assertEquals("codaResource", method.name)
            commands.add(args.toList())
            1
        } as WindowsNative
        assertTrue(native.respondResource(7, "asset-1", "text/css", byteArrayOf()))
        assertTrue(native.respondResource(7, "asset-2", "text/css", null, cors = true))
        assertTrue(native.respondResource(7, "asset-3", "text/css", byteArrayOf(1), cors = true))
        assertEquals(listOf(0, 0, 1), commands.map { it[6] })
        assertEquals(listOf(200, 403, 200), commands.map { it[5] })
        assertEquals(listOf(0, 0, 1), commands.map { it[4] })
        assertEquals("text/plain", commands[1][2].toString())
        assertNull(commands[1][3])
        assertContentEquals(byteArrayOf(1), commands[2][3] as ByteArray)
    }

    @Test fun crossOriginAssetsRequireASingleMatchingGrant() {
        val page = policy()
        fun allowed(vararg values: String) = page.allowsAnonymousAsset(okhttp3.Headers.Builder().apply {
            values.forEach { add("Access-Control-Allow-Origin", it) }
        }.build())
        assertTrue(allowed("*"))
        assertTrue(allowed("https://auth.example.org"))
        assertFalse(allowed())
        assertFalse(allowed("null"))
        assertFalse(allowed("https://auth.example.org.evil.com"))
        assertFalse(allowed("https://auth.example.org, *"))
        assertFalse(allowed("https://auth.example.org", "*"))
    }

    @Test fun onlyTransientAnonymousScriptDownloadsCanBeRetried() {
        val page = policy()
        fun retry(code: Int, url: String = "https://one.verify.example.org/init.js", later: Boolean = false,
                  cookie: Boolean = false): Boolean {
            val request = okhttp3.Request.Builder().url(url).apply { if (cookie) header("Cookie", "a=b") }.build()
            val response = okhttp3.Response.Builder().request(request).code(code).message("fixture")
                .protocol(okhttp3.Protocol.HTTP_1_1).apply { if (later) header("Retry-After", "60") }.build()
            return page.retryScript(response)
        }
        for (code in listOf(502, 503, 504)) assertTrue(retry(code))
        for (code in listOf(200, 403, 404, 429)) assertFalse(retry(code))
        assertFalse(retry(503, later = true))
        assertFalse(retry(503, cookie = true))
        assertFalse(retry(503, "https://auth.example.org/init.js"))
        assertFalse(retry(503, "https://one.verify.example.org/send_code"))
    }

    @Test fun onlyExactFetchOriginsAndSafeHeaders() {
        val page = policy()
        val data = JSONObject().put("url","https://auth.example.org/")
        assertEquals("GET",page.request(data,"browser",false).method)
        assertFailsWith<WebFailure> { page.request(data,"browser",true) }
        for (url in listOf("https://two.verify.example.org/", "https://one.verify.example.org:8443/",
                "https://u:p@one.verify.example.org/", "https://one.verify.example.org.evil.com/",
                "https://one.verify.example.org/signer","http://one.verify.example.org/","https://127.0.0.1/")) {
            assertFailsWith<WebFailure> { page.request(data.put("url",url),"browser",true) }
        }
        data.put("url","https://one.verify.example.org/path").put("method","POST")
            .put("headers",JSONObject().put("Cookie","bad").put("X-Test","ok")
                .put("Sec-Fetch-Mode","bad").put("Origin","bad").put("Host","bad"))
        val sent = page.request(data,"browser",true)
        assertEquals("https://auth.example.org",sent.header("Origin"))
        assertEquals("ok",sent.header("X-Test"))
        assertNull(sent.header("Cookie"))
        assertNull(sent.header("Sec-Fetch-Mode"))
        assertNull(sent.header("Host"))
        assertFailsWith<IllegalArgumentException> { page.request(data.put("method","DELETE"),"browser",true) }
        options.put("userAgent","bad\r\nCookie: secret")
        assertFailsWith<IllegalArgumentException> { policy() }
    }

    @Test fun loginCompletionDoesNotDumpIdentityProviderCookies() {
        options.put("finish",JSONObject().put("cookie","sid").put("button","skip"))
        val login = LoginDestination(options)
        assertFalse(login.confirmButton)
        val page = WebPolicy(hosts,{ false },options,login)
        fun row(name: String, host: String) = JSONObject().put("domain",host).put("name",name)
            .put("path","/").put("value","test")
        val result = page.export(JSONArray().put(row("sid","one.verify.example.org"))
            .put(row("sid",".example.org")).put(row("access","auth.example.org"))
            .put(row("sid",".auth.example.org")).put(row("sid","auth.example.org")))
        assertEquals(1,result.length())
        assertEquals("auth.example.org",result.getJSONObject(0).getString("domain"))
        assertEquals("sid",result.getJSONObject(0).getString("name"))
        options.put("cookies",JSONArray().put(row("seed","unrelated.example.org")))
        assertFailsWith<WebFailure> { WebPolicy(hosts,{ false },options,login) }
    }

    @Test fun callbackPrefixCannotMatchSiblingHost() {
        options.put("finish",JSONObject().put("urlPrefix","https://auth.example.org/finished"))
        val policy = WebPolicy(hosts,{ false },options,LoginDestination(options))
        assertTrue(policy.reached("https://auth.example.org/finished?code=1"))
        assertFalse(policy.reached("https://auth.example.org.other.org/finished?code=1"))
        assertFalse(policy.reached("https://auth.example.org/not-finished"))
    }

    private fun callback(port: Int): WebSessionCallback {
        val target = "http://127.0.0.1:$port/return"
        val initial = browserUrl("https://auth.example.org/start").newBuilder()
            .addQueryParameter("response_type","code").addQueryParameter("redirect_uri",target)
            .addQueryParameter("state","active").build()
        return WebSessionCallback(initial,listOf(target))
    }

    @Test fun stateAndRedirectAreRequiredTogetherAndCannotBeReplacedWithButton() {
        val callback = "http://127.0.0.1:9857/return"
        val initial = browserUrl("https://auth.example.org/login").newBuilder()
            .addQueryParameter("response_type","code").addQueryParameter("redirect_uri",callback)
        options.put("url",initial.build().toString())
            .put("finish",JSONObject().put("button","确认").put("urlPrefix",callback))
        assertFailsWith<IllegalArgumentException> { LoginDestination(options) }
        options.put("url",initial.addQueryParameter("state","valid").build().toString())
        assertFalse(LoginDestination(options).confirmButton)
        assertNotNull(LoginDestination(options).browserTarget)
        options.put("userAgent","Example/1")
        assertNull(LoginDestination(options).browserTarget)
        options.getJSONObject("finish").put("urlPrefix",callback + "/fake")
        assertFailsWith<IllegalArgumentException> { LoginDestination(options) }
    }

    @Test fun callbackIsOneShotAndRejectsTokenAndStateConfusion() {
        val callback = callback(9921)
        val prefix = "http://127.0.0.1:9921/return?"
        for (query in listOf("code=a&state=x","code=a&state=active&%73tate=active",
                "state=active&access_token=x","code=a&state=active#state=x","state=active&code=a&error=b")) {
            assertFailsWith<WebFailure> { callback.complete(prefix + query) }
        }
        assertTrue(callback.complete(prefix + "state=active&code=ok"))
        assertFailsWith<WebFailure> { callback.complete(prefix + "state=active&code=replayed") }
    }

    @Test fun loopbackRejectsForeignStateThenAcceptsValidRedirect() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val ready = CompletableDeferred<Unit>()
        val response = async { listenForCallback(callback(port),5000) { ready.complete(Unit) } }
        ready.await()
        fun submit(state: String, host: String) = Socket("127.0.0.1",port).use { socket ->
            socket.soTimeout = 2000
            socket.getOutputStream().write(("GET /return?code=abc&state=$state HTTP/1.1\r\n" +
                "Host: $host:$port\r\n\r\n").toByteArray())
            socket.getInputStream().bufferedReader().readLine()
        }
        assertContains(submit("active","wrong.org"),"400")
        assertContains(submit("wrong","127.0.0.1"),"400")
        assertContains(submit("active","127.0.0.1"),"200")
        assertEquals("http://127.0.0.1:$port/return?code=abc&state=active",response.await())
    }

    @Test fun cancellingPendingBrowserUnbindsPort() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val ready = CompletableDeferred<Unit>()
        val job = launch { listenForCallback(callback(port),5000) { ready.complete(Unit) } }
        ready.await()
        job.cancelAndJoin()
        ServerSocket(port).use { assertTrue(it.isBound) }
    }

    @Test fun unavailableRuntimeDoesNotAcknowledgePageOpen() {
        if (Platform.isWindows()) return
        val caller = PluginWeb(hosts,{ fail() })
        val args = JSONArray().put("open").put(JSONObject.NULL).put(options)
        assertEquals("unsupported",assertFailsWith<WebFailure> { caller.call("ui.page",args) }.code)
        caller.close()
        assertEquals("cancelled",assertFailsWith<WebFailure> { caller.call("ui.page",args) }.code)
        assertNull(WebRuntime.version())
    }

    /** Explicit Windows acceptance probe with the staged loader and the actual WebView2 runtime. */
    @Test fun webView2PageAndIsolation() {
        org.junit.Assume.assumeTrue(System.getenv("CODA_TEST_WEBVIEW2") == "1")
        System.getenv("CODA_TEST_WINDOWS_HOME")?.let { System.setProperty("coda.home",it) }
        assertNotNull(WebRuntime.version())
        PluginWeb(hosts,{ "window.answer = 41;" }).use { caller ->
            fun page(op: String, id: String?, value: Any? = null, args: JSONObject = JSONObject()) =
                caller.call("ui.page",JSONArray().put(op).put(id ?: JSONObject.NULL).put(value ?: JSONObject.NULL).put(args))
            val id = page("open",null,options) as String
            page("script",id,"test.js")
            val result = page("evaluate",id,"document.cookie='a=1; path=/'; return await Promise.resolve(window.answer + x);",
                JSONObject().put("x",1)) as Number
            assertEquals(42,result.toInt())
            page("load",id)
            assertEquals("a",(page("cookies",id) as JSONArray).getJSONObject(0).getString("name"))
            assertEquals("page-script",assertFailsWith<WebFailure> { page("evaluate",id,"throw new Error()") }.code)
            page("close",id)
            assertEquals("cancelled",assertFailsWith<WebFailure> { page("show",id) }.code)
            val second = page("open",null,options) as String
            assertEquals(0,(page("cookies",second) as JSONArray).length())
            page("close",second)
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import coda.network.publicHttpClient
import coda.plugins.GetWithBody
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*

class MusicHttpTest {
    private val publicAddress = InetAddress.getByAddress(byteArrayOf(93, 100, 100, 10))
    private val local = InetAddress.getByName("127.0.0.1")
    private val target = "https://music.example.org/library?private=fixture"
    private fun proxy(port: Int) = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", port))
    private fun request(url: String = target) = Request.Builder().url(url).build()
    private fun answers(vararg addresses: InetAddress) = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            assertEquals("music.example.org", hostname)
            return addresses.toList()
        }
    }

    @Test fun onlyStandardPublicHttpsNamesAreEligibleAndEveryHopHasItsOwnRoute() {
        val selected = mutableListOf<String>()
        val observed = mutableListOf<Proxy?>()
        val client = publicHttpClient.newBuilder().dns(answers(publicAddress)).addInterceptor { chain ->
            val req = chain.request()
            observed.add(req.tag(Proxy::class.java))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body("".toResponseBody()).build()
        }.build()
        var choice: Proxy? = proxy(7800)
        val http = MusicHttp(client) { host -> selected.add(host); choice }
        fun send(url: String) = http.newCall(request(url)).execute().close()
        for (url in listOf("http://music.example.org", "https://music.example.org:8443", "https://127.0.0.1",
            "https://localhost", "https://example.local", "https://192.168.1.11", "https://[::1]",
            "https://10.0.0.2", "https://93.100.100.10", "https://name@music.example.org")) send(url)
        assertTrue(selected.isEmpty())
        assertTrue(observed.all { it == null })
        send(target)
        choice = null
        send("https://cdn.example.org/other")
        choice = proxy(7801)
        send(target)
        assertEquals(listOf("music.example.org", "cdn.example.org", "music.example.org"), selected)
        assertEquals(listOf(proxy(7800), null, proxy(7801)), observed.takeLast(3))
    }

    @Test fun proxyNeverReceivesTargetsWithMissingPrivateMixedOrSyntheticDns() {
        val invalid = listOf(emptyList(), listOf(local), listOf(publicAddress, local),
            listOf(InetAddress.getByName("198.18.0.5")), listOf(InetAddress.getByName("192.168.3.11")))
        for (addresses in invalid) {
            val client = publicHttpClient.newBuilder().dns(answers(*addresses.toTypedArray()))
                .addInterceptor { error("Proxy dispatch must follow DNS validation") }.build()
            val http = MusicHttp(client) { proxy(7890) }
            assertFailsWith<UnknownHostException> { http.newCall(request()).execute().close() }
        }
    }

    private fun refusingTunnel(getEntity: Boolean, reply: String = "407 Proxy Authentication Required") {
        ServerSocket(0, 2, local).use { server ->
            server.soTimeout = 5000
            val received = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val lines = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readUntilBlank()
                    socket.getOutputStream().write(("HTTP/1.1 $reply\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray())
                    lines
                }
            }
            thread(isDaemon = true) { received.run() }
            val route = proxy(server.localPort)
            val builder = publicHttpClient.newBuilder().dns(answers(publicAddress)).eventListener(object : EventListener() {
                override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                    assertEquals(route, proxy, "No direct retry")
                    assertEquals(local, inetSocketAddress.address)
                }
            })
            val req = request().newBuilder().header("Cookie", "session=fixture")
                .header("Authorization", "Bearer fixture").header("Proxy-Authorization", "Basic fixture").build()
            if (getEntity) builder.addInterceptor(GetWithBody(req.url, "fixture".toRequestBody()) {})
            val http = MusicHttp(builder.build()) { route }
            assertFailsWith<IOException> { http.newCall(req).execute().close() }
            val headers = received.get(6, TimeUnit.SECONDS)
            assertEquals("CONNECT music.example.org:443 HTTP/1.1", headers.first())
            assertTrue(headers.none { it.contains("fixture") || it.contains("private") ||
                it.contains("cookie", true) || it.contains("authorization", true) })
        }
    }

    private fun java.io.BufferedReader.readUntilBlank(): List<String> = buildList {
        while (size < 32) {
            val line = readLine() ?: error("incomplete CONNECT")
            if (line.isEmpty()) return@buildList
            add(line)
        }
        error("too many proxy headers")
    }

    @Test fun proxyRefusalNeverReplaysOrExposesTheOriginalRequest() = refusingTunnel(false)
    @Test fun getWithBodyUsesTheSameTunnelWithoutSendingItsEntity() = refusingTunnel(true)
    @Test fun proxySuccessCannotReplaceTheTlsHandshake() = refusingTunnel(false, "200 Connection Established")
}

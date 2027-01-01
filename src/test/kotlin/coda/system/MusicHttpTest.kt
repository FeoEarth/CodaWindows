// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import coda.network.publicHttpClient
import coda.network.validatedPublicAddresses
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
    private fun proxy(port: Int, type: Proxy.Type = Proxy.Type.HTTP) =
        Proxy(type, InetSocketAddress.createUnresolved("127.0.0.1", port))
    private fun request(url: String = target) = Request.Builder().url(url).build()
    private fun answers(vararg addresses: InetAddress) = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            assertEquals("music.example.org", hostname)
            return addresses.toList()
        }
    }

    @Test fun publicDnsAllowsTunFakeIpOnlyForCanonicalPublicDomains() {
        val fakeV4 = InetAddress.getByName("198.18.0.5")
        val fakeV6 = InetAddress.getByName("fc00::1")
        val publicV6 = InetAddress.getByName("2408:871a:2100:1::1")
        assertEquals(listOf(publicAddress), validatedPublicAddresses("music.example.org", listOf(publicAddress)))
        assertEquals(listOf(fakeV4), validatedPublicAddresses("MUSIC.EXAMPLE.ORG", listOf(fakeV4)))
        assertEquals(listOf(fakeV6), validatedPublicAddresses("music.example.org", listOf(fakeV6)))
        assertEquals(listOf(fakeV4, fakeV6), validatedPublicAddresses("music.example.org", listOf(fakeV4, fakeV6)))
        assertEquals(listOf(fakeV4, publicV6), validatedPublicAddresses("music.example.org", listOf(fakeV4, publicV6)))
        val invalid = listOf(
            "music.example.org" to emptyList(),
            "music.example.org" to listOf(local),
            "music.example.org" to listOf(InetAddress.getByName("192.168.3.11")),
            "music.example.org" to listOf(InetAddress.getByName("fd00::1")),
            "music.example.org" to listOf(InetAddress.getByName("fc00:4000::1")),
            "music.example.org" to listOf(InetAddress.getByName("100.64.0.1")),
            "music.example.org" to listOf(InetAddress.getByName("103.236.75.83")),
            "music.example.org" to listOf(fakeV4, local),
            "music.example.org" to listOf(fakeV4, InetAddress.getByName("192.168.3.11")),
            "198.18.0.5" to listOf(fakeV4),
            "[fc00::1]" to listOf(fakeV6),
            "localhost" to listOf(fakeV4),
            "router.local" to listOf(fakeV4),
            "nas.lan" to listOf(publicAddress),
        )
        for ((host, addresses) in invalid) {
            assertFailsWith<UnknownHostException>("$host -> $addresses") {
                validatedPublicAddresses(host, addresses)
            }
        }
    }

    @Test fun onlyPublicDomainsAreEligibleAndEveryHopSelectsByScheme() {
        val selected = mutableListOf<Pair<String, String>>()
        val observed = mutableListOf<Proxy?>()
        val client = publicHttpClient.newBuilder().dns(answers(publicAddress)).addInterceptor { chain ->
            val req = chain.request()
            observed.add(req.tag(Proxy::class.java))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body("".toResponseBody()).build()
        }.build()
        var choice: (String) -> Proxy? = { scheme -> if (scheme == "http") proxy(7802) else proxy(7800) }
        val http = MusicHttp(client) { scheme, host -> selected.add(scheme to host); choice(scheme) }
        fun send(url: String) = http.newCall(request(url)).execute().close()
        for (url in listOf("https://127.0.0.1", "https://localhost", "https://example.local",
            "https://192.168.1.11", "https://[::1]", "https://10.0.0.2", "https://198.18.0.5",
            "https://93.100.100.10", "https://name@music.example.org")) send(url)
        assertTrue(selected.isEmpty())
        assertTrue(observed.all { it == null })
        send(target)
        send("http://music.example.org/stream.flac")
        send("https://music.example.org:8443/api")
        choice = { null }
        send("https://cdn.example.org/other")
        choice = { proxy(7801, Proxy.Type.SOCKS) }
        send(target)
        assertEquals(
            listOf("https" to "music.example.org", "http" to "music.example.org",
                "https" to "music.example.org", "https" to "cdn.example.org", "https" to "music.example.org"),
            selected,
        )
        assertEquals(
            listOf(proxy(7800), proxy(7802), proxy(7800), null, proxy(7801, Proxy.Type.SOCKS)),
            observed.takeLast(5),
        )
    }

    @Test fun proxyDelegatesTargetDnsWithoutLocalPrecheck() {
        val observed = mutableListOf<Proxy?>()
        val failingLocalDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("local dns unavailable")
        }
        val client = publicHttpClient.newBuilder().dns(failingLocalDns).addInterceptor { chain ->
            val req = chain.request()
            observed.add(req.tag(Proxy::class.java))
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("ok").body("".toResponseBody()).build()
        }.build()
        val route = proxy(7890)
        val http = MusicHttp(client) { route }
        http.newCall(request()).execute().close()
        assertEquals(listOf<Proxy?>(route), observed)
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
            val failingLocalDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("no local dns")
            }
            val builder = publicHttpClient.newBuilder().dns(failingLocalDns).eventListener(object : EventListener() {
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

    private fun refusingSocks(getEntity: Boolean) {
        ServerSocket(0, 2, local).use { server ->
            server.soTimeout = 5000
            val requestedHost = FutureTask {
                server.accept().use { socket ->
                    socket.soTimeout = 3000
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()
                    // SOCKS5 greeting: VER=5, NMETHODS, METHODS...
                    assertEquals(5, input.read())
                    val nMethods = input.read()
                    input.readNBytes(nMethods)
                    // Reply: VER=5, METHOD=0 (no auth)
                    output.write(byteArrayOf(5, 0))
                    output.flush()
                    // SOCKS5 request: VER=5, CMD=1 (CONNECT), RSV=0, ATYP=3 (DOMAINNAME)
                    val header = input.readNBytes(4)
                    assertEquals(5, header[0].toInt())
                    assertEquals(1, header[1].toInt())
                    assertEquals(3, header[3].toInt())
                    val hostLen = input.read()
                    val host = String(input.readNBytes(hostLen), Charsets.US_ASCII)
                    val portBytes = input.readNBytes(2)
                    val port = ((portBytes[0].toInt() and 0xff) shl 8) or (portBytes[1].toInt() and 0xff)
                    // Reply: connection refused (REP=5)
                    output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    "$host:$port"
                }
            }
            thread(isDaemon = true) { requestedHost.run() }
            val route = proxy(server.localPort, Proxy.Type.SOCKS)
            val failingLocalDns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = throw UnknownHostException("no local dns")
            }
            val builder = publicHttpClient.newBuilder().dns(failingLocalDns)
            val req = request()
            if (getEntity) builder.addInterceptor(GetWithBody(req.url, "fixture".toRequestBody()) {})
            val http = MusicHttp(builder.build()) { route }
            assertFailsWith<IOException> { http.newCall(req).execute().close() }
            assertEquals("music.example.org:443", requestedHost.get(6, TimeUnit.SECONDS))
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
    @Test fun socksProxySendsDomainNameForRemoteDnsResolution() = refusingSocks(false)
    @Test fun getWithBodyUsesSocksProxyWithRemoteDnsResolution() = refusingSocks(true)
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import java.net.InetSocketAddress
import java.net.Proxy
import kotlin.test.*

class DownloadProxyTest {
    private val host = "raw.githubusercontent.com"

    @Test fun applicationProxyMigratesTheExistingChoiceAndDoesNotFallBackOnDamage() {
        val prefs = java.util.prefs.Preferences.userRoot().node("test/${java.util.UUID.randomUUID()}")
        try {
            assertEquals(MusicProxy.SYSTEM, MusicProxy.read(prefs))
            prefs.putBoolean("network.systemProxy", false)
            assertNull(MusicProxy.selection(MusicProxy.read(prefs))("https", host))
            prefs.put(MusicProxy.PREFERENCE, "127.0.0.1:7890")
            val route = MusicProxy.selection(MusicProxy.read(prefs))
            for (scheme in listOf("http", "https"))
                assertEquals(MusicProxy.endpoint("127.0.0.1:7890"), route(scheme, host))
            assertFailsWith<java.net.UnknownHostException> { MusicProxy.selection("bad")("https", host) }
        } finally { prefs.removeNode() }
    }

    @Test fun applicationProxyIsOneValidatedEndpoint() {
        val proxy = assertNotNull(MusicProxy.endpoint("127.0.0.1:7890"))
        assertEquals(Proxy.Type.HTTP, proxy.type())
        assertEquals(7890, (proxy.address() as InetSocketAddress).port)
        assertEquals(Proxy.Type.SOCKS, MusicProxy.endpoint("socks5://[::1]:1080")?.type())
        for (bad in listOf("proxy", "proxy:0", "proxy:65536", "proxy:80/path", "a:1;b:2",
            "https://proxy:80", "http://user:pass@proxy:80", "a:1?x", "socks4://proxy:80"))
            assertNull(MusicProxy.endpoint(bad))
    }

    @Test fun environmentHonoursBypassBoundariesSocksAndRejectsCredentials() {
        val server = "http://127.0.0.1:7890/"
        val target = "images.example.org"
        val matched = assertNotNull(environmentHttpsProxy(target, server, "example.com, example.org:80"))
        assertEquals(Proxy.Type.HTTP, matched.type())
        assertEquals(7890, (matched.address() as InetSocketAddress).port)
        val socks = assertNotNull(environmentHttpsProxy(target, "socks5://127.0.0.1:10808/", null))
        assertEquals(Proxy.Type.SOCKS, socks.type())
        assertEquals(10808, (socks.address() as InetSocketAddress).port)
        val socks6 = assertNotNull(environmentProxy("http", target, "socks5h://[::1]:10809", "other.org:80"))
        assertEquals(Proxy.Type.SOCKS, socks6.type())
        assertEquals("::1", (socks6.address() as InetSocketAddress).hostString)
        assertEquals(10809, (socks6.address() as InetSocketAddress).port)
        for (entry in listOf("*", ".EXAMPLE.ORG", "*.example.org", "example.org", "images.example.org:443")) {
            assertNull(environmentHttpsProxy(target, server, "localhost, $entry"))
        }
        assertNull(environmentProxy("http", target, server, "images.example.org:80"))
        assertNotNull(environmentHttpsProxy("notexample.org", server, ".example.org"))
        for (invalid in listOf(null, "", "https://proxy:3128", "http://user:test@proxy:8080",
            "http://proxy:9090/route", "proxy:8080?redirect", "server:8080;https=proxy:8888")) {
            assertNull(environmentHttpsProxy(target, invalid, null))
        }
    }

    @Test fun manualProxyHonoursSchemeSocksFallbackAndExclusions() {
        val servers = "http=example.org:80;https=127.0.0.1:7890/"
        val proxy = assertNotNull(manualHttpsProxy(host, servers, "<local>;*.example.com"))
        val address = proxy.address() as InetSocketAddress
        assertEquals(Proxy.Type.HTTP, proxy.type())
        assertEquals(7890, address.port)
        assertEquals("127.0.0.1", address.hostString)
        val httpOnly = assertNotNull(manualProxy("http", host, "http=127.0.0.1:7891;socks=127.0.0.1:10808", ""))
        assertEquals(Proxy.Type.HTTP, httpOnly.type())
        assertEquals(7891, (httpOnly.address() as InetSocketAddress).port)
        val socksFallback = assertNotNull(manualProxy("https", host, "http=127.0.0.1:7891;socks=127.0.0.1:10808", ""))
        assertEquals(Proxy.Type.SOCKS, socksFallback.type())
        assertEquals(10808, (socksFallback.address() as InetSocketAddress).port)
        val socksOnly = assertNotNull(manualHttpsProxy(host, "socks=127.0.0.1:10808", ""))
        assertEquals(Proxy.Type.SOCKS, socksOnly.type())
        val ipv6 = assertNotNull(manualHttpsProxy(host, "[::1]:7890", ""))
        assertEquals("::1", (ipv6.address() as InetSocketAddress).hostString)
        assertNull(manualHttpsProxy(host, servers, "*.GitHubUserContent.com;localhost"))
        assertNull(manualHttpsProxy(host, servers, "https://$host:443"))
        assertNull(manualProxy("http", host, servers, "http://$host:80"))
        assertNotNull(manualHttpsProxy(host, "127.0.0.1:7890", ""))
        for (invalid in listOf("http=example.com:3128", "user:pass@example.org:3128", "proxy:123/path", "proxy:0"))
            assertNull(manualHttpsProxy(host, invalid, ""))
    }

    @Test fun bypassMatcherCachePreservesExactAndWildcardRulesAcrossEviction() {
        val servers = "127.0.0.1:7890"
        for (i in 0..40) {
            val bypass = "exact$i.example.net;*.wild$i.example.org"
            assertNull(manualHttpsProxy("EXACT$i.example.net", servers, bypass))
            assertNull(manualHttpsProxy("sub.WILD$i.example.org", servers, bypass))
            assertNotNull(manualHttpsProxy("other.example.org", servers, bypass))
        }
        assertNotNull(manualHttpsProxy("raw.githubusercontent.com", servers, "exact0.example.net"))
        assertNull(manualHttpsProxy("raw.githubusercontent.com", servers, "*.githubusercontent.com"))
    }
}

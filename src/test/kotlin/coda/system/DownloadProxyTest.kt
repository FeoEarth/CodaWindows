// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.*

class DownloadProxyTest {
    private val host = "raw.githubusercontent.com"

    @Test fun environmentHonoursBypassBoundariesAndRejectsCredentials() {
        val server = "http://127.0.0.1:7890/"
        val target = "images.example.org"
        val matched = assertNotNull(environmentHttpsProxy(target, server, "example.com, example.org:80"))
        assertEquals(7890, (matched.address() as InetSocketAddress).port)
        for (entry in listOf("*", ".EXAMPLE.ORG", "*.example.org", "example.org", "images.example.org:443")) {
            assertNull(environmentHttpsProxy(target, server, "localhost, $entry"))
        }
        assertNotNull(environmentHttpsProxy("notexample.org", server, ".example.org"))
        for (invalid in listOf(null, "", "https://proxy:3128", "http://user:test@proxy:8080", "socks5://proxy:7891",
            "http://proxy:9090/route", "proxy:8080?redirect", "server:8080;https=proxy:8888")) {
            assertNull(environmentHttpsProxy(target, invalid, null))
        }
    }

    @Test fun manualProxyHonoursSchemeAndExclusions() {
        val servers = "http=example.org:80;https=127.0.0.1:7890"
        val proxy = assertNotNull(manualHttpsProxy(host, servers, "<local>;*.example.com"))
        val address = proxy.address() as InetSocketAddress
        assertEquals(7890, address.port)
        assertEquals("127.0.0.1", address.hostString)
        assertNull(manualHttpsProxy(host, servers, "*.GitHubUserContent.com;localhost"))
        assertNull(manualHttpsProxy(host, servers, "https://$host:443"))
        assertNotNull(manualHttpsProxy(host, "127.0.0.1:7890", ""))
        for (invalid in listOf("http=example.com:3128","user:pass@example.org:3128","proxy:123/path","proxy:0"))
            assertNull(manualHttpsProxy(host, invalid, ""))
    }

    @Test fun neverProxyOtherHostsOrNonstandardPorts() {
        for (url in listOf("http://$host", "https://$host:8080", "https://$host.example.org",
            "https://user@$host", "https://127.0.0.1", "https://$host@localhost"))
            assertNull(githubDownloadProxy(URI(url)))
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

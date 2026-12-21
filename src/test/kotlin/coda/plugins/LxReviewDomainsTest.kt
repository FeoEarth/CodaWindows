// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.online.LxRegistry
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlin.test.*

class LxReviewDomainsTest {
    @Test fun suggestionsNeverBecomeImplicitGrantsOrExposeQueries() {
        val directory = Files.createTempDirectory("lx-review").toFile()
        try {
            LxRegistry(directory) { request ->
                assertEquals(listOf("api.example.org", "cdn.example.org"), request.suggestions)
                assertTrue(request.hosts.isEmpty())
                assertFalse(request.automatic)
                assertFailsWith<IllegalArgumentException> { request.validate("") }
                assertEquals(setOf("manual.example.org"), request.validate("manual.example.org"))
                throw CancellationException()
            }.use { registry ->
                assertFailsWith<CancellationException> {
                    registry.install("""
                        const api = 'https://API.example.org:443/list?key=secret'
                        const copy = "https://api.example.org"
                        const cdn = `https://cdn.example.org/${'$'}{song}`
                    """.trimIndent())
                }
                assertTrue(registry.list().isEmpty())
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun unsafeOrAmbiguousAddressesAreNeitherSuggestedNorAccepted() {
        val rejected = listOf(
            "http://music.example.org", "https://localhost", "https://host.local",
            "https://192.168.0.1", "https://8.8.8.8", "https://[::1]",
            "https://*.example.org", "https://user:password@api.example.org",
            "https://api.example.org@evil.example.org", "https://api.example.org:8443",
            "https://api.example.org\\@evil.example.org", "https://api.example.org%2eevil.org",
            "https://api.example.org\${suffix}/", "https://\${name}.example.org/"
        )
        for (address in rejected) {
            assertTrue(lxSuggestedDomains("const url = `$address`").isEmpty(), address)
            assertFailsWith<IllegalArgumentException>(address) { LxDomainInput(address).validate() }
        }
    }

    @Test fun suggestionsAreBoundedAndEditingPreservesOtherGrants() {
        val script = (1..100).joinToString { "'https://h$it.example.org'" }
        assertEquals((1..6).map { "h$it.example.org" }, lxSuggestedDomains(script))
        val existing = LxDomainInput("*.Example.org，music.example.com,foo.example.com\nHTTPS://API.example.org:443/?a=1,*,other.com")
        assertTrue("api.example.org" in existing)
        val retained = setOf("*.example.org", "music.example.com", "foo.example.com")
        assertEquals(retained + "api.example.org", existing.validate())
        val removed = LxDomainInput(existing.toggle("api.example.org", false))
        assertEquals(retained, removed.validate())
        assertEquals(existing.validate(), LxDomainInput(removed.toggle("api.example.org", true)).validate())
        assertEquals(setOf("*"), LxDomainInput("*").validate())
        val tooMany = (1..257).joinToString { "h$it.example.org" }
        assertFailsWith<IllegalArgumentException> { LxDomainInput(tooMany).validate() }
    }
}

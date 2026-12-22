// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.core.AccessIssue
import coda.online.signingIssue

import org.json.JSONArray
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class SignerConfigurationTest {
    private val manifest = PluginManifest.parse(JSONObject("""
        {"coda":1,"id":"music","version":"1.1.1","name":"Music","main":"index.js","permissions":["net"],
         "hosts":["*.example.org"],"sources":[{"id":"music","name":"Music","requires":["search@1"]}]}
    """)).inspectEntry("""
        const PC = 'https://api.example.org';
        const SIGNER = 'http://old.example.org:8899/sign';
        let url = PC + path + '?' + queryString(query);
        coda.net.fetch(SIGNER, {body: JSON.stringify({ts_ms: stamp})});
        // /luna/pc/ x-helios x-medusa
    """)
    private val spec = manifest.services.single()
    private val original = PluginRecord(manifest,"digest",null,"local",null,true,true,
        mapOf("music" to SourceMode.Enabled),PluginGrants(manifest.permissions,manifest.hosts))

    @Test fun inferredHttpRouteIsOnlyADispatchKey() {
        assertEquals("sodam@1",spec.protocol)
        assertNull(spec.preset)
        assertNull(signerEndpoint(spec.route.toString()))
        assertTrue(spec.description.contains("HTTPS"))
        assertThrows(IllegalArgumentException::class.java) {
            original.reviewService(spec,spec.route.toString(),null,false,true,emptySet())
        }
    }

    @Test fun savedEndpointGuestAndSelectedAccountAreIndependent() {
        fun access(record: PluginRecord) = PluginAccess(record,spec.source,record.active(spec.source),
            emptyMap(),PluginData(JSONObject()) {}) { true }
        fun checkDenied(record: PluginRecord, account: Boolean, code: String, action: String) {
            val failure = assertThrows(PluginFailure::class.java) { access(record).service(spec,account) }
            assertEquals(code,failure.code)
            assertTrue(pluginProblem(failure).contains("插件详情"))
            assertTrue(pluginProblem(failure).contains(action))
        }
        checkDenied(original,false,"signer-config","签名服务")
        assertEquals(AccessIssue.Signer,original.signingIssue(spec.source,null))
        assertNull(original.signingIssue("other",null))
        val saved = original.reviewService(spec,"https://service.example.org/sign",null,false,false,emptySet())
        val configured = original.copy(services = mapOf(spec.id to saved))
        checkDenied(configured,false,"signer-permission","允许游客请求")
        assertEquals(AccessIssue.SignerGuest,configured.signingIssue(spec.source,null))
        val guest = configured.reviewService(spec,saved.endpoint,null,false,true,emptySet())
        val loggedIn = configured.copy(services = mapOf(spec.id to guest),
            logins = listOf(PluginLogin(spec.source,"user","name",null,PluginSecret("fixture"))),
            selected = mapOf(spec.source to "user"))
        assertSame(guest,access(loggedIn).service(spec,false))
        assertNull(loggedIn.signingIssue(spec.source,null))
        assertEquals(AccessIssue.SignerAccount,loggedIn.signingIssue(spec.source,"user"))
        checkDenied(loggedIn,true,"signer-account","当前账号")
        val selected = loggedIn.reviewService(spec,saved.endpoint,null,false,false,setOf("user"))
        val granted = loggedIn.copy(services = mapOf(spec.id to selected))
        assertSame(selected,access(granted).service(spec,true))
        assertNull(granted.signingIssue(spec.source,"user"))
        assertEquals(AccessIssue.SignerAccount,granted.signingIssue(spec.source,"other"))
        assertEquals(AccessIssue.Signer,granted.copy(digest = "changed").signingIssue(spec.source,"user"))
        checkDenied(granted,false,"signer-permission","允许游客请求")
    }

    @Test fun recommendationDependsOnlyOnProtocolAndExactTargetWhileMigrationAlsoPinsRoute() {
        val endpoint = "https://signer.lingchuanbio.com/sign"
        val match = spec.copy(target = "https://api.qishui.com/".toHttpUrl(),
            route = "http://103.236.75.83:8899/sign".toHttpUrl())
        assertEquals(endpoint,match.recommendedEndpoint)
        assertTrue(match.canUseBundledToken(endpoint))
        assertFalse(match.canUseBundledToken("$endpoint/"))
        val changed = match.copy(source = "other",route = spec.route,preset = "https://other.example.org/sign")
        assertEquals(endpoint,changed.recommendedEndpoint)
        assertFalse(changed.canUseBundledToken(endpoint))
        assertNull(match.copy(protocol = "http-signature@1").recommendedEndpoint)
        assertNull(match.copy(target = match.target.newBuilder().port(8443).build()).recommendedEndpoint)
        assertNull(match.copy(target = match.target.newBuilder().addPathSegment("search").build()).recommendedEndpoint)
        assertNull(spec.recommendedEndpoint)
        assertNull(SigningRecommendations.local.bundledCredential(match,endpoint,"Bearer untrusted"))
    }

    @Test fun migrationRequiresBothPinsAndExactHeaderBytes() {
        val endpoint = "https://service.example.org/sign"
        val header = "Bearer fixture"
        val scope = listOf(spec.protocol,spec.target,spec.route,endpoint).joinToString("\n")
        val migration = JSONObject().put("routePin",Hashing.sha256Hex(scope))
            .put("credentialPin",Hashing.sha256Hex("$scope\n$header"))
        val row = JSONObject().put("protocol",spec.protocol).put("target",spec.target.toString())
            .put("endpoint",endpoint).put("migration",migration)
        val rules = SigningRecommendations(JSONArray().put(row))
        assertEquals("fixture",rules.bundledCredential(spec,endpoint,header)?.value)
        for (invalid in listOf(null,123,"Bearer  fixture","bearer fixture","$header ","$header\r\n")) {
            assertNull(rules.bundledCredential(spec,endpoint,invalid))
        }
        assertNull(rules.bundledCredential(spec,"$endpoint/",header))
        assertNull(rules.bundledCredential(spec.copy(route = spec.target),endpoint,header))
        assertThrows(IllegalArgumentException::class.java) { SigningRecommendations(JSONArray().put(row).put(row)) }
    }

    @Test fun rejectedManualCredentialRequiresExplicitResetWithoutScopeExpansion() {
        val m = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"music","version":"1.1.1","name":"Music","main":"index.js","permissions":["net"],
             "hosts":["api.qishui.com","103.236.75.83"],
             "sources":[{"id":"music","name":"Music","requires":["search@1"]}],
             "android":{"services":[{"id":"signer","source":"music","protocol":"sodam@1",
               "route":"http://103.236.75.83:8899/sign","target":"https://api.qishui.com/"}]}}
        """))
        val service = m.services.single()
        val address = requireNotNull(service.recommendedEndpoint)
        val record = original.copy(manifest = m,grants = PluginGrants(m.permissions,m.hosts),
            logins = listOf(PluginLogin("music","user","name",null,PluginSecret("fixture"))),
            selected = mapOf("music" to "user"))
        val manual = record.reviewService(service,address,"custom-fixture",false,true,emptySet())
        val current = record.copy(services = mapOf(service.id to manual))
        assertFalse(current.serviceDescription(service).contains("custom-fixture"))
        assertThrows(PluginFailure::class.java) {
            manual.challenges.attempt(null,true,{}) { PluginSignerRoute.checkStatus(401,true) }
        }
        val kept = current.reviewService(service,address,null,false,true,emptySet())
        assertSame(manual.token,kept.token)
        assertTrue(kept.challenges.state.value.containsKey(null))
        assertThrows(IllegalArgumentException::class.java) {
            current.reviewService(service,address,null,true,true,setOf("user"))
        }
        val restored = current.reviewService(service,address,null,true,true,emptySet())
        assertNull(restored.token)
        assertTrue(restored.anonymous)
        assertTrue(restored.challenges.state.value.isEmpty())
        assertFalse(restored.encode().has("token"))
    }
}

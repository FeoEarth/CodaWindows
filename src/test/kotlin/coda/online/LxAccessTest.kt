// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.network.parseNetworkAddress
import coda.Diagnostics
import coda.diagnosticReason
import coda.core.Song
import coda.plugins.*
import coda.ui.safeError
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class LxAccessTest {
    private val root = Files.createTempDirectory("lx-permission").toFile()
    private val store = root.resolve("scripts")
    private val song = Song("kw","track","测试曲")
    private val script = """
        // @name Source
        lx.on('request', async () => 'https://' + ['media','example','org'].join('.') + '/audio?key=private');
        lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}});
    """.trimIndent()
    private val strict = LxChoice(emptySet(),false)
    @AfterTest fun clean() { root.deleteRecursively() }

    @Test fun reservedPlatformsCannotBeRestoredFromAnOlderPlaybackCatalog() {
        val source = script.replace("sources:{kw:", "sources:{local:{type:'music',actions:['musicUrl'],qualitys:['flac']},kw:")
        LxRegistry(store) { strict.copy(hosts = setOf("media.example.org")) }.use { it.install(source) }
        val path = store.listFiles()!!.single()
        val saved = JSONObject(path.readText())
        val tiers = saved.getJSONObject("playbackCatalog").getJSONObject("tiers")
        assertEquals(setOf("kw"), tiers.keySet())
        tiers.put("local",JSONArray().put("flac"))
        path.writeText(saved.toString())
        LxRegistry(store).use { lx ->
            lx.restore()
            assertEquals("128k",lx.tiers(song).single().selection.quality)
            assertEquals(1,lx.releaseIdleSessions(System.nanoTime()))
        }
        val restored = JSONObject(path.readText()).getJSONObject("playbackCatalog").getJSONObject("tiers")
        assertEquals(setOf("kw"),restored.keySet())
    }

    @Test fun catalogSurvivesRestartWithoutRunningScriptsAndRevalidatesTheRealSource() {
        LxRegistry(store) { strict.copy(hosts = setOf("media.example.org")) }.use { it.install(script) }
        val path = store.listFiles()!!.single()
        val saved = JSONObject(path.readText())
        assertFalse(saved.getJSONObject("playbackCatalog").toString().contains("private"))
        LxRegistry(store).use { lx ->
            lx.restore()
            val selection = lx.tiers(song).single().selection
            assertEquals(0, lx.releaseIdleSessions(System.nanoTime()))
            assertContains(lx.resolve(song,selection), "media.example.org")
            assertEquals(1, lx.releaseIdleSessions(System.nanoTime()))
        }
        saved.getJSONObject("playbackCatalog").getJSONObject("tiers").put("kw", JSONArray().put("flac"))
        path.writeText(saved.toString())
        LxRegistry(store).use { lx ->
            lx.restore()
            val selection = lx.tiers(song).single().selection
            assertEquals("flac", selection.quality)
            assertFailsWith<PluginFailure> { lx.resolve(song,selection) }
        }
        path.writeText(saved.apply { remove("playbackCatalog") }.toString())
        LxRegistry(store).use { lx ->
            lx.restore()
            assertEquals(1, lx.releaseIdleSessions(System.nanoTime()))
        }
        LxRegistry(store).use { lx ->
            lx.restore()
            assertEquals(0, lx.releaseIdleSessions(System.nanoTime()))
            assertEquals("128k", lx.tiers(song).single().selection.quality)
        }
    }

    @Test fun qqPlaylistPassesTheSongMidMediaMidAndNumericIdSeparately() {
        val source = """
            lx.on('request', async ({source, action, info}) => {
                const m = info.musicInfo
                if (source !== 'tx' || action !== 'musicUrl' || info.type !== '320k' ||
                    m.songmid !== '001AbCDEF12345' || m.strMediaMid !== '002ZyXwVU54321' ||
                    m.songId !== 128765 || JSON.stringify(m).includes('private')) throw Error('wrong metadata')
                return 'https://media.example.org/audio'
            })
            lx.send('inited',{sources:{tx:{type:'music',actions:['musicUrl'],qualitys:['320k']}}})
        """.trimIndent()
        val track = JSONObject("""{"id":128765,"title":"测试曲","durationMs":194000,
            "data":{"qqMid":"001AbCDEF12345","qqMediaMid":"002ZyXwVU54321","session":"private"}}""")
            .song("qq","private")
        LxRegistry(store) { strict.copy(hosts = setOf("media.example.org"),automatic = true) }.use { lx ->
            lx.install(source)
            val choice = lx.automaticTiers(track).single().selection
            assertEquals("https://media.example.org/audio",lx.resolve(track,choice,automatic = true))
        }
    }

    @Test fun platformAliasesAndMissingQualityDeclarationsKeepManualGrants() {
        val source = """
            lx.on('request', async ({source, info}) => {
                const m = info.musicInfo
                if (source === 'qsvip' && (m.source !== 'qs' || m.songmid !== '987' || m.id !== '987')) throw Error('missing id')
                return 'https://media.example.org/' + source + '/' + info.type
            })
            lx.send('inited',{sources:{qsvip:{type:'music',actions:['musicUrl']},
                kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
        """.trimIndent()
        LxRegistry(store) { strict.copy(hosts = setOf("media.example.org")) }.use { lx ->
            lx.install(source)
            val qs = Song("qishui","987","测试曲")
            val kw = qs.copy(sourceId = "bodian")
            val choices = lx.tiers(qs).map { it.selection }
            assertEquals(listOf("128k","320k","flac","flac24bit"),choices.map { it.quality })
            assertTrue(lx.automaticTiers(qs).isEmpty())
            assertFails { lx.resolve(qs,choices.first(),automatic = true) }
            assertEquals("https://media.example.org/qsvip/320k",lx.resolve(qs,choices[1]))
            assertEquals("https://media.example.org/kw/128k",lx.resolve(kw,lx.tiers(kw).single().selection))
            assertTrue(lx.tiers(kw.copy(kind = "cloud")).isEmpty())
        }
    }

    @Test fun noDomainEntryRequiredAndSuccessfulPlaybackContinuesWithTheSameDecision() {
        val prompts = mutableListOf<String>()
        Diagnostics(root).use { log ->
            val selection = LxRegistry(store,log, { prompts += it.origin; AddressChoice.Allow }) { strict }.use { lx ->
                lx.install(script)
                val selected = lx.tiers(song).single().selection
                assertTrue("net" in lx.list().single().permissions)
                assertTrue(lx.list().single().hosts.isEmpty())
                assertTrue(lx.automaticTiers(song).isEmpty())
                assertEquals("https://media.example.org/audio?key=private", lx.resolve(song,selected))
                lx.check(selected.provider,"https://media.example.org:443/another")
                lx.check(selected.provider,"https://media.example.org:8443/another")
                assertEquals(listOf("https://media.example.org","https://media.example.org:8443"), prompts)
                assertFalse(log.read().any { "private" in it || "example.org" in it })
                selected
            }
            LxRegistry(store,log,{ error("Approval was lost") }) { error("Unexpected review") }.use { lx ->
                lx.restore()
                assertContains(lx.resolve(song,selection),"/audio")
                lx.check(selection.provider,"https://media.example.org:8443/audio")
            }
        }
    }

    @Test fun clearingApprovalsInvalidatesOnlyThatSourceEvenWithUnchangedDisplay() = runBlocking<Unit> {
        val prompts = AtomicInteger()
        PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
            LxRegistry(store,reviewAddress = { prompts.incrementAndGet(); AddressChoice.Allow }) {
                strict.copy(resetApproved = it.editing)
            }.use { lx ->
                lx.install(script)
                val id = lx.list().single().id
                lx.install(script.replace("@name Source","@name Second"))
                val gate = Gateway(host,lx)
                val invalidated = mutableListOf<String>()
                gate.invalidated = { invalidated.add(it) }
                val url = "https://media.example.org/path"
                lx.check(id,url)
                val before = lx.list().toSet()
                Management(gate).permissions(id)
                assertEquals(before,lx.list().toSet())
                assertEquals(listOf(id),invalidated)
                lx.check(id,url)
                assertEquals(2,prompts.get())
            }
        }
    }

    @Test fun allowListedHttpIsScopedToReviewedOriginsAndCanBeRevoked() {
        val media = "http://media.example.org"
        val api = "http://api.example.org:8080"
        val blocked = "http://blocked.example.org"
        val source = script + """
            const urls = ['$media:80/path?token=private', '$media/', '$api', '$blocked', 'http://localhost',
                'http://127.0.0.1/', 'http://user:pass@secret.example.org', 'http://host.local/', 'https://extra.example.org/']
        """.trimIndent()
        val prompts = mutableListOf<String>()
        val id = LxRegistry(store, reviewAddress = { prompts.add(it.origin); AddressChoice.Deny }) { request ->
            if (request.editing) {
                assertEquals(setOf(media, api), request.httpOrigins)
                strict.copy(httpMode = HttpMode.Ask, allowListedHttp = true)
            } else {
                assertEquals(setOf(media, api, blocked), request.httpOrigins)
                strict.copy(httpMode = HttpMode.Ask)
            }
        }.use { lx ->
            lx.install(source)
            val id = lx.list().single().id
            assertFailsWith<PluginFailure> { lx.check(id, blocked) }
            lx.review(id)
            lx.check(id, "$media:80/another")
            lx.check(id, "$api/path")
            assertFailsWith<PluginFailure> { lx.check(id, blocked) }
            assertFailsWith<PluginFailure> { lx.check(id, "$media:8080") }
            assertEquals(listOf(blocked, "$media:8080"), prompts)
            id
        }
        LxRegistry(store, reviewAddress = { prompts.add(it.origin); AddressChoice.Deny }) { request ->
            assertTrue(request.approved.containsAll(request.httpOrigins))
            strict.copy(httpMode = HttpMode.Ask, allowListedHttp = false)
        }.use { lx ->
            lx.restore()
            lx.check(id, media)
            lx.review(id)
            assertFailsWith<PluginFailure> { lx.check(id, media) }
            assertEquals(listOf(blocked, "$media:8080", media), prompts)
        }
    }

    @Test fun onePublicDecisionCoversRotatingAudioAndRedirectsWithoutFillingHistory() {
        val prompts = mutableListOf<String>()
        val denied = "http://blocked.example.org"
        val source = """
            // @name Rotating
            lx.on('request', async ({info}) => 'http://' + 'cdn' + info.musicInfo.songmid +
                '.example.org:8080/' + info.type + '?token=private')
            lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k','320k']}}})
        """.trimIndent()
        val id = LxRegistry(store, reviewAddress = {
            prompts += it.origin
            if (it.origin == denied) AddressChoice.Deny else AddressChoice.PublicHttp
        }) {
            assertTrue(it.httpOrigins.isEmpty())
            strict.copy(httpMode = HttpMode.Ask)
        }.use { lx ->
            lx.install(source)
            val provider = lx.list().single().id
            assertFailsWith<PluginFailure> { lx.check(provider, denied) }
            val selections = lx.tiers(song).map { it.selection }
            repeat(100) { index ->
                val selection = selections[index % 2]
                val url = lx.resolve(song.copy(id = index.toString()), selection)
                assertEquals("http://cdn$index.example.org:8080/${selection.quality}?token=private", url)
                lx.check(provider, url)
                lx.check(provider, "http://edge$index.example.org/file")
                lx.check(provider, "http://other$index.example.org:9090/path")
            }
            assertEquals(listOf(denied, "http://cdn0.example.org:8080"), prompts)
            val review = lx.prepareEdit(provider).page
            assertEquals(HttpMode.Public, review.httpMode)
            assertTrue(review.approved.isEmpty())
            assertEquals(setOf(denied), review.denied)
            provider
        }
        LxRegistry(store, reviewAddress = { fail("unexpected permission request") }) { strict }.use { lx ->
            lx.restore()
            lx.check(id, "http://another.example.org/music")
            for (url in listOf(denied, "http://127.0.0.1", "http://192.168.1.1", "http://8.8.8.8",
                "http://host.local", "http://user:pass@example.org")) {
                assertFailsWith<PluginFailure> { lx.check(id, url) }
            }
            lx.install(script)
            val other = lx.list().single { it.id != id }.id
            assertFailsWith<PluginFailure> { lx.check(other, "http://another.example.org/music") }
            val before = lx.binding(id)
            lx.review(id)
            assertNotEquals(before, lx.binding(id))
            assertFailsWith<PluginFailure> { lx.check(id, "http://another.example.org/music") }
            assertEquals(setOf(denied), lx.prepareEdit(id).page.denied)
        }
    }

    @Test fun legacyAskAndPublicHttpsNeverGrantPublicHttpAndScriptUpdatesResetIt() {
        val http = requireNotNull(parseNetworkAddress("http://new.example.org"))
        val https = requireNotNull(parseNetworkAddress("https://new.example.org"))
        for (mode in listOf(HttpMode.Blocked, HttpMode.Ask)) {
            val row = LxAccess(LxAccessMode.Public, httpMode = mode).write(JSONObject())
            row.remove("httpMode")
            val old = LxAccess.from(row)
            assertEquals(mode, old.httpMode)
            assertTrue(old.decision(http) != true)
        }
        val granted = strict.copy(keepOrigin = true, httpMode = HttpMode.Public)
        val rules = LxAccess.reviewed(granted, LxAccess.offline, false)
        assertNull(rules.decision(https))
        assertTrue(rules.decision(http) == true)
        assertEquals(HttpMode.Blocked, LxAccess.reviewed(granted.copy(mode = LxAccessMode.Offline), rules, true).httpMode)
        LxRegistry(store, reviewAddress = { fail() }) {
            assertEquals(HttpMode.Blocked, it.httpMode)
            if (it.firstImport) granted else strict
        }.use { lx ->
            lx.install(script, "https://source.example.org/source.js")
            val id = lx.list().single().id
            lx.check(id, http.toString())
            assertTrue(lx.update(id) { script + "\n// update" })
            assertFailsWith<PluginFailure> { lx.check(id, http.toString()) }
        }
    }

    @Test fun httpRequiresSeparateConsentByPortEvenWithPublicHttps() {
        val prompts = mutableListOf<String>()
        val address = "http://media.example.org"
        val choice = strict.copy(mode = LxAccessMode.Public, httpMode = HttpMode.Ask)
        val selected = LxRegistry(store, reviewAddress = {
            prompts.add(it.origin)
            if (it.origin == address) AddressChoice.Allow else AddressChoice.Deny
        }) { choice }.use { lx ->
            lx.install(script.replace("https://", "http://"))
            val selection = lx.tiers(song).single().selection
            lx.check(selection.provider, "https://media.example.org")
            assertEquals(address + "/audio?key=private", lx.resolve(song, selection))
            lx.check(selection.provider, address + ":80/next")
            repeat(2) {
                assertFailsWith<PluginFailure> { lx.check(selection.provider, address + ":8080/secret") }
            }
            assertEquals(listOf(address, address + ":8080"), prompts)
            selection
        }
        LxRegistry(store, reviewAddress = { error("Expected a stored decision") }) {
            choice.copy(httpMode = HttpMode.Blocked)
        }.use { lx ->
            lx.restore()
            lx.check(selected.provider, address)
            assertFailsWith<PluginFailure> { lx.check(selected.provider, address + ":8080") }
            lx.review(selected.provider)
            assertFailsWith<PluginFailure> { lx.check(selected.provider, address) }
            lx.check(selected.provider, "https://media.example.org")
        }
    }

    @Test fun publicAccessRequiresExplicitChoiceAndRetainsRefusals() {
        var choice = strict
        val attempts = AtomicInteger()
        LxRegistry(store,reviewAddress = { attempts.incrementAndGet(); AddressChoice.Deny }) { choice }.use { lx ->
            lx.install(script)
            val id = lx.list().single().id
            repeat(2) { assertFailsWith<PluginFailure> { lx.check(id,"https://no.example.org/secret") } }
            choice = strict.copy(mode = LxAccessMode.Public)
            lx.review(id)
            lx.check(id,"https://other.example.org:8443/path")
            for (url in listOf("https://no.example.org","https://127.0.0.1/","https://8.8.8.8","https://host.local",
                "http://other.example.org","https://user:pass@other.example.org","https://[::1]")) {
                assertFailsWith<PluginFailure>(url) { lx.check(id,url) }
            }
            assertEquals(1,attempts.get())
        }
        LxRegistry(store,reviewAddress = { attempts.incrementAndGet(); AddressChoice.Allow }) { strict.copy(resetDenied = true) }.use { lx ->
            lx.restore()
            val id = lx.list().single().id
            assertFailsWith<PluginFailure> { lx.check(id,"https://no.example.org/path") }
            lx.review(id)
            lx.check(id,"https://no.example.org/path")
            assertEquals(2,attempts.get())
        }
    }

    @Test fun savingOfflineNeverExecutesAndCanBeAuthorizedLater() {
        var choice = strict.copy(mode = LxAccessMode.Offline,automatic = true)
        LxRegistry(store) { choice }.use { lx ->
            lx.install("throw Error('would fail if evaluated')")
            lx.install(script)
            assertTrue(lx.list().all { !it.enabled && !it.lxAutomatic && it.permissions.isEmpty() && it.error == null })
        }
        choice = strict.copy(mode = LxAccessMode.Public)
        LxRegistry(store) { choice }.use { lx ->
            lx.restore()
            assertEquals(2,lx.list().size)
            assertTrue(lx.tiers(song).isEmpty())
            val id = lx.list().single { it.name == "Source" }.id
            lx.enable(id,true)
            assertContains(lx.resolve(song,lx.tiers(song).single().selection), "media.example.org")
            lx.revoke(id)
            assertTrue(lx.tiers(song).isEmpty())
        }
    }

    @Test fun updatesCannotInheritAutomaticPublicOrPerAddressAccess() {
        var version = 1
        val prompts = AtomicInteger()
        val link = "https://example.org/secret-path/source.js"
        LxRegistry(store,reviewAddress = { prompts.incrementAndGet(); AddressChoice.Allow }) { request ->
            assertEquals("https://example.org",request.origin)
            assertTrue(request.approved.isEmpty())
            assertEquals(LxAccessMode.Strict,request.mode)
            assertFalse(request.automatic)
            LxChoice(emptySet(),true, version == 1,
                if (version == 2) LxAccessMode.Public else LxAccessMode.Strict)
        }.use { lx ->
            lx.install(script,link)
            val selected = lx.tiers(song).single().selection
            for (n in 1..3) {
                version = n
                if (n != 1) assertTrue(lx.update(selected.provider) { "$script\n// $n" })
                assertContains(lx.resolve(song,selected),"media.example.org")
            }
            assertEquals(2,prompts.get())
        }
    }

    @Test fun concurrentRequestsShareDecisionAndRevokeCancelsPendingPrompt() = runBlocking<Unit> {
        val queue = InteractionQueue().apply { start() }
        val count = AtomicInteger()
        LxRegistry(store,reviewAddress = { count.incrementAndGet(); queue.await(it) }) { strict }.use { lx ->
            lx.install(script)
            val id = lx.list().single().id
            suspend fun pending() = withTimeout(5000) { queue.current.first { it is AddressReview } as AddressReview }
            fun check(url: String) = async(Dispatchers.IO) { runCatching { lx.check(id,url) }.exceptionOrNull() }
            val a = check("https://example.org/a")
            val b = check("https://example.org/b")
            pending().accept(AddressChoice.Allow)
            assertNull(a.await())
            assertNull(b.await())
            assertEquals(1,count.get())
            val c = check("https://another.example.org/")
            val old = pending()
            lx.revoke(id)
            old.accept(AddressChoice.Allow)
            assertNotNull(withTimeout(5000) { c.await() })
            assertNull(queue.current.value)
            assertTrue(lx.list().single().permissions.isEmpty())
        }
    }

    @Test fun scriptHttpIsGatedBeforeNetworkAndBeforeStartupCommit() {
        val asked = mutableListOf<String>()
        LxRegistry(store,reviewAddress = { asked += it.origin; AddressChoice.Deny }) { strict }.use { lx ->
            assertFailsWith<PluginFailure> {
                lx.install("""lx.request('https://boot.example.org/path?key=hidden', () => {});""")
            }
            assertEquals(listOf("https://boot.example.org"),asked)
            assertTrue(lx.list().isEmpty())
            assertTrue(store.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun deniedOptionalChecksCanCompleteInitializationWithoutGrantingAccess() {
        val asked = mutableListOf<String>()
        val choice = strict.copy(hosts = setOf("media.example.org"))
        val draft = """
            let pending = 2
            function checked(error, response, body) {
                if (!error || response !== null || body !== null || error.message.includes('hidden')) throw Error('bad callback')
                if (--pending !== 0) return
                $script
            }
            lx.request('https://boot.example.org/path?key=hidden', checked)
            lx.request('http://other.example.org/version', checked)
        """.trimIndent()
        LxRegistry(store,reviewAddress = { asked += it.origin; AddressChoice.Deny }) { choice }.use { lx ->
            lx.install(draft)
            assertContains(lx.resolve(song,lx.tiers(song).single().selection), "media.example.org")
            assertFailsWith<PluginFailure> { lx.check(lx.list().single().id,"https://boot.example.org/forbidden") }
        }
        LxRegistry(store,reviewAddress = { error("refusal must persist") }) { choice }.use { lx ->
            lx.restore()
            assertContains(lx.resolve(song,lx.tiers(song).single().selection), "media.example.org")
            assertFailsWith<PluginFailure> { lx.check(lx.list().single().id,"https://boot.example.org/again") }
        }
        assertEquals(listOf("https://boot.example.org"), asked)
    }

    @Test fun optionalChecksSettleDuringOutagesButMandatoryChecksAndPlaybackStillFail() {
        val uri = URI("https://check.example.org/version?key=hidden")
        val optional = """
            lx.request('$uri', (error, response, body) => {
                if (!error || response !== null || body !== null || error.message.includes('hidden')) throw Error('bad callback')
                $script
            })
        """.trimIndent()
        val required = "lx.request('$uri', () => {})"
        for (status in listOf(429,502,503,504)) {
            val error = LxServiceCooldown.denied(uri,status)
            val reason = if (status == 429) "rate-limited" else "service-unavailable"
            assertEquals(reason,error.diagnosticReason())
            assertFalse(installationProblem(error).contains("hidden"))
            LxHost(emptySet()) { throw error }.use { host ->
                assertEquals(listOf("128k"),host.load(optional)["kw"])
            }
            LxHost(emptySet()) { throw error }.use { host ->
                assertSame(error,assertFails { host.load(required) })
            }
        }
        LxServiceCooldown.note(uri,429,"120")
        try {
            LxRegistry(store,reviewAddress = { AddressChoice.Allow }) { strict }.use { lx ->
                lx.install(optional)
                val before = lx.list().single()
                val failure = assertFailsWith<LxServiceCoolingDown> { lx.install(required) }
                assertEquals("rate-limited", failure.diagnosticReason())
                assertEquals(before,lx.list().single())
                val probe = """
                    lx.on('request', () => new Promise(() => { $required }))
                    lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
                """.trimIndent()
                LxHost(setOf("check.example.org")).use { host ->
                    host.load(probe)
                    assertFailsWith<LxServiceCoolingDown> { host.request("kw","musicUrl",JSONObject()) }
                }
                assertFailsWith<LxServiceLimit> { LxServiceCooldown.block(uri) }
            }
        } finally { LxServiceCooldown.clear() }
    }

    @Test fun anHttpTimeoutSurvivesTheScriptCallbackUnlessItRecovers() {
        val network = OkHttpClient.Builder().addInterceptor { throw java.net.SocketTimeoutException() }.build()
        LxHost(setOf("slow.example.org"),client = network).use { host ->
            host.load("""
                lx.on('request', ({info}) => new Promise((resolve,reject) =>
                    lx.request('https://slow.example.org/t', err => {
                        if (info.reject) reject(err)
                        else resolve(info.recover ? 'https://slow.example.org/audio' : null)
                    })))
                lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['320k']}}})
            """.trimIndent())
            for (reject in listOf(true,false)) {
                val failure = assertFailsWith<PluginFailure> {
                    host.request("kw","musicUrl",JSONObject().put("reject",reject))
                }
                assertEquals("timeout",failure.code)
            }
            assertEquals("https://slow.example.org/audio",host.request("kw","musicUrl",JSONObject().put("recover",true)))
        }
    }

    @Test fun aFailedHttpRequestCannotBeTurnedIntoATierMissByAnEmptyReply() {
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                .body("{}".toResponseBody()).build()
        }.build()
        LxHost(setOf("denied.example.org"),client = network).use { host ->
            host.load("""
                lx.on('request', () => new Promise(resolve => lx.request('https://denied.example.org/t', () => resolve(null))))
                lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['320k','128k']}}})
            """.trimIndent())
            val failure = assertFailsWith<PluginFailure> { host.request("kw","musicUrl",JSONObject()) }
            assertEquals("network",failure.code)
            assertEquals(403,failure.responseStatus)
        }
    }

    @Test fun retryAfterFailedRebootRequiresFreshRegistration() {
        val boot = URI("https://reboot.example.org/check")
        val checks = AtomicInteger()
        val network = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals(boot.toString(),request.url.toString())
            checks.incrementAndGet()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody()).build()
        }.build()
        val source = """
            lx.request('$boot', (error) => {
                if (error) return
                lx.on('request', () => new Promise(resolve => lx.request('https://play.example.org/t', resolve)))
                lx.send('inited',{sources:{kw:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
            })
        """.trimIndent()
        try {
            LxHost(setOf("reboot.example.org"),client = network).use { host ->
                host.load(source)
                fun request() = host.request("kw","musicUrl",JSONObject())
                assertFailsWith<PluginFailure> { request() }
                LxServiceCooldown.note(boot,429,"120")
                repeat(2) { assertFailsWith<LxServiceCoolingDown> { request() } }
                assertEquals(1,checks.get())
                LxServiceCooldown.clear()
                assertFailsWith<PluginFailure> { request() }
                assertEquals(2,checks.get())
            }
        } finally { LxServiceCooldown.clear() }
    }

    @Test fun cancelledOfflineCallbacksAreDiscardedBeforeRegistration() {
        val source = """
            let count = 0
            const stop = lx.request('https://first.example.org/', () => { throw Error('cancelled callback') })
            stop()
            lx.request('https://second.example.org/', () => { ++count })
            lx.request('https://third.example.org/', () => {
                if (count !== 1) throw Error('out of order')
                $script
            })
        """.trimIndent()
        LxHost(emptySet(),offlineStartup = true) { error("unexpected network") }.use {
            assertEquals(listOf("128k"),it.load(source)["kw"])
        }
    }

    @Test fun restoreKeepsTheFailureReasonAndNeverDisplaysLocalPaths() {
        val endpoint = "https://restore.example.org/private"
        val source = "lx.request('$endpoint', () => {})"
        // Recreate a saved source that now requires a successful initialization check.
        LxRegistry(store) { strict.copy(mode = LxAccessMode.Offline) }.use { it.install(source) }
        val saved = store.listFiles()!!.single()
        val row = JSONObject(saved.readText()).put("enabled",true)
        saved.writeText(LxAccess(LxAccessMode.Strict, offlineStartup = true).write(row).toString())
        LxRegistry(store).use {
            it.restore()
            assertEquals(LxIssue.OfflineStartup.description,it.list().single().error)
            assertTrue(it.tiers(song).isEmpty())
        }
        val path = "C:\\用户\\private\\源.js"
        for (failure in listOf(java.io.FileNotFoundException(path),java.nio.file.FileSystemException(path),
            java.nio.file.NoSuchFileException(path),LxServiceUnavailable(endpoint,503,"请求失败 $endpoint"))) {
            assertFalse(safeError(failure).contains("private"))
            assertEquals(installationProblem(failure),safeError(failure))
        }
    }

    @Test fun offlineStartupOnlyAppliesToInitializationAndSurvivesRestore() {
        val prompts = mutableListOf<String>()
        val source = """
            lx.request('https://media.example.org/check', (error, response, body) => {
                if (!error || response !== null || body !== null) throw Error('expected offline startup')
                $script
            })
        """.trimIndent()
        val choice = strict.copy(offlineStartup = true)
        LxRegistry(store,reviewAddress = { prompts += it.origin; AddressChoice.Deny }) { choice }.use { lx ->
            lx.install(source)
            val failure = assertFailsWith<LxInstallFailure> {
                lx.install("lx.request('https://media.example.org/required', () => {})")
            }
            assertEquals(LxIssue.OfflineStartup,failure.issue)
            assertEquals(1,lx.tiers(song).size)
        }
        LxRegistry(store,reviewAddress = { prompts += it.origin; AddressChoice.Allow }) {
            assertTrue(it.offlineStartup)
            assertTrue(it.denied.isEmpty() && it.approved.isEmpty())
            choice
        }.use { lx ->
            lx.restore()
            lx.review(lx.list().single().id)
            assertTrue(prompts.isEmpty())
            assertContains(lx.resolve(song,lx.tiers(song).single().selection),"media.example.org")
            assertEquals(listOf("https://media.example.org"),prompts)
        }
        val old = strict.copy(offlineStartup = false)
        val row = LxAccess.reviewed(old,LxAccess.offline,false).write(JSONObject())
        row.remove("offlineStartup")
        assertFalse(LxAccess.from(row).offlineStartup)
    }

    @Test fun scriptInfoIncludesBoundedMetadataAfterRestart() {
        val source = """
            // @description 音源说明
            // @author ${"a".repeat(70)}
            // @version 9
            const meta = lx.currentScriptInfo
            if (meta.version !== '9' || meta.author.length !== 48 || meta.description !== '音源说明' ||
                meta.homepage !== '' || meta.name !== 'Source' || !meta.rawScript.includes('@author')) throw Error('metadata')
            $script
        """.trimIndent()
        LxRegistry(store) { strict }.use { it.install(source) }
        LxRegistry(store).use {
            it.restore()
            assertNull(it.list().single().error)
            assertEquals(1,it.tiers(song).size)
        }
    }

    @Test fun missingLocalFilesEmptyScriptsAndUnwritableStorageHaveSpecificReasons() = runBlocking<Unit> {
        PluginHost(root.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
            LxRegistry(store) { strict }.use { lx ->
                val manager = Management(Gateway(host,lx)) { _,_,_ -> error("unexpected plugin review") }
                val file = root.resolve("测试 private.js")
                val missing = assertFailsWith<java.nio.file.NoSuchFileException> { manager.install(file.absolutePath) }
                assertEquals("missing-file",missing.diagnosticReason())
                assertFalse(installationProblem(missing).contains("private"))
                file.writeText(" \r\n ")
                assertEquals(LxIssue.Empty,assertFailsWith<LxInstallFailure> { manager.install(file.absolutePath) }.issue)
                file.writeText(script)
                store.writeText("blocked")
                val error = assertFailsWith<LxInstallFailure> { manager.install(file.absolutePath) }
                assertEquals(LxIssue.Storage,error.issue)
                assertTrue(lx.list().isEmpty())
                assertEquals("blocked",store.readText())
                assertTrue(store.delete())
                manager.install(file.absolutePath)
                assertEquals(listOf("kw"),lx.list().single().sources)
            }
        }
    }

    @Test fun dismissingThePromptStillCancelsTheImport() {
        LxRegistry(store,reviewAddress = { throw CancellationException() }) { strict }.use { lx ->
            assertFailsWith<CancellationException> {
                lx.install("lx.request('https://boot.example.org/', () => {\n$script\n})")
            }
            assertTrue(lx.list().isEmpty())
            assertTrue(store.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun failedInitializationIsDiagnosedWithoutPrintingScriptOrSecrets() {
        LxRegistry(store) { strict }.use { lx ->
            for ((value,issue) in listOf("throw Error('secret')" to LxIssue.Script,
                "const secret = 42" to LxIssue.Incomplete,
                "lx.send('inited',{sources:{kw:{type:'music',actions:['lyric'],qualitys:[]}}})" to LxIssue.NoPlayback)) {
                val problem = assertFailsWith<LxInstallFailure> { lx.install(value) }
                assertEquals(issue.code,problem.diagnosticReason())
                assertEquals(issue.description,installationProblem(problem))
                assertFalse(installationProblem(problem).contains("secret"))
            }
            assertTrue(lx.list().isEmpty())
        }
    }

    @Test fun legacyPermissionsMigrateWithoutWideningScope() {
        fun legacy(vararg names: String) = LxAccess.from(JSONObject().put("hosts",JSONArray(names.toList())))
        assertEquals(LxAccessMode.Public, legacy("*").mode)
        assertEquals(LxAccessMode.Offline, legacy().mode)
        val exact = legacy("media.example.org")
        val target = requireNotNull(parseNetworkAddress("https://media.example.org/path"))
        assertEquals(true,exact.decision(target))
        assertNull(exact.decision(requireNotNull(parseNetworkAddress("https://different.example.org/path"))))
        assertFails { LxAccess(LxAccessMode.Strict, setOf("*")) }
        assertFails { LxAccess(LxAccessMode.Strict, approved = setOf("https://example.org/video")) }
    }
}

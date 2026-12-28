// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.online.Accounts
import coda.online.Gateway
import coda.online.LxRegistry
import coda.online.Management
import coda.online.MusicCatalog
import coda.online.Platforms
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class PluginHostTest {
    private val cipher = PluginCipher(ByteArray(32) { it.toByte() })
    private val folder = Files.createTempDirectory("插件").toFile()
    @AfterTest fun clean() { folder.deleteRecursively() }

    private fun archive(files: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            files.forEach { (path, text) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun PluginHost.stage(files: Map<String, String>) =
        (packages.inspect(archive(files).inputStream(), "test.codaplug") as PluginImport.Bundle).staged

    private fun bundle(version: Int = 1, code: String? = null) = mapOf(
        "plugin.json" to """{"id":"test","name":"测试","coda":1,"main":"main.js","version":"$version.0.0",
            "permissions":["storage","secrets","files.pick","net"],"hosts":["example.org"],"secrets":["account"],
            "sources":[{"id":"test","name":"测试","requires":["search@1","auth@1"]}]}""",
        "main.js" to (code ?: """
          module.exports.activate = c => {
            let token = '';
            c.sources.register({id:'test',capabilities:{
              'auth@1':{ createQr(){ c.secrets.set('account','login'); }, restoreSession(data){ token=data.id } },
              'search@1':{
                async searchSongs(q){
                  await new Promise(ok=>setTimeout(ok,5));
                  if (q==='save') {
                    c.storage.set('seen',{x:1});
                    c.secrets.set('account','隐藏 🔐');
                  }
                  if (q==='file') return c.files.describe(arguments[1]);
                  if (q==='bytes') return c.codec.hex.encode(new Uint8Array([0,65,66,0]).subarray(1,3));
                  if (q==='loop') while(true){}
                  if (q==='wait') {
                    c.storage.set('waiting',true);
                    await new Promise(resolve=>setTimeout(resolve,5000));
                    c.storage.set('late',true);
                  }
                  if (q==='probe') return [c.storage.get('waiting'),c.storage.get('late')];
                  if (q==='net') return c.net.fetch('https://example.invalid/');
                  return [q,c.storage.get('seen'),c.secrets.get('account'),token,$version]
                }
              }
            }})
          }
        """.trimIndent())
    )

    private fun PluginHost.query(q: String, account: String = "") =
        invoke("test", "search@1", "searchSongs", JSONArray().put(q), account)

    @Test fun pluginHttpDecisionsResumeTheSessionAndSurviveRestartWithoutCrossingUses() = runBlocking<Unit> {
        val files = bundle(code = """
            module.exports.activate = c => {
              let calls = 0
              c.sources.register({id:'test',capabilities:{
                'search@1':{ async searchSongs(q) {
                  ++calls
                  if (q === 'ask') {
                    try { await c.net.fetch('http://' + 'blocked.example.org/path?token=private') } catch (_) {}
                  }
                  return calls
                }},
                'playback.audio@1':{ getAudioSource(){return null} }
              }})
            }
        """.trimIndent()).toMutableMap()
        files["plugin.json"] = files.getValue("plugin.json").replace("auth@1","playback.audio@1")
        suspend fun pending() = withTimeout(5000) { pluginInteractions.current.first { it is AddressReview } as AddressReview }
        pluginInteractions.start()
        try {
            PluginHost(folder,cipher).use { host ->
                val staged = host.stage(files)
                host.install(staged, PluginGrants(setOf("net"), httpMode = HttpMode.Ask))
                val revision = host.list().single().revision
                val first = async(Dispatchers.IO) { host.query("ask") }
                val request = pending()
                assertEquals("http://blocked.example.org", request.origin)
                assertEquals(AddressUse.PluginRequest, request.use)
                request.accept(AddressChoice.Deny)
                assertEquals(1, first.await())
                val one = "http://cdn.example.org:8010"
                val audio = async(Dispatchers.IO) { host.checkUrl("test", "$one/a") }
                val prompt = pending()
                assertEquals(AddressUse.PluginAudio, prompt.use)
                prompt.accept(AddressChoice.Allow)
                audio.await()
                host.checkUrl("test", "$one/b")
                val current = host.list().single().grants
                assertTrue(current.addresses.getValue(one).audio == true)
                assertNull(current.addresses.getValue(one).publicAccess)
                assertFailsWith<PluginFailure> { host.checkUrl("test", one, false) }
                val checks = List(4) { n ->
                    async(Dispatchers.IO) { host.checkUrl("test", "http://edge$n.example.org/track") }
                }
                pending().accept(AddressChoice.PublicHttp)
                withTimeout(5000) { checks.forEach { it.await() } }
                assertEquals(2, host.query("next"))
                assertEquals(revision, host.list().single().revision)
                assertEquals(HttpMode.Public, host.list().single().grants.httpMode)
                assertNull(pluginInteractions.current.value)
            }
            PluginHost(folder,cipher).use { host ->
                val url = "http://other.example.org:9999/song"
                host.checkUrl("test", url)
                assertFailsWith<PluginFailure> { host.checkUrl("test", url, false) }
                assertFailsWith<PluginFailure> { host.checkUrl("test", "http://blocked.example.org/new") }
                val record = host.list().single()
                assertEquals(2, record.grants.addresses.size)
                assertEquals(HttpMode.Public, record.grants.httpMode)
                val editing = coda.ui.ReviewDraft(coda.online.packageReviewInfo(record.manifest,null,record,listOf(record),false))
                assertEquals(HttpMode.Public, editing.httpMode)
                editing.httpMode = HttpMode.Blocked
                val revoked = editing.read().grants
                assertEquals(setOf("http://blocked.example.org"), revoked.addresses.keys)
                host.grants(record.id, revoked)
                assertFailsWith<PluginFailure> { host.checkUrl("test", url) }
                host.grants(record.id, revoked.copy(httpMode = HttpMode.Ask))
                val inFlight = async(Dispatchers.IO) { runCatching { host.checkUrl("test", url) } }
                val old = pending()
                host.revoke(record.id)
                old.accept(AddressChoice.PublicHttp)
                assertTrue(withTimeout(5000) { inFlight.await().isFailure })
                assertEquals(HttpMode.Blocked, host.list().single().grants.httpMode)
            }
        } finally { pluginInteractions.stop() }
    }

    @Test fun restoredStaticCatalogNeedsNoWorkerUntilUseAndNeverPromotesBooleanProperties() = runBlocking {
        val code = """
            module.exports.activate = c => c.sources.register({id:'test',capabilities:{
              'search@1':{ searchAlbums:true,searchSongs(){return ['ok']} },
              'auth@1':{ createQr:true }
            }})
        """.trimIndent()
        PluginHost(folder,cipher).use { host ->
            val staged = host.stage(bundle(code = code))
            host.install(staged, PluginGrants(staged.manifest.permissions))
        }
        PluginHost(folder,cipher).use { host ->
            val gate = Gateway(host, LxRegistry(folder.resolve("lx")))
            repeat(3) { gate.refresh() }
            assertEquals(setOf("searchSongs"), gate.source("test").members)
            assertEquals(0, host.releaseIdleSessions(System.nanoTime()))
            assertEquals("ok", (host.query("q") as JSONArray).getString(0))
            assertEquals(1, host.releaseIdleSessions(System.nanoTime()))
            gate.refresh()
            assertEquals(0, host.releaseIdleSessions(System.nanoTime()))
            val cache = folder.walk().single { it.name.startsWith("catalog-") }
            assertFalse(cache.readBytes().decodeToString().contains("searchSongs"))
            cache.writeText("invalid")
            gate.refresh()
            assertEquals(1, host.releaseIdleSessions(System.nanoTime()))
            assertEquals(setOf("searchSongs"), gate.source("test").members)
            host.grants("test", host.list().single().grants.copy(deniedFeatures = setOf("search")))
            gate.refresh()
            assertTrue(gate.source("test").members.isEmpty())
            assertEquals(1, host.releaseIdleSessions(System.nanoTime()))
        }
    }

    @Test fun getAvailabilityIsAlwaysEvaluatedByTheLivePlugin() = runBlocking {
        PluginHost(folder,cipher).use { host ->
            val staged = host.stage(bundle(code = """
                module.exports.activate = c => c.sources.register({id:'test',
                  getAvailability(){return {configured:false,message:'choose service'}},
                  capabilities:{ 'search@1':{searchSongs(){return []}} }
                })
            """.trimIndent()))
            host.install(staged, PluginGrants(staged.manifest.permissions))
            val gate = Gateway(host,LxRegistry(folder.resolve("lx")))
            repeat(2) {
                gate.refresh()
                assertTrue("searchSongs" in gate.source("test").members)
                assertEquals(1, host.releaseIdleSessions(System.nanoTime()))
            }
        }
    }

    @Test fun ordinaryPluginTimersBlockRetirementUntilCancelledOrDelivered() = runBlocking {
        val code = """
            module.exports.activate = c => {
                let count = 0;
                const pulse = setInterval(() => count++, 15);
                c.sources.register({id:'test',capabilities:{'search@1':{
                    searchSongs(q) {
                        if (q === 'stop') clearInterval(pulse);
                        if (q === 'once') setTimeout(() => c.storage.set('finished',true),250);
                        return [count, c.storage.get('finished') === true];
                    }
                }}});
            }
        """.trimIndent()
        PluginHost(folder,cipher).use { host ->
            val staged = host.stage(bundle(code = code))
            host.install(staged,PluginGrants(staged.manifest.permissions))
            assertFalse(folder.walk().any { it.name.startsWith("catalog-") })
            val gate = Gateway(host,LxRegistry(folder.resolve("lx")))
            gate.refresh()
            repeat(6) {
                Thread.sleep(15)
                assertEquals(0,host.releaseBackgroundSessions(System.nanoTime()))
            }
            assertTrue((host.query("stop") as JSONArray).getInt(0) > 0)
            assertEquals(1,host.releaseBackgroundSessions(System.nanoTime()))
            host.query("stop")
            assertFalse((host.query("once") as JSONArray).getBoolean(1))
            assertEquals(0,host.releaseBackgroundSessions(System.nanoTime()))
            val deadline = System.nanoTime() + 4_000_000_000L
            while (host.releaseBackgroundSessions(System.nanoTime()) == 0) {
                check(System.nanoTime() < deadline) { "One-shot timer did not retire" }
                Thread.sleep(15)
            }
            assertTrue((host.query("stop") as JSONArray).getBoolean(1))
            assertEquals(1,host.releaseBackgroundSessions(System.nanoTime()))
        }
    }

    @Test fun activationUsingStoredStateDoesNotBecomeAStaticCatalog() = runBlocking {
        PluginHost(folder,cipher).use { host ->
            val staged = host.stage(bundle(code = """
                module.exports.activate = c => {
                    const search = { searchSongs() { c.storage.set('albums',true); return []; } };
                    if (c.storage.get('albums')) search.searchAlbums = () => [];
                    c.sources.register({id:'test',capabilities:{'search@1':search}});
                }
            """.trimIndent()))
            host.install(staged,PluginGrants(staged.manifest.permissions))
            val gate = Gateway(host,LxRegistry(folder.resolve("lx")))
            gate.refresh()
            assertEquals(setOf("searchSongs"),gate.source("test").members)
            host.query("enable")
            assertEquals(1,host.releaseBackgroundSessions(System.nanoTime()))
            gate.refresh()
            assertTrue("searchAlbums" in gate.source("test").members)
            assertFalse(folder.walk().any { it.name.startsWith("catalog-") })
        }
    }

    @Test fun aFileSelectionCannotBeRegisteredToAnotherPluginRevision() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle())
            host.install(staged, PluginGrants(staged.manifest.permissions))
            val original = host.list().single()
            val file = File(folder, "selected.wav").apply { writeText("temporary") }
            host.saveLogin("test", "a", "name", null, """{"id":"token"}""")
            assertFailsWith<IllegalStateException> { host.registerFile("test","a",file,original) }
            val handle = host.registerFile("test","a",file,host.list().single())
            host.releaseFile("test","a",handle)
        }
    }

    @Test fun likedPlaylistUsesItsOwnOrderAndMetadataInsteadOfTheAccountIndex() = runBlocking {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(mapOf(
                "plugin.json" to """{"id":"music","name":"测试曲库","coda":1,"main":"main.js","version":"1.0.0",
                    "permissions":[],"hosts":[],
                    "sources":[{"id":"music","name":"测试曲库","requires":["library@1","catalog@1","auth@1"]}]}""",
                "main.js" to """
                    module.exports.activate = c => {
                      const list = {id:'42',title:'喜欢',isLiked:true,ownerId:'me',trackCount:856,data:{key:'original'}};
                      const song = id => ({id:String(id),title:'歌曲'+id});
                      c.sources.register({id:'music',capabilities:{
                        'auth@1':{restoreSession:async()=>{}},
                        'library@1':{
                          getUserPlaylists:async()=>[list],
                          getLikedSongs:async()=>Array.from({length:856},(_,i)=>song(i+1))
                        },
                        'catalog@1':{getPlaylistDetail:async (p,limit,offset)=>{
                          if (p.id==='stale') return {songs:[song(7),song(3)]};
                          if (p.id==='paged') return {songs:[song(offset ? 3 : 7)],hasMore:!offset};
                          if (p.id!=='42' || p.data.key!=='original') throw Error('wrong playlist');
                          return {playlist:{id:p.id,title:'歌单详情',trackCount:852},
                            songs:[song(37),song(9),song(37),...Array.from({length:849},(_,i)=>song(1000-i))]};
                        }}
                      }});
                    }
                """.trimIndent(),
            ))
            host.install(staged, PluginGrants())
            host.saveLogin("music","me","测试",null,"""{"userid":"me"}""")
            LxRegistry(File(folder,"lx")).use { lx ->
                val gateway = Gateway(host,lx)
                gateway.refresh()
                val catalog = MusicCatalog(gateway)
                val list = catalog.browse("music","getUserPlaylists").entries.single()
                val page = catalog.detail(list)
                assertEquals(852, page.songs.size)
                assertEquals(listOf("37","9","37") + (1000 downTo 152).map(Int::toString), page.songs.map { it.id })
                assertFalse(page.more)
                assertEquals("歌单详情", page.title)
                assertEquals(852, JSONObject(assertNotNull(page.detail).raw).getInt("trackCount"))
                assertTrue(page.songs.all { it.accountId == "me" && it.installation == list.installation })
                val likes = catalog.browse("music","getLikedSongs")
                assertEquals(856, likes.songs.size)
                assertEquals("1", likes.songs.first().id)
                fun other(id: String) = list.copy(id = id,raw = JSONObject(list.raw).put("id",id).toString())
                assertFalse(catalog.detail(other("stale")).more)
                assertTrue(catalog.detail(other("paged")).more)
                val next = catalog.detail(other("paged"),1)
                assertFalse(next.more)
                assertEquals("3", next.songs.single().id)
            }
        }
    }

    @Test fun cloudOperationsUseOnlyTheConfirmedAccountAndReleaseTheLocalFile() = runBlocking<Unit> {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(mapOf(
                "plugin.json" to """{"id":"drive","name":"测试云盘","coda":1,"main":"main.js","version":"1.0.0",
                    "permissions":["files.pick"],"hosts":[],
                    "sources":[{"id":"drive","name":"测试云盘","requires":["coda.cloud@1","auth@1"]}]}""",
                "main.js" to """
                    module.exports.activate = c => {
                      let files = [{song:{id:'one',title:'Song'},cloudId:'drive-1'}];
                      c.sources.register({id:'drive',capabilities:{
                        'auth@1':{restoreSession:async()=>{}},
                        'coda.cloud@1':{
                          getCloudTracks:async()=>({items:files,size:3,maxSize:1073741824}),
                          uploadCloudFile:async handle=>{
                            const info = await c.files.describe(handle);
                            if (info.name !== '录音.wav' || info.size !== 3) throw Error('wrong file');
                            files.push({fileName:info.name,cloudId:18});
                          },
                          deleteCloudTrack:async (track,id)=>{
                            if ((id === 18 && track !== null) || (id === 'drive-1' && track.id !== 'one')) throw Error('wrong id');
                            files = files.filter(f=>f.cloudId !== id);
                          }
                        }
                      }})
                    }
                """.trimIndent(),
            ))
            val defaults = PluginGrants(staged.manifest.permissions)
            host.install(staged,defaults)
            host.saveLogin("drive","alice","Alice",null,"""{"userid":"alice","token":"fixture"}""")
            val gateway = Gateway(host,LxRegistry(File(folder,"lx")))
            val online = Platforms(gateway,Accounts(gateway),Management(gateway),MusicCatalog(gateway))
            online.refresh()
            val file = File(folder,"录音.wav").apply { writeText("abc") }
            val unapproved = gateway.snapshot("drive")
            assertFailsWith<IllegalStateException> { online.uploadCloudFile("drive",file.path,unapproved) }
            host.grants("drive",defaults.copy(deniedFeatures = defaults.deniedFeatures - "upload"))
            online.refresh()
            val identity = gateway.snapshot("drive")
            assertFailsWith<IllegalStateException> { online.uploadCloudFile("drive",file.path,unapproved) }
            assertFailsWith<IllegalStateException> {
                online.uploadCloudFile("drive",file.path,identity.copy(second = identity.second + 1))
            }
            assertFailsWith<IllegalStateException> {
                online.uploadCloudFile("drive",file.path,identity.copy(third = "bob"))
            }
            online.uploadCloudFile("drive",file.path,identity)
            val page = online.browse("drive","getCloudTracks")
            assertEquals("录音.wav",page.files.single().name)
            val track = page.songs.single()
            assertFails { online.mutate("drive","deleteCloudTrack",songs = listOf(track.copy(installation = "new"))) }
            assertFails { online.removeCloudFile(page.files.single().copy(account = "bob")) }
            online.removeCloudFile(page.files.single())
            online.mutate("drive","deleteCloudTrack",songs = listOf(track))
            val empty = online.browse("drive","getCloudTracks")
            assertTrue(empty.files.isEmpty() && empty.songs.isEmpty())
            assertEquals(1,host.releaseIdleSessions(System.nanoTime()))
        }
    }

    @Test fun backgroundRetiresOnlyIdleSessionsAndRestoresSavedStateOnDemand() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle())
            host.install(staged, PluginGrants(staged.manifest.permissions))
            val before = System.nanoTime()
            host.query("save")
            assertEquals(0, host.releaseIdleSessions(before))
            val file = File(folder, "track").apply { writeText("abc") }
            val handle = host.registerFile("test", "", file)
            assertEquals(0, host.releaseIdleSessions(System.nanoTime()))
            host.releaseFile("test", "", handle)
            host.invoke("test", "auth@1", "createQr")
            assertEquals(1, host.releaseIdleSessions(System.nanoTime()))
            assertEquals(0, host.releaseIdleSessions(System.nanoTime()))
            assertEquals("隐藏 🔐", (host.query("reload") as JSONArray).getString(2))
            host.saveLogin("test", "a", "name", null, """{"id":"token"}""")
            val first = host.query("user", "a") as JSONArray
            assertEquals("login", first.getString(2))
            assertEquals(1, host.releaseIdleSessions(System.nanoTime()))
            val restored = host.query("user", "a") as JSONArray
            assertEquals("login", restored.getString(2))
            assertEquals("token", restored.getString(3))
            assertFalse(host.paused("test"))
        }
    }

    @Test fun emptyWorkerPreparationRespectsTheCurrentGrantsAndStartsNoScript() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle())
            host.install(staged,PluginGrants(staged.manifest.permissions))
        }
        PluginHost(folder, cipher).use { host ->
            val sources = listOf("unknown","test")
            assertFalse(host.prepareSearch(sources))
            assertFalse(host.prepareWorker("test"))
            val defaults = host.list().single().grants
            val allowed = defaults.copy(deniedFeatures = defaults.deniedFeatures - "prefetch")
            host.grants("test", allowed.copy(deniedFeatures = allowed.deniedFeatures + "search"))
            assertFalse(host.prepareSearch(sources))
            host.grants("test", allowed)
            assertFalse(host.prepareSearch(listOf("unknown")))
            assertTrue(host.prepareSearch(sources))
            assertFalse(host.prepareWorker("test"))
            assertEquals(0,host.releaseIdleSessions(System.nanoTime()))
            assertEquals("active", (host.query("active") as JSONArray).getString(0))
            assertEquals(1,host.releaseBackgroundSessions(System.nanoTime()))
            assertTrue(host.prepareWorker("test"))
            assertEquals(0,host.releaseBackgroundSessions(System.nanoTime()))
        }
    }

    @Test fun fanOutClosesColdSourcesFirstThenCurrentAndUpcomingAtTheirOwnDeadlines() {
        PluginHost(folder, cipher).use { host ->
            repeat(6) { i ->
                val id = "test$i"
                val staged = host.stage(bundle().mapValues { it.value.replace("test",id) })
                host.install(staged, PluginGrants(staged.manifest.permissions))
                host.registration(id)
            }
            val now = System.nanoTime()
            val priority = PluginPriority("test0","test1")
            assertEquals(2, host.release(PluginSweep(now - 120_000_000_000L,priority,now)))
            assertEquals(2, host.release(PluginSweep(now, priority)))
            assertEquals(1, host.release(PluginSweep(now + 10_000_000_000L, priority)))
            assertEquals(1, host.release(PluginSweep(now + 15_000_000_000L, priority)))
            assertEquals(0, host.release(PluginSweep(now, PluginPriority())))
        }
    }

    @Test fun upcomingSourceAddsOneBoundedGracePeriodWithoutChangingLastUse() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle())
            host.install(staged, PluginGrants(staged.manifest.permissions))
            host.query("save")
            val before = System.nanoTime()
            assertEquals(0,host.releaseBackgroundSessions(before,"test"))
            assertEquals(0,host.releaseBackgroundSessions(before + 5_000_000_000L,"test"))
            assertEquals(1,host.releaseBackgroundSessions(before + 15_000_000_000L,"test"))
            assertEquals("隐藏 🔐", (host.query("reload") as JSONArray).getString(2))
            assertEquals(1,host.releaseBackgroundSessions(System.nanoTime(),"other"))
        }
    }

    @Test fun packagePermissionsAndLifetimes() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle())
            val grants = PluginGrants(staged.manifest.permissions, staged.manifest.hosts)
            host.install(staged, grants)
            assertTrue(host.registration("test").getJSONObject("search@1").getBoolean("searchSongs"))
            assertEquals("隐藏 🔐", (host.query("save") as JSONArray).getString(2))
            assertEquals("4142", host.query("bytes"))
            assertEquals("permission-denied", assertFailsWith<PluginFailure> { host.query("net") }.code)
            val input = File(folder, "test.bin").apply { writeText("abc") }
            val handle = host.registerFile("test", "", input)
            val info = host.invoke("test","search@1","searchSongs",JSONArray().put("file").put(handle)) as JSONObject
            assertEquals("900150983cd24fb0d6963f7d28e17f72", info.getString("md5"))
            host.releaseFile("test", "", handle)
            host.saveLogin("test","a","name",null,"""{"id":"token"}""")
            val account = host.query("user","a") as JSONArray
            assertTrue(account.isNull(2))
            assertEquals("token", account.getString(3))
            host.forget("test","a")
            assertFails { host.query("user","a") }
            host.enable("test",false)
            assertFails { host.query("disabled") }
            host.enable("test",true)
            assertEquals("隐藏 🔐", (host.query("reload") as JSONArray).getString(2))
            assertFails { host.install(host.stage(bundle(2, "throw Error('bad');")), grants) }
            assertEquals(1, (host.query("still") as JSONArray).getInt(4))
            host.install(host.stage(bundle(2)), grants)
            assertEquals(2, (host.query("next") as JSONArray).getInt(4))
            host.rollback("test")
        }
        PluginHost(folder, cipher).use { host ->
            assertEquals(1, (host.query("query") as JSONArray).getInt(4))
            host.revoke("test")
            assertFails { host.enable("test", true) }
            host.remove("test")
            assertTrue(host.list().isEmpty())
        }
    }

    @Test fun rejectUnsafePackagesAndOpaqueNetworkTargets() {
        PluginHost(folder, cipher).use { host ->
            for (name in listOf("../file", "NUL.txt", "con", "dir./a", "file ", "foo:bar", "PruN/../a"))
                assertFails { host.stage(bundle() + (name to "bad")) }
            assertFails { host.stage(bundle() + ("MAIN.js" to "alias")) }
            assertFails { host.stage(bundle() + ("coda.sig.json" to "{}")) }
            assertFails { host.stage(bundle().mapValues { it.value.replace("\"coda\":1", "\"coda\":99") }) }
            val staged = host.stage(bundle())
            File(staged.directory,"main.js").appendText(" // after review")
            assertFails { host.install(staged, PluginGrants()) }
        }
        for (url in listOf("https://127.0.0.1","https://[::1]","https://localhost","https://example.org@localhost"))
            assertFails { PluginNetworkPolicy.url(url, { true }) }
    }

    @Test fun legacyTimersAndPermissions() {
        LxHost(setOf("example.org")).use { lx ->
            val result = lx.load("""
                lx.on('request', async ({info}) => {
                    await new Promise(resolve=>setTimeout(resolve,25));
                    return info.url;
                });
                lx.send('inited',{sources:{kw:{type:'music', actions:['musicUrl'],qualitys:['128k']}}});
            """)
            assertEquals(listOf("128k"),result["kw"])
            assertFalse(lx.releaseIdle(System.nanoTime() - 1_000_000_000))
            assertTrue(lx.releaseIdle(System.nanoTime()))
            assertFalse(lx.releaseIdle(System.nanoTime()))
            val url = "https://example.org/audio"
            assertEquals(url,lx.request("kw","musicUrl",JSONObject().put("url",url)))
            assertFails { lx.request("kw","musicUrl",JSONObject().put("url","https://example.net/")) }
        }
    }

    // Unmodified v0.1.7 SDK package, with only external HTTP replaced by a fixed payload.
    @Test fun sdkPreviewSearchAndAudio() {
        val names = listOf("plugin.json", "index.js", "locales/en.json", "locales/zh-Hans.json")
        val files = names.associateWith { checkNotNull(javaClass.getResource("/plugins/sample/$it")).readText() }
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(files)
            val source = staged.manifest.id
            val grants = PluginGrants(staged.manifest.permissions, staged.manifest.hosts, dynamicMedia = true)
            host.install(staged, grants)
            val url = "https://audio.example.org/demo"
            host.checkUrl(source,url)
            assertFails { host.checkUrl(source,url,false) }
            val audio = host.invoke(source,"playback.audio@1","getAudioSource",
                JSONArray().put(JSONObject().put("data",JSONObject().put("preview",url)))) as JSONObject
            assertEquals(url,audio.getString("url"))
            val bridge = object : CodaBridge {
                override val deviceId = "test"
                override fun changed(source: String) {}
                override fun call(method: String, args: JSONArray, progress: (Long,Long)->Unit): Any? {
                    if (method == "storage.get") return null
                    require(method == "net.fetch")
                    val target = args.getJSONObject(0).getString("url")
                    require(target.startsWith("https://itunes.apple.com/search?"))
                    val body = """{"resultCount":1,"results":[{"trackId":123,"trackName":"标题","previewUrl":"$url"}]}"""
                    return JSONObject().put("status",200).put("headers",JSONObject()).put("url",target)
                        .put("body",Base64.getEncoder().encodeToString(body.toByteArray()))
                }
            }
            WorkerPool().use { pool ->
                lateinit var link: WorkerPool.Link
                val calls = CodaCalls(staged.manifest,bridge,{op,data -> link.send(op,data)},{ link.close() })
                link = pool.open { frame ->
                    if (frame.op in setOf("runtime_lost","timeout","script")) calls.close(frame.op)
                    else link.acknowledge(frame, calls.request(frame.op,frame.seq,frame.data).toByteArray())
                }
                val dir = host.packages.directory(source,staged.digest)
                calls.activate(CodaWire.load(staged.manifest,dir,JSONObject().put("language","zh-CN")))
                val result = calls.invoke(source,"search@1","searchSongs",JSONArray().put("音乐").put(5).put(0)) as JSONObject
                val item = result.getJSONArray("items").getJSONObject(0)
                assertEquals("123",item.getString("id"))
                val response = calls.invoke(source,"playback.audio@1","getAudioSource",JSONArray().put(item)) as JSONObject
                assertEquals(url,response.getString("url"))
                calls.close()
            }
        }
    }
    @Test fun codecAndCryptoVectors() {
        val js = """
        exports.activate = coda => coda.sources.register({id:'test',capabilities:{'search@1':{
          async run(data,handle){
            const c=coda.codec, k=coda.crypto;
            const view=new Uint8Array([8,0,255,128,4]).subarray(1,4);
            const key=c.hex.decode('000102030405060708090a0b0c0d0e0f');
            const zero=new Uint8Array(16);
            const tag=k.aes.encrypt(zero,zero,{mode:'gcm',iv:zero.slice(0,12)});
            const back=k.aes.decrypt(tag.slice(0,16),zero,{mode:'gcm',iv:zero.slice(0,12),tag:tag.slice(16)});
            return {
              data:new TextDecoder().decode(new TextEncoder().encode(data)),
              big:2n**80n,
              md5:k.md5('abc'), hmac:k.hmac('sha256','key','The quick brown fox jumps over the lazy dog'),
              aes:k.aes.encrypt({hex:'00112233445566778899aabbccddeeff'},key,{mode:'ecb',padding:false,output:'hex'}),
              des:k.des.encrypt({hex:'0123456789abcdef'},{hex:'133457799BBCDFF1'},{mode:'ecb',padding:false,output:'hex'}),
              gcm:c.hex.encode(tag),back:c.hex.encode(back),
              view:c.hex.encode(c.concat(view,new DataView(view.buffer,2,2),{base64:'YQ=='},[65])),
              formats:['raw','gzip','zlib'].map(f=>c.hex.encode(c.zlib.inflate(c.zlib.deflate(view,f),f))),
              bytes:c.hex.encode(await coda.files.read(handle)),
              timing:coda.decrypt.lrcxTiming('[kuwo:13]')(17,3),
              random:k.randomBytes(16).length,
              url:new URL('../x?a=two words','https://test.invalid/a/b').href,
              empty:c.hex.encode(c.utf8.encode('')), fallback:coda.storage.get('missing','fallback'),
              scheme:coda.decrypt.schemes().lyrics
            }
          }
        }}});
        """
        val host = PluginHost(folder, cipher)
        host.use {
        val staged = host.stage(bundle(code = js))
        host.install(staged,PluginGrants(staged.manifest.permissions))
        val file = File(folder,"bytes.dat").apply { writeBytes(byteArrayOf(0,49,-1)) }
        val handle = host.registerFile("test","",file)
        val unicode = "中\u0000文🔊'\"\\"
        val result = host.invoke("test","search@1","run",JSONArray().put(unicode).put(handle)) as JSONObject
        assertEquals(unicode, result.getString("data"))
        assertEquals("1208925819614629174706176", result.getString("big"))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", result.getString("md5"))
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", result.getString("hmac"))
        assertEquals("69c4e0d86a7b0430d8cdb78070b4c55a", result.getString("aes"))
        assertEquals("85e813540f0ab405", result.getString("des"))
        assertEquals("0388dace60b6a392f328c2b971b2fe78ab6e47d42cec13bdf53a67b21257bddf", result.getString("gcm"))
        assertEquals("00".repeat(16), result.getString("back"))
        assertEquals("00ff80ff806141", result.getString("view"))
        assertEquals("""["00ff80","00ff80","00ff80"]""", result.getJSONArray("formats").toString())
        assertEquals("0031ff", result.getString("bytes"))
        assertEquals(10, result.getJSONObject("timing").getInt("start"))
        assertEquals(7, result.getJSONObject("timing").getInt("duration"))
        assertEquals(16, result.getInt("random"))
        assertEquals("https://test.invalid/x?a=two%20words", result.getString("url"))
        assertEquals("", result.getString("empty"))
        assertEquals("fallback", result.getString("fallback"))
    }
    }
    @Test fun rollbackCannotElevateAndRefreshCannotImportOtherAccount() {
        PluginHost(folder, cipher).use { host ->
            val first = host.stage(bundle())
            val grants = PluginGrants(first.manifest.permissions, first.manifest.hosts)
            host.install(first, grants)
            host.invoke("test", "auth@1", "createQr")
            host.saveLogin("test","a","A",null,"""{"id":"one"}""")
            assertEquals("login", (host.query("initial","a") as JSONArray).getString(2))
            host.query("save","a")
            host.invoke("test", "auth@1", "createQr")
            host.saveLogin("test","a","A",null,"""{"id":"two"}""", transferLoginState = false)
            val refreshed = host.query("refreshed","a") as JSONArray
            assertEquals("隐藏 🔐", refreshed.getString(2))
            assertEquals("two", refreshed.getString(3))
            host.install(host.stage(bundle(2)), PluginGrants(setOf("storage")))
            host.rollback("test")
            assertEquals(setOf("storage"), host.list().single().grants.permissions)
            assertFailsWith<PluginFailure> { host.query("read","a") }
        }
    }

    @Test fun interruptedCallerAndRunawayScriptAreContained() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle())
            host.install(staged,PluginGrants(staged.manifest.permissions))
            val task = java.util.concurrent.FutureTask { host.query("wait") }
            Thread(task).start()
            val until = System.nanoTime() + 3_000_000_000L
            while (!(host.query("probe") as JSONArray).optBoolean(0)) check(System.nanoTime() < until)
            assertEquals(0, host.releaseIdleSessions(System.nanoTime()))
            assertTrue(task.cancel(true))
            val failure = assertFailsWith<PluginFailure> { host.query("loop") }
            assertEquals("timeout",failure.code)
            val recovered = host.query("probe") as JSONArray
            assertTrue(recovered.getBoolean(0))
            assertTrue(recovered.isNull(1))
        }
    }

    @Test fun disablingWithoutRunningAndPausingRepeatedFailures() {
        PluginHost(folder, cipher).use { host ->
            val staged = host.stage(bundle(code = "throw Error('token=private')"))
            host.install(staged, PluginGrants(staged.manifest.permissions), enabled = false)
            assertFalse(host.list().single().enabled)
            assertFails { host.registration("test") }
            assertFalse(host.paused("test"))
            host.enable("test", true)
            repeat(3) { assertFails { host.registration("test") } }
            val deadline = System.nanoTime() + 1_000_000_000L
            while (!host.paused("test") && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(host.paused("test"), host.pluginLog("test").toString())
            assertEquals("paused", assertFailsWith<PluginFailure> { host.registration("test") }.code)
            assertTrue(host.pluginLog("test").none { "private" in it })
            host.clearPluginLog("test")
            assertTrue(host.pluginLog("test").isEmpty())
            assertTrue(host.paused("test"))
            assertFails { host.restart("test") }
            assertFalse(host.paused("test"))
            host.install(host.stage(bundle(2)), PluginGrants(staged.manifest.permissions))
            host.registration("test")
        }
    }

    @Test fun diagnosticsAreBoundedAndTransient() {
        var clock = 0L
        val health = PluginHealth { clock }
        assertFalse(health.terminal("x","runtime_lost"))
        clock += 61_000_000_000L
        assertFalse(health.terminal("x","timeout"))
        assertFalse(health.terminal("x","runtime_lost"))
        assertFalse(health.terminal("x","cancelled"))
        assertTrue(health.terminal("x","script"))
        repeat(200) { health.event("x", "event-$it") }
        assertEquals(100,health.entries("x").size)
        assertTrue(health.entries("x").first().endsWith("event-100"))
        assertFalse(health.paused("y"))
        health.forget("x")
        assertFalse(health.paused("x"))
        assertTrue(health.entries("x").isEmpty())
    }

    @Test fun restartRetainsDataAndClearRemovesIt() {
        val toast = java.util.concurrent.CompletableFuture<String>()
        PluginHost(folder, cipher) { toast.complete(it) }.use { host ->
            val first = host.stage(bundle().mapValues { (_,text) ->
                text.replace("if (q==='save') {", "if (q==='save') { c.log.warn('private'); c.ui.toast('成功');")
            })
            host.install(first,PluginGrants(first.manifest.permissions))
            host.query("save")
            assertTrue(toast.get(2, java.util.concurrent.TimeUnit.SECONDS).endsWith("成功"))
            assertTrue(host.pluginLog("test").any { "警告" in it })
            assertTrue(host.pluginLog("test").none { "private" in it })
            val before = host.list().single()
            host.restart("test")
            assertEquals("cancelled", assertFailsWith<PluginFailure> {
                host.invoke("test","search@1","searchSongs",JSONArray().put("save"),expected=before)
            }.code)
            assertEquals("隐藏 🔐", (host.query("reload") as JSONArray).getString(2))
            host.saveLogin("test","a","A",null,"""{"id":"one"}""")
            host.clearData("test")
            val cleared = host.query("reload") as JSONArray
            assertTrue(cleared.isNull(1))
            assertTrue(cleared.isNull(2))
            assertFails { host.query("user","a") }
        }
    }

    @Test fun diagnosticsLinkLoginAndWorkerRequestsWithoutRecordingInputs() = kotlinx.coroutines.runBlocking<Unit> {
        coda.Diagnostics(folder).use { log ->
            log.setMode(coda.LogMode.DETAILED)
            PluginHost(folder, cipher).use { host ->
                coda.online.LxRegistry(File(folder, "lx")).use { lx ->
                    val gate = coda.online.Gateway(host, lx, log)
                    val script = """
                        module.exports.activate = c => {
                          c.sources.register({id:'test',capabilities:{
                            'auth@1':{
                              sendSmsCode(){return true},
                              smsLogin(){return {credentials:{userId:'private-user',cookie:'private-cookie'}}}
                            },
                            'search@1':{searchSongs(){return c.net.fetch('https://example.invalid/private-path')}}
                          }})
                        }
                    """.trimIndent()
                    val staged = host.stage(bundle(code = script))
                    host.install(staged, PluginGrants(staged.manifest.permissions, staged.manifest.hosts))
                    gate.refresh()
                    val accounts = coda.online.Accounts(gate)
                    accounts.sendSms("test", "12345678901", "86")
                    accounts.smsLogin("test", "12345678901", "86", "private-code")
                    assertFailsWith<PluginFailure> { gate.call("test", "searchSongs", "private-query") }
                    val rows = log.snapshot().entries
                    val send = rows.single { it.name == "login.sendsmscode.completed" }
                    val save = rows.single { it.name == "login.save.completed" }
                    assertNotNull(send.operation)
                    assertEquals(send.operation, save.operation)
                    assertEquals("test", save.pluginId)
                    assertEquals(rows.single { it.name == "login.confirm.completed" }.span, save.parent)
                    val search = rows.single { it.name == "plugins.searchsongs.failed" }
                    val dispatch = rows.single { it.name == "plugins.dispatch.failed" && it.operation == search.operation }
                    val transfer = rows.single { it.name == "plugins.transfer.failed" }
                    assertEquals("test", transfer.pluginId)
                    assertEquals("searchSongs", transfer.member)
                    assertEquals(search.operation, transfer.operation)
                    assertEquals(assertNotNull(search.span), dispatch.parent)
                    assertEquals(assertNotNull(dispatch.span), transfer.parent)
                    assertTrue(rows.none { "private-" in it.raw || "12345678901" in it.raw || "example.invalid" in it.raw })
                }
            }
        }
    }

    @Test fun pluginAlreadyCurrentIsNotAnError() = kotlinx.coroutines.runBlocking<Unit> {
        coda.Diagnostics(folder).use { log ->
            PluginHost(folder, cipher).use { host ->
                coda.online.LxRegistry(File(folder,"lx")).use { lx ->
                    val gate = coda.online.Gateway(host,lx,log)
                    val management = coda.online.Management(gate) { manifest, _, _ ->
                        PluginGrants(manifest.permissions,manifest.hosts)
                    }
                    val file = File(folder,"demo.codaplugin").apply { writeBytes(archive(bundle())) }
                    management.install(file.path)
                    val feed = File(folder,"feed.json").apply {
                        writeText("""{"plugins":[{"id":"test","name":"test","version":"1.0.0","url":"https://example.org/plugin"}]}""")
                    }
                    management.install(feed.path)
                    val sources = gate.state.value.sources
                    assertFalse(management.update("test"))
                    assertFalse(management.updateAll())
                    assertSame(sources,gate.state.value.sources)
                    val rows = log.snapshot().entries
                    assertEquals(2,rows.count { it.name == "plugins.update.current" })
                    assertTrue(rows.none { it.level == coda.LogLevel.ERROR })
                }
            }
        }
    }

    @Test fun batchReviewAndDispatch() = kotlinx.coroutines.runBlocking {
        PluginHost(folder, cipher).use { host ->
            coda.online.LxRegistry(File(folder,"lx")).use { lx ->
                val gateway = coda.online.Gateway(host,lx)
                val approvals = mutableListOf<String>()
                val management = coda.online.Management(gateway) { manifest, _, _ ->
                    approvals.add(manifest.id)
                    PluginGrants(manifest.permissions, manifest.hosts)
                }
                val scripts = listOf("radio", "stream")
                val files = scripts.map { id ->
                    File(folder, "$id.codaplug").apply { writeBytes(archive(bundle().mapValues { it.value.replace("test",id) })) }.path
                }
                management.installBatch(files)
                val original = gateway.state.value.sources
                val subscription = File(folder, "index.json").apply {
                    writeText("""{"plugins":[{"id":"radio","name":"radio","version":"2.0.0","url":"https://example.org/radio"}]}""")
                }
                assertFalse(gateway.state.value.plugins.single { it.id == "radio" }.updateable)
                management.install(subscription.path)
                assertSame(original, gateway.state.value.sources)
                assertTrue(gateway.state.value.plugins.single { it.id == "radio" }.updateable)
                management.unsubscribe(gateway.state.value.subscriptions.single())
                assertSame(original, gateway.state.value.sources)
                assertFalse(gateway.state.value.plugins.single { it.id == "radio" }.updateable)
                assertEquals(scripts,approvals)
                assertEquals(scripts.toSet(),gateway.state.value.sources.map { it.id }.toSet())
                management.restart("radio")
                assertTrue(management.pluginLog("radio").any { "重新启动" in it })
                management.clearPluginLog("radio")
                assertTrue(management.pluginLog("radio").isEmpty())
                management.enable("stream",false)
                assertEquals("radio",gateway.state.value.sources.single().id)
            }
        }
    }

    @Test fun originApprovalDoesNotWidenScope() {
        assertEquals("https://example.org", coda.online.reviewedOrigin("HTTPS://example.org:443/"))
        assertEquals("https://example.org:8443", coda.online.reviewedOrigin("https://example.org:8443"))
        for (url in listOf("example.org", "http://localhost", "https://127.0.0.1",
            "https://a:b@example.org", "https://example.org#x", "https://example.org?key=value",
            "https://example.org//", "https://example.org/../", "https://example.org/%2f", "https://example.org/path"))
            assertFails(url) { coda.online.reviewedOrigin(url) }
    }

    @Test fun syncApprovesLocallyAndRejectsTampering() = kotlinx.coroutines.runBlocking {
        PluginHost(File(folder,"one"),cipher).use { a ->
            val files = bundle() + ("音频/测🔈.txt" to "音频") + ("音频/é.txt" to "测试")
            val offered = a.stage(files)
            a.install(offered,PluginGrants(offered.manifest.permissions))
            a.mode("test","test",SourceMode.MatchOnly)
            a.saveLogin("test","secret-identity","name",null,"""{"id":"account-token"}""")
            val value = a.syncPackages().getValue("test")
            assertEquals("matchOnly",value.getJSONObject("package").getJSONObject("states").getString("test"))
            assertFalse(value.toString().contains("secret-identity"))
            assertFalse(value.toString().contains("account-token"))
            val envelope = a.packageEnvelope("test",offered.digest)
            assertEquals(files.keys,envelope.keySet())
            PluginHost(File(folder,"two"),cipher).use { b ->
                coda.online.LxRegistry(File(folder,"lx")).use { lx ->
                    var approvals = 0
                    val management = coda.online.Management(coda.online.Gateway(b,lx)) { _, _, _ ->
                        approvals++
                        PluginGrants(setOf("storage"))
                    }
                    for ((name,content) in listOf("../plugin.json" to "", "main.js" to "AA==",
                        "音频/e\u0301.txt" to "", "MAIN.JS" to "", "音频/测🔈.txt" to "")) {
                        val broken = JSONObject(envelope.toString()).put(name,content)
                        assertFails { management.receivePackage("test",value,broken) }
                    }
                    assertEquals(0,approvals)
                    management.receivePackage("test",value,envelope)
                    assertEquals(1,approvals)
                    val received = b.list().single()
                    assertEquals(SourceMode.MatchOnly,received.modes["test"])
                    assertEquals(setOf("storage"),received.grants.permissions)
                    assertTrue(received.logins.isEmpty())
                    assertEquals(offered.digest,received.digest)
                    value.getJSONObject("package").getJSONObject("states").put("test","disabled")
                    management.receivePackage("test",value,envelope)
                    assertEquals(2,approvals)
                    assertFalse(b.list().single().enabled)
                }
            }
        }
    }

    @Test fun syncSubscriptionsCommitAsOneEncryptedDocument() {
        val store = PluginPackages(folder,cipher=cipher)
        val all = (1..64).map { "https://index.example.org/$it" }.toSet()
        val extra = "https://index.example.org/65"
        store.preflightIndexes(all, emptySet())
        assertTrue(store.indexes().isEmpty())
        store.mergeIndexes(all,emptySet())
        assertFails { store.mergeIndexes(setOf(extra), emptySet()) }
        assertFails { store.mergeIndexes(setOf(extra,"https://index.example.org/?secret=leak"),all) }
        assertEquals(all,PluginPackages(folder,cipher=cipher).indexes().map { it.url }.toSet())
        store.mergeIndexes(setOf(extra),all)
        assertEquals(extra,PluginPackages(folder,cipher=cipher).indexes().single().url)
        for (url in listOf("http://example.org","https://user@example.org","https://example.org/#fragment",
            "https://example.org/?access=secret","https://192.168.2.3/","https://address.local/")) {
            assertNull(syncedPluginAddress(url))
        }
    }

    @Test fun failedTakeoverPreservesWorkingOwner() {
        PluginHost(folder,cipher).use { host ->
            val first = host.stage(bundle())
            host.install(first,PluginGrants(first.manifest.permissions))
            val alternate = bundle(code="throw Error('bad')").toMutableMap()
            alternate["plugin.json"] = alternate.getValue("plugin.json").replaceFirst("test","other")
            val rejected = host.stage(alternate)
            host.install(rejected,PluginGrants(),enabled=false)
            assertFails { host.enable("other",true) }
            assertFails { host.mode("other","test",SourceMode.Enabled) }
            assertTrue(host.list().single { it.owns("test") }.id=="test")
            assertEquals("4142",host.query("bytes"))
        }
    }

    @Test fun asyncUndefinedAndNullRoundTrip() {
        val script = """
          exports.activate = c => c.sources.register({id:'test',capabilities:{'search@1':{
            async nil(){ return null }, async voided(){ await Promise.resolve(); },
            async array(){ return [null, undefined, false, 0, ''] }
          }}})
        """
        PluginHost(folder,cipher).use { host ->
            host.install(host.stage(bundle(code=script)),PluginGrants())
            assertNull(host.invoke("test","search@1","nil"))
            assertNull(host.invoke("test","search@1","voided"))
            assertEquals("""[null,null,false,0,""]""",host.invoke("test","search@1","array").toString())
        }
    }

    @Test fun qrVerificationRetainsOnlyThePolledPageUntilCancelled() {
        val bridge = object : CodaBridge {
            override val deviceId = "test"
            override fun changed(source: String) {}
            override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit) = error("unexpected")
            override fun callAsync(capability: String?, member: String?, method: String, args: JSONArray,
                                   progress: (Long, Long) -> Unit) = (capability == "auth@1" && member == "checkLogin")
        }
        val manifest = PluginManifest.parse(JSONObject(bundle().getValue("plugin.json")))
        val replies = java.util.concurrent.LinkedBlockingQueue<JSONArray>()
        lateinit var calls: CodaCalls
        var sequence = 0
        fun attributed(id: Int, op: String, handle: String = "page", method: String = "ui.page"): Boolean {
            val request = CodaWire.args(id, JSONArray().put(op).put(handle))
            assertEquals("{}", calls.request(method, ++sequence, request))
            val reply = assertNotNull(replies.poll(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(sequence, reply.getInt(0))
            assertTrue(reply.getBoolean(1))
            return reply.getBoolean(2)
        }
        var poll = 0
        var status = "waiting"
        var touch = true
        calls = CodaCalls(manifest, bridge, { op, bytes ->
            val args = CodaWire.array(bytes.decodeToString())
            if (op == "reply") replies.add(args)
            else {
                poll = args.getInt(0)
                if (touch) assertTrue(attributed(poll, "evaluate"))
                val result = JSONObject().put("status", status).toString()
                calls.request("settle", 0, CodaWire.args(poll, true, result))
            }
        }, {})
        try {
            val registration = JSONObject("""{"capabilities":{"auth@1":{"values":{},"members":["checkLogin","cancelQr"]}}}""")
            calls.request("sources.register", 0, CodaWire.args("test", registration))
            fun invoke(member: String = "checkLogin") {
                calls.invoke("test", "auth@1", member, JSONArray())
            }
            invoke()
            assertFalse(attributed(poll, "script"))
            status = "scanned"
            invoke()
            val origin = poll
            touch = false
            invoke()
            assertTrue(attributed(origin, "script"))
            assertTrue(attributed(origin, "show"))
            assertFalse(attributed(poll, "show"))
            assertFalse(attributed(origin, "open"))
            assertFalse(attributed(origin, "cookies"))
            assertFalse(attributed(origin, "show", "other-page"))
            assertFalse(attributed(origin, "show", method = "ui.webSession"))
            invoke("cancelQr")
            assertFalse(attributed(origin, "show"))
            touch = true
            invoke()
            val last = poll
            status = "expired"
            invoke()
            assertFalse(attributed(last, "evaluate"))
        } finally { calls.close() }
    }

    @Test fun smsDialogCanResumeUntilCancellationOrExpiryAndPagingKeepsLegacyFirstReads() = runBlocking<Unit> {
        val script = """
            function page(args, cloud) {
              if(args.length === 0) return {items: cloud
                ? [{song:{id:'first'},cloudId:'f1'},{song:null,fileName:'demo',cloudId:'f2'}]
                : [{id:'first',title:'a'}],hasMore:true};
              if(args[0] !== 50 || args[1] !== (cloud ? 2 : 1)) throw Error("wrong page");
              return {items:cloud ? [{song:{id:'second'},cloudId:'f3'}] : [{id:'second',title:'b'}],hasMore:false};
            }
            exports.activate = c => c.sources.register({id:'test',capabilities:{
              'auth@1':{sendSmsCode:()=>({resendSeconds:45}),smsLogin:()=>({credentials:{userId:'fixture'}}),
                restoreSession:()=>{}},
              'library@1':{getUserPlaylists:(...args)=>page(args,false)},
              'coda.cloud@1':{getCloudTracks:(...args)=>page(args,true)}
            }});
        """
        PluginHost(folder, cipher).use { host ->
            LxRegistry(folder.resolve("lx")).use { lx ->
                val staged = host.stage(bundle(code = script).mapValues { (name, text) ->
                    if (name == "plugin.json") text.replace("search@1", "library@1\",\"coda.cloud@1") else text
                })
                host.install(staged,PluginGrants(staged.manifest.permissions,staged.manifest.hosts))
                val gate = Gateway(host,lx)
                gate.refresh()
                var now = 0L
                val accounts = Accounts(gate) { now }
                suspend fun send() = accounts.sendSms("test","00000000","852")
                send()
                assertEquals("852",accounts.pendingSms("test")?.country)
                accounts.cancelLogin("test",null)
                assertNull(accounts.pendingSms("test"))
                assertEquals(45,accounts.smsRetrySeconds("test"))
                now += 45_000
                send()
                now += 300_000
                assertNull(accounts.pendingSms("test"))
                assertFailsWith<IllegalStateException> { accounts.smsLogin("test","00000000","852","000000") }
                send()
                gate.refresh()
                val receipt = assertNotNull(accounts.pendingSms("test"))
                assertFailsWith<IllegalStateException> { accounts.smsLogin("test","00000001","852","000000") }
                accounts.smsLogin("test",receipt.phone,receipt.country,"000000")
                assertNull(accounts.pendingSms("test"))
                gate.refresh()
                val catalog = MusicCatalog(gate)
                for (member in listOf("getCloudTracks","getUserPlaylists")) {
                    val request = coda.ui.Request()
                    request.loadPage { catalog.browse("test",member,it) }
                    assertTrue(request.page.more)
                    request.loadPage { catalog.browse("test",member,it) }
                    assertFalse(request.page.more)
                    val result = request.page
                    assertEquals(listOf("first","second"),result.songs.map { it.id } + result.entries.map { it.id })
                    if (member == "getCloudTracks") assertEquals("demo",result.files.single().name)
                }
            }
        }
    }

    @Test fun smsResendKeepsTheWorkerAndHonorsThePluginDelay() = kotlinx.coroutines.runBlocking<Unit> {
        val script = """
            exports.activate = c => {
              let count = 0;
              c.sources.register({id:'test',capabilities:{'auth@1':{
                sendSmsCode(input) {
                  if (input.countryCode !== '852' || input.phone !== '00000000') throw Error('bad input');
                  count++;
                  return {resendSeconds:45};
                },
                smsLogin() {return {credentials:{userId:'fixture',count:String(count)}}}
              }}})
            }
        """
        PluginHost(folder, cipher).use { host ->
            coda.online.LxRegistry(File(folder, "lx")).use { lx ->
                val gate = coda.online.Gateway(host, lx)
                val staged = host.stage(bundle(code = script))
                host.install(staged, PluginGrants(staged.manifest.permissions, staged.manifest.hosts))
                gate.refresh()
                var now = 0L
                val accounts = coda.online.Accounts(gate) { now }
                suspend fun send() = accounts.sendSms("test", "00000000", "852")
                send()
                assertEquals(45, accounts.smsRetrySeconds("test"))
                now = 44_999
                assertEquals(1, accounts.smsRetrySeconds("test"))
                assertFailsWith<IllegalStateException> { send() }
                now++
                send()
                accounts.smsLogin("test", "00000000", "852", "000000")
                assertEquals("2", host.exportLogin("test", "fixture").getString("count"))
            }
        }
    }

    @Test fun loginErrorsExposeOnlyTheFailedStage() {
        assertTrue("安全组件" in loginProblem(PluginFailure("network", "安全组件未能加载 private")))
        assertFalse("private" in loginProblem(PluginFailure("network", "安全组件未能加载 private")))
        assertTrue(PluginFailure("rejected", "private", JSONObject().put("code", 429)).loginRateLimited())
        assertTrue(PluginFailure("network", "private", responseStatus = 429).loginRateLimited())
        assertFalse(PluginFailure("network", "private").loginRateLimited())
        assertTrue("交互登录页面" in loginProblem(PluginFailure("permission-denied", "private")))
    }

    @Test fun sdkPageLifetimeAndUploadCallbacksThroughRealWorker() {
        val code = """
          exports.activate = c => c.sources.register({id:'test',capabilities:{'auth@1':{
            async webLogin(){
              const page = await c.ui.openPage({url:'https://example.org/'});
              await page.load();
              await page.runScript('helper.js');
              const result = await page.evaluate('return key',{key:123});
              await page.show({title:'验证'});
              const cookies = await page.cookies();
              await page.hide();
              await Promise.all([page.close(),page.close()]);
              let closed;
              try {await page.load()} catch(e){closed=e.code}
              let report = [];
              await c.net.upload('https://example.org/upload',{file:'fixture',onProgress:(s,t)=>report.push([s,t])});
              return {result,cookies,closed,report}
            }
          }}})
        """
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val bridge = object : CodaBridge {
            override val deviceId = "test"
            override fun changed(source: String) {}
            override fun call(method:String,args:JSONArray,progress:(Long,Long)->Unit):Any? {
                if (method == "net.upload") {
                    check(args.getJSONObject(0).getString("file")=="fixture")
                    progress(20,30)
                    progress(30,30)
                    return JSONObject().put("status",200).put("headers",JSONObject()).put("body","")
                }
                require(method=="ui.page")
                val op = args.getString(0)
                if (op != "open") require(args.getString(1)=="page")
                if ("close" in events) throw PluginFailure("cancelled","页面已关闭")
                events.add(op)
                return when (op) {
                    "open" -> "page"
                    "evaluate" -> args.getJSONObject(3).getInt("key")
                    "cookies" -> JSONArray()
                    else -> null
                }
            }
        }
        PluginHost(folder,cipher).use { host ->
            val staged = host.stage(bundle(code=code))
            WorkerPool().use { pool ->
                lateinit var link: WorkerPool.Link
                val calls = CodaCalls(staged.manifest,bridge,{op,data -> link.send(op,data)},{ link.close() })
                link = pool.open { frame ->
                    if (frame.op in setOf("runtime_lost","timeout","script")) calls.close(frame.op)
                    else link.acknowledge(frame, calls.request(frame.op,frame.seq,frame.data).toByteArray())
                }
                calls.activate(CodaWire.load(staged.manifest,staged.directory,JSONObject().put("language","zh-CN")))
                val response = calls.invoke("test","auth@1","webLogin",JSONArray()) as JSONObject
                assertEquals(123,response.getInt("result"))
                assertEquals(0,response.getJSONArray("cookies").length())
                assertEquals("cancelled",response.getString("closed"))
                assertEquals("[[20,30],[30,30]]",response.getJSONArray("report").toString())
                assertEquals("open,load,script,evaluate,show,cookies,hide,close",events.joinToString(","))
                calls.close()
            }
        }
    }

    @Test fun credentialVerificationUsesEmptyPartitionAndPreservesSelection() {
        val js = """
          exports.activate = c => {
            let identity;
            c.sources.register({id:"test",capabilities:{"auth@1":{
              async createQr(){c.secrets.set("account","pending")},
              async restoreSession(fields){identity=fields.userid},
              async validate(fields){return fields.token==="invalid"?"invalid":"valid"},
              async getProfile(fields){
                if(c.secrets.get("account"))throw Error("used challenge or saved state");
                return {userId:fields.token==="wrong"?"other":identity,nickname:"Verified"}
              },
              async refreshSession(fields){return {credentials:{userid:identity,token:"updated"}}}
            }}})
          }
        """
        PluginHost(folder,cipher).use { host ->
            val item = host.stage(bundle(code=js))
            host.install(item, PluginGrants(item.manifest.permissions))
            host.saveLogin("test","first","A",null,"""{"userid":"first","token":"original"}""")
            host.invoke("test","auth@1","createQr")
            val before = host.list().single()
            for (token in listOf("wrong","invalid")) assertFails {
                host.importLogin("test","second","B",null,"""{"userid":"second","token":"$token"}""",before)
            }
            assertSame(before,host.list().single())
            host.importLogin("test","second","B",null,"""{"userid":"second","token":"candidate"}""",before)
            assertEquals("first",host.list().single().active("test"))
            assertEquals("original",host.exportLogin("test","first").getString("token"))
            assertEquals("updated",host.exportLogin("test","second").getString("token"))
            assertEquals("Verified",host.list().single().login("test","second")?.name)
            assertFails { host.importLogin("test","third","C",null,"""{"userid":"third","token":"ok"}""",before) }
            host.select("test",null)
            val guest = host.list().single()
            assertFails { host.importLogin("test","first","X",null,"""{"userid":"first","token":"new"}""",guest) }
            host.importLogin("test","third","C",null,"""{"userid":"third","token":"ok"}""",guest)
            assertNull(host.list().single().active("test"))
        }
    }
}

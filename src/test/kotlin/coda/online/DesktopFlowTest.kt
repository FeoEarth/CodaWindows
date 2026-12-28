// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.Diagnostics
import coda.PlaybackEvents
import coda.core.*
import coda.library.DesktopLibrary
import coda.lyrics.TranscriptStore
import coda.lyrics.LyricIdentity
import coda.lyrics.LyricProviders
import coda.lyrics.TrackLyrics
import coda.playback.*
import coda.plugins.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.Dns
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.util.prefs.Preferences
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.sin
import kotlin.test.*

/** Real QuickJS worker, signed-off network grant, resolver, proxy, FFmpeg, queue, lyrics,
 * library and download. Only the service, key, DNS and speaker are controlled test doubles. */
class DesktopFlowTest {
    private val bin = System.getenv("CODA_TEST_WINDOWS_HOME")?.let { Path.of(it,"bin") } ?: Path.of("/usr/bin")

    private fun pack(url: String, id: String = "testmusic", foreign: Boolean = false, maxCalls: Int = 1,
                     tied: Boolean = false): ByteArray {
        val stream = ByteArrayOutputStream()
        ZipOutputStream(stream).use { zip ->
            fun entry(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            entry("plugin.json", """{"id":"$id","coda":1,"name":"测试源","version":"1.0.0","main":"index.js",
              "permissions":["net"],"hosts":["media.example.org"],
              "sources":[{"id":"$id","name":"测试源","requires":["search@1","playback.audio@1","auth@1","lyrics@1","mutations@1","library@1","catalog@1"]}]}""")
            entry("index.js","""
              module.exports.activate = c => {
                let song = {id:'one',title:'水波',artists:[{name:'A',id:'s'}],durationMs:8000};
                let liked = false, calls = 0;
                c.sources.register({id:'$id',capabilities:{
                  'search@1':{searchSongs: async(q,n,off) => ({items:off ? [] :
                     ($tied ? [{...song,id:'wrong'},song] : [song]),hasMore:false})},
                  'catalog@1':{getSimilarSongs:async()=>[song]},
                  'auth@1':{restoreSession:async()=>{},smsLogin:async({code})=>({credentials:{userId:code,token:'fixture'},nickname:'A'}),
                            sendSmsCode:async()=>{},validate:async()=> 'valid'},
                  'lyrics@1':{getLyrics:async()=>({lrc:'[00:01.00]测试行\n[00:04.00]时间轴'})},
                  'playback.audio@1':{qualities:['standard'],foreignSongs:$foreign,getAudioSource:async (s,q)=>{
                      if (++calls>$maxCalls) throw new Error('duplicate lookup');
                      return {url:s.id === 'wrong' ? '$url/wrong' : '$url',quality:q,durationMs:8000};
                  }},
                  'mutations@1':{likeSong:async(s,on)=>{liked=on}},
                  'library@1':{getLikedSongs:async()=>liked?[song]:[]}
                }})
              }
            """.trimIndent())
        }
        return stream.toByteArray()
    }
    private fun wave(seconds: Int = 8): ByteArray {
        val frames = 48000 * seconds
        val raw = ByteBuffer.allocate(frames * 2 + 44).order(ByteOrder.LITTLE_ENDIAN)
        raw.put("RIFF".toByteArray()).putInt(raw.capacity()-8).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(frames*2)
        repeat(frames) { raw.putShort((8000*sin(it * .037)).toInt().toShort()) }
        return raw.array()
    }
    private class Speaker(private val drain: () -> Boolean = { true }) : Output {
        override val capacity = 1920
        private var held = 0
        private var running = false
        override fun pending(): Int {
            if (running && drain()) held = (held - 120).coerceAtLeast(0)
            return held
        }
        override fun write(pcm: FloatArray, frames: Int) { held += frames; check(held <= capacity) }
        override fun play(run: Boolean) { running = run }
        override fun close() { running = false }
    }

    private val dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            require(hostname == "media.example.org")
            return listOf(InetAddress.getByName("127.0.0.1"))
        }
    }

    @Test fun unusableFirstResponseTriesAnAuthorizedAlternativeBeforeRepeatingIt() = recover(automatic = true)

    @Test fun lxPreviewDoesNotSkipTheSlotWhenALowerTierHasTheWholeSong(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-lx-preview").toFile()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1",0),4)
        val base = "http://media.example.org:${origin.address.port}"
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val full = wave()
        val short = wave(2)
        origin.createContext("/") { exchange -> exchange.use {
            val path = it.requestURI.path
            requests += path
            val bytes = if (path == "/128k") full else short
            it.sendResponseHeaders(200,bytes.size.toLong())
            it.responseBody.write(bytes)
        } }
        origin.start()
        try {
            withTimeout(20_000) {
                PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                    LxRegistry(dir.resolve("lx"),reviewAddress = { if (it.origin == base) AddressChoice.Allow else AddressChoice.Deny }) {
                        LxChoice(emptySet(),false,automatic = true,httpMode = HttpMode.Ask)
                    }.use { lx ->
                        lx.install("""
                            lx.send('inited',{sources:{qs:{type:'music',actions:['musicUrl'],qualitys:['128k','320k']}}})
                            lx.on('request',async ({info}) => '$base/' + info.type)
                        """.trimIndent())
                        val gate = Gateway(host,lx)
                        gate.refresh()
                        val song = Song("qishui","7234567890123456789","水波","A",durationMs = 8000)
                        MediaCache(dir.resolve("cache"),dns,System::currentTimeMillis,{ 128 }).use { cache ->
                            Streams(gate,cache) { "exhigh" }.use { streams ->
                                DesktopPlayer(dir,bin.toFile(),streams) { Speaker() }.use { player ->
                                    player.play(listOf(song,song.copy(id = "2")))
                                    val state = player.state.first { it.error != null || it.positionMs > 0 }
                                    assertNull(state.error)
                                    assertEquals(song,state.song)
                                    assertEquals(lx.list().single().id,state.resolvedProvider)
                                    assertEquals(listOf("/320k","/128k"),requests.toList())
                                }
                            }
                        }
                    }
                }
            }
        } finally { origin.stop(0); dir.deleteRecursively() }
    }
    @Test fun recoveryRenewsTheOriginalWhenTheAlternativeIsManualOnly() = recover(automatic = false)

    @Test fun twoBrokenResponsesStillReachTheNextAuthorizedRecording() = recover(automatic = true, secondBroken = true)

    @Test fun expiredAudioDuringNaturalHandoffFindsTheSameRecordingOnAnotherPlatform() =
        recover(automatic = true, handoff = true)

    private fun recover(automatic: Boolean, secondBroken: Boolean = false, handoff: Boolean = false): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-recovery").toFile()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1",0), 4)
        val base = "http://media.example.org:${origin.address.port}"
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val audio = wave()
        val release = java.util.concurrent.CountDownLatch(if (handoff) 1 else 0)
        origin.createContext("/") { exchange -> exchange.use {
            val path = it.requestURI.path
            requests += path
            if (path == "/testmusic") check(release.await(12,java.util.concurrent.TimeUnit.SECONDS))
            val bytes = if (path == "/backup" || !automatic && requests.size > 1) audio else "<html>expired</html>".toByteArray()
            it.sendResponseHeaders(200,bytes.size.toLong())
            it.responseBody.write(bytes)
        } }
        origin.start()
        try {
            withTimeout(25_000) {
                PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                    val providers = if (secondBroken) listOf("testmusic","middle","backup") else listOf("testmusic","backup")
                    for (id in providers) {
                        val bytes = pack("$base/$id",id,foreign = !handoff && id == "backup",maxCalls = 2)
                        val bundle = host.packages.inspect(bytes.inputStream(),"$id.codaplug") as PluginImport.Bundle
                        val grant = AddressGrant(base,true,cleartext = true,audio = true)
                        val denied = PluginGrants().deniedFeatures - "probe" - if (handoff) setOf("prefetch") else emptySet()
                        host.install(bundle.staged,PluginGrants(setOf("net"),setOf("media.example.org"),mapOf(base to grant),
                            deniedFeatures = if (automatic) denied - "automatic" else denied))
                    }
                    val gate = Gateway(host,LxRegistry(dir.resolve("lx")))
                    gate.refresh()
                    val song = MusicCatalog(gate).search("testmusic","水").songs.single()
                    MediaCache(dir.resolve("cache"),dns,System::currentTimeMillis,{ 128 }).use { cache ->
                        Streams(gate,cache) { "standard" }.use { streams ->
                            DesktopPlayer(dir,bin.toFile(),streams) { Speaker { !handoff || requests.isNotEmpty() } }.use { player ->
                                if (handoff) {
                                    // Stop the output clock until the real proxy sees the next request.
                                    // Only deliver the unusable response after the previous audio drains.
                                    val file = dir.resolve("first.wav").apply { writeBytes(wave(1)) }
                                    val first = Song("local","first","first",durationMs = 1000,path = file.absolutePath)
                                    streams.offline = { it.path }
                                    assertTrue(streams.canPreload(song,Selection()))
                                    player.play(listOf(first,song))
                                    val next = player.state.first { it.error != null || it.song == song }
                                    assertNull(next.error)
                                    assertTrue(next.loading)
                                    assertEquals(listOf("/testmusic"),requests.toList())
                                    release.countDown()
                                } else player.play(listOf(song))
                                val state = player.state.first { it.error != null || it.positionMs > 0 }
                                assertNull(state.error,requests.toString())
                                val provider = if (automatic) "backup" else "testmusic"
                                assertEquals(provider,state.resolvedProvider)
                                val paths = if (secondBroken) providers.map { "/$it" } else listOf("/testmusic","/$provider")
                                assertEquals(paths,requests.toList())
                            }
                        }
                    }
                }
            }
        } finally { release.countDown(); origin.stop(0); dir.deleteRecursively() }
    }

    @Test fun aDownloadNeverAuthorizesAnOnlinePreloadOnMeteredNetworks(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                val gate = Gateway(host, LxRegistry(dir.resolve("lx")))
                MediaCache(dir.resolve("cache"), dns, System::currentTimeMillis, { 128 }).use { cache ->
                    Streams(gate, cache) { "standard" }.use { streams ->
                        streams.metered = true
                        val song = Song("platform", "1", "downloaded")
                        streams.offline = { "offline.wav" }
                        assertTrue(streams.canPreload(song, Selection()))
                        assertEquals("local", streams.preload(song, Selection()).provider)
                        val manual = Selection("high", "platform")
                        assertFalse(streams.canPreload(song, manual))
                        assertFailsWith<IllegalArgumentException> { streams.preload(song, manual) }
                        streams.offline = { null }
                        assertFailsWith<IllegalArgumentException> { streams.preload(song, Selection()) }
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun timedOutLyricProviderLeavesARetryableStateAndDoesNotCancelLaterRequests(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-lyric-timeout").toFile()
        val prefs = Preferences.userRoot().node("coda-lyrics-test-" + java.util.UUID.randomUUID())
        val item = QueueItem(Song("testmusic","1","测试",durationMs = 8000,installation = "test"))
        val resolver = Resolver { _,_,_ -> error("paused") }
        val legacy = listOf(item.song.key,item.song.title,"","",8000,"").joinToString("\u0000")
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(legacy.toByteArray())
        prefs.putLong("offset-" + java.util.HexFormat.of().formatHex(bytes).take(32), 400L)
        try {
            withTimeout(10_000) {
                PluginHost(dir.resolve("plugins"), PluginCipher(ByteArray(32))).use { host ->
                    val gate = Gateway(host, LxRegistry(dir.resolve("lx")))
                    val fixture = Source("testmusic","测试","owner",setOf("getLyrics"),installation = "test")
                    val fail = java.util.concurrent.atomic.AtomicBoolean(true)
                    val providers = object : LyricProviders by gate {
                        override val lyricSources = kotlinx.coroutines.flow.flowOf(listOf(fixture))
                        override fun snapshot(id: String) = Triple("test", 1L, "")
                        override fun source(id: String) = fixture
                        override suspend fun fetchLyrics(song: Song, expected: LyricIdentity): TrackLyrics {
                            if (fail.get()) withTimeout(10) { awaitCancellation() }
                            return TrackLyrics("[00:01.00]第一行\n[00:04.00]第二行","","","")
                        }
                    }
                    DesktopLibrary(dir.resolve("library").toPath(),bin,resolver).use { library ->
                        DesktopPlayer(dir,bin.toFile(),resolver).use { player ->
                            val store = TranscriptStore(player,providers,MusicCatalog(gate),prefs,library,dir.resolve("lyrics"))
                            val job = launch(Dispatchers.IO) { store.run() }
                            try {
                                player.restore(Playback(listOf(item),item.id))
                                val failed = withTimeoutOrNull(3000) {
                                    store.state.first { it.songKey == item.song.key && !it.loading }
                                }
                                assertNotNull(failed, "the provider timeout left the view loading")
                                assertNotNull(failed.error)
                                assertEquals(400L,failed.offsetMs)
                                val before = assertNotNull(store.target.value)
                                fail.set(false)
                                store.reload()
                                val retry = store.state.first { !it.loading && it.lines.isNotEmpty() }
                                assertNull(retry.error)
                                assertEquals("第二行",retry.lines.last().text)
                                store.offset(before,2000)
                                assertEquals(400L,store.state.value.offsetMs)
                                store.offset(assertNotNull(store.target.value),0)
                                assertEquals(0L,store.state.value.offsetMs)
                                fail.set(true)
                                store.prefer(assertNotNull(store.target.value),fixture.id)
                                val timedOut = store.state.first { !it.loading && it.error != null }
                                assertEquals("获取歌词超时",timedOut.error)
                                assertEquals(0L,timedOut.offsetMs)
                                assertTrue(job.isActive)
                            } finally { job.cancelAndJoin() }
                        }
                    }
                }
            }
        } finally {
            prefs.removeNode()
            dir.deleteRecursively()
        }
    }

    @Test fun pluginToOfflineRestart(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("Coda 播放").toFile()
        val prefs = Preferences.userRoot().node("coda-test/" + dir.name)
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1",0), 4)
        val base = "http://media.example.org:${origin.address.port}"
        val bytes = wave()
        origin.createContext("/song") { exchange -> exchange.use {
            it.responseHeaders.add("Content-Type","text/plain")
            it.sendResponseHeaders(200,bytes.size.toLong())
            it.responseBody.write(bytes)
        } }
        origin.start()
        val lib = dir.resolve("collection").toPath()
        val installed = "testmusic"
        try {
            withTimeout(30_000) {
                PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                    val bundle = host.packages.inspect(pack("$base/song").inputStream(),"music.codaplug") as PluginImport.Bundle
                    val grant = AddressGrant(base,true,cleartext = true,audio = true)
                    host.install(bundle.staged,PluginGrants(setOf("net"),setOf("media.example.org"),mapOf(base to grant),
                        deniedFeatures = PluginGrants().deniedFeatures - "probe"))
                    val gate = Gateway(host,LxRegistry(dir.resolve("lx")))
                    gate.refresh()
                    val catalog = MusicCatalog(gate)
                    val account = Accounts(gate)
                    val guest = catalog.search(installed,"水").songs.single()
                    assertEquals("",guest.accountId)
                    account.sendSms(installed,"15000000000","86")
                    account.smsLogin(installed,"15000000000","86","123456")
                    val song = catalog.search(installed,"水").songs.single()
                    assertEquals("123456",song.accountId)
                    assertEquals(song,catalog.related(song).songs.single())
                    catalog.mutate(installed,"likeSong",songs = listOf(song))
                    assertEquals(song,catalog.browse(installed,"getLikedSongs").songs.single())
                    MediaCache(dir.resolve("cache"),dns,System::currentTimeMillis,{ 128 }).use { cache ->
                        Streams(gate,cache) { "standard" }.use { streams ->
                            DesktopLibrary(lib,bin,streams.downloads).use { library ->
                                streams.offline = library::offline
                                gate.invalidated = streams::invalidate
                                DesktopPlayer(dir,bin.toFile(),streams) { Speaker() }.use { player ->
                                    val lyrics = TranscriptStore(player,gate,catalog,prefs,library,dir.resolve("lyrics"))
                                    val reporter = PlaybackEvents(gate,library,Diagnostics(dir))
                                    val tracking = launch(Dispatchers.IO) { reporter.observe(player) }
                                    val transcript = launch(Dispatchers.IO) { lyrics.run() }
                                    try {
                                        // The plugin above rejects a duplicate SDK resolution. Merely opening
                                        // the picker, playback and downloading must reuse the one explicit query.
                                        val declared = streams.inventory(song).single()
                                        assertNull(declared.verified)
                                        assertNull(streams.inventory(song).single().verified)
                                        assertEquals(listOf(declared.selection),streams.downloadTiers(song).map { it.selection })
                                        val checked = streams.query(song,declared)
                                        assertTrue(checked.selection.pin.isNotBlank())
                                        assertTrue(assertNotNull(checked.verified).format.startsWith("PCM"))
                                        // First decoded PCM can precede the end of the progressive spool.
                                        val verifiedLease = streams.resolve(song,checked.selection,false)
                                        withTimeout(5000) { while (!cache.complete(verifiedLease.url)) delay(10) }
                                        val fresh = streams.inventory(song)
                                        assertEquals(checked,fresh.single { it.group == QualityGroup.Original })
                                        assertTrue(fresh.any { it.cached && it.verified != null })
                                        assertEquals(checked.selection.pin,verifiedLease.pin)
                                        streams.disconnected = true
                                        assertTrue(streams.availableOffline(song, Selection()))
                                        assertFalse(streams.canPreload(song, Selection()))
                                        assertEquals(verifiedLease.url,streams.resolve(song,Selection(),false).url)
                                        val absent = song.copy(id = "missing-offline")
                                        assertFalse(streams.availableOffline(absent, Selection()))
                                        val miss = assertFailsWith<IllegalStateException> { streams.resolve(absent,Selection(),false) }
                                        assertContains(miss.message.orEmpty(),"离线")
                                        assertFalse(streams.availableOffline(song.copy(accountId = "changed"), Selection()))
                                        streams.disconnected = false
                                        player.play(listOf(song,song))
                                        val first = player.state.first { it.playing && !it.loading && it.positionMs > 0 || it.error != null }
                                        assertNull(first.error)
                                        assertEquals(installed,first.resolvedProvider)
                                        player.pause()
                                        player.state.first { !it.playing }
                                        player.seek(4000)
                                        player.state.first { it.positionMs == 4000L }
                                        assertEquals("时间轴",lyrics.state.first { !it.loading && it.songKey == song.key }.lines.last().text)
                                        val automatic = assertNotNull(lyrics.target.value)
                                        lyrics.offset(automatic,800)
                                        player.switchFor(requireNotNull(first.currentId), checked.selection)
                                        player.state.first { !it.switching && it.selection == checked.selection }
                                        val manual = assertNotNull(lyrics.target.first { it?.selection == checked.selection })
                                        assertEquals(800L,lyrics.state.first { !it.loading && it.songKey == song.key }.offsetMs)
                                        lyrics.offset(manual,600)
                                        player.resume()
                                        player.state.first { it.positionMs > 4000 }
                                        player.next()
                                        val later = player.state.first { it.currentId != first.currentId && it.playing && !it.loading }
                                        assertEquals(song,later.song)
                                        assertEquals(first.queue.last().id,later.currentId)
                                        player.pause()
                                        lyrics.target.first { it?.item?.id == later.currentId }
                                        assertEquals(600L,lyrics.state.first { !it.loading && it.songKey == song.key }.offsetMs)
                                        library.state.first { it.history.isNotEmpty() }
                                        library.favorite(song,true)
                                        library.add(library.createPlaylist("听过"),listOf(song))
                                        library.download(song)
                                        val job = library.state.first { s -> s.downloads.any { it.status in setOf(DownloadStatus.COMPLETE,DownloadStatus.FAILED) } }.downloads.single()
                                        assertEquals(DownloadStatus.COMPLETE,job.status,job.error)
                                        val lease = streams.resolve(song,Selection("standard",installed),false)
                                        account.select(installed,null)
                                        assertFalse(cache.valid(lease.url))
                                        assertFails { streams.resolve(song,checked.selection,false) }
                                        assertFails { catalog.mutate(installed,"likeSong",songs = listOf(song)) }
                                        host.enable(installed,false)
                                        gate.changed(listOf(installed))
                                        assertTrue(gate.state.value.sources.isEmpty())
                                        val offline = streams.resolve(song,Selection(),false)
                                        assertEquals("local",offline.provider)
                                        assertContentEquals(bytes,java.io.File(offline.url).readBytes())
                                    } finally { transcript.cancelAndJoin(); tracking.cancelAndJoin() }
                                }
                            }
                        }
                    }
                }
                DesktopLibrary(lib,bin,Resolver { _,_,_ -> error("offline") }).use { restored ->
                    val saved = restored.state.value
                    assertEquals(saved.playlists.single().songs.single().key,saved.favorites.single().key)
                    assertNotNull(restored.offline(saved.history.single()))
                }
            }
        } finally {
            prefs.removeNode()
            origin.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test fun reviewedAudioRequiresDecodedDurationAndOnlySwitchesThePlayingQueueItem(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-review").toFile()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1",0),4)
        val base = "http://media.example.org:${origin.address.port}"
        val full = wave()
        val short = wave(2)
        origin.createContext("/") { exchange -> exchange.use {
            val bytes = if (it.requestURI.path.endsWith("/wrong")) short else full
            it.sendResponseHeaders(200,bytes.size.toLong())
            it.responseBody.write(bytes)
        } }
        origin.start()
        try {
            withTimeout(30_000) {
                PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                    for (id in listOf("testmusic","backup")) {
                        val bytes = pack("$base/$id",id,maxCalls = 2,tied = id == "backup")
                        val bundle = host.packages.inspect(bytes.inputStream(),"$id.codaplug") as PluginImport.Bundle
                        val grant = AddressGrant(base,true,cleartext = true,audio = true)
                        host.install(bundle.staged,PluginGrants(setOf("net"),setOf("media.example.org"),mapOf(base to grant),
                            deniedFeatures = PluginGrants().deniedFeatures - "probe"))
                    }
                    val gate = Gateway(host,LxRegistry(dir.resolve("lx")))
                    gate.refresh()
                    val song = MusicCatalog(gate).search("testmusic","水").songs.single()
                    MediaCache(dir.resolve("cache"),dns,System::currentTimeMillis,{ 128 }).use { cache ->
                        Streams(gate,cache) { "standard" }.use { streams ->
                            DesktopPlayer(dir,bin.toFile(),streams) { Speaker() }.use { player ->
                                val target = streams.inventory(song).single { it.group == QualityGroup.Platform }
                                val hits = assertFailsWith<RecordingUnavailable> { streams.query(song,target) }.alternatives
                                assertEquals(listOf("wrong","one"),hits.map { it.id })
                                val inspect = streams.inspect
                                streams.inspect = { stream ->
                                    inspect(stream).also { withTimeout(5000) { while (!cache.complete(stream.url)) delay(10) } }
                                }
                                val failure = assertFailsWith<IllegalArgumentException> { streams.query(song,target,hits.first()) }
                                assertEquals("音频时长不符",failure.message)
                                assertFalse(streams.inventory(song).any { it.cached })
                                val selected = streams.query(song,target,hits.last())
                                assertEquals(8000L,selected.verified?.durationMs)
                                assertFalse(streams.inventory(song).any { it.cached })
                                val reopened = streams.inventory(song,selected.selection)
                                assertEquals(selected,reopened.single { it.group == QualityGroup.Platform })
                                assertEquals(selected.selection,reopened.single { it.cached }.selection)
                                player.play(listOf(song,song))
                                val first = player.state.first { it.positionMs > 1500 || it.error != null }
                                assertNull(first.error)
                                assertEquals("testmusic",first.resolvedProvider)
                                player.switchFor(requireNotNull(first.currentId),selected.selection)
                                val switched = player.state.first { it.selection == selected.selection && !it.switching || it.error != null }
                                assertNull(switched.error)
                                assertEquals(first.queue,switched.queue)
                                assertEquals(first.currentId,switched.currentId)
                                assertTrue(switched.playing && switched.positionMs >= first.positionMs)
                                assertEquals("backup",switched.resolvedProvider)
                                player.state.first { it.positionMs > switched.positionMs }
                                player.seek(7300)
                                val next = player.state.first { it.currentId != first.currentId && it.positionMs > 0 || it.error != null }
                                assertNull(next.error)
                                assertEquals(first.queue.last().id,next.currentId)
                                assertEquals("testmusic",next.resolvedProvider)
                                assertFalse(streams.inventory(song,next.selection).any { it.selection.pin == selected.selection.pin })
                            }
                        }
                    }
                }
            }
        } finally { origin.stop(0); dir.deleteRecursively() }
    }

    @Test fun qualityQueryInvalidatedDuringProbeFailsSafelyWithoutCrashing(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-query-race").toFile()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1",0), 4)
        val base = "http://media.example.org:${origin.address.port}"
        val bytes = wave()
        origin.createContext("/song") { exchange -> exchange.use {
            it.sendResponseHeaders(200, bytes.size.toLong())
            it.responseBody.write(bytes)
        } }
        origin.start()
        try {
            withTimeout(20_000) {
                PluginHost(dir.resolve("plugins"), PluginCipher(ByteArray(32))).use { host ->
                    val bundle = host.packages.inspect(pack("$base/song").inputStream(), "music.codaplug") as PluginImport.Bundle
                    val grant = AddressGrant(base, true, cleartext = true, audio = true)
                    host.install(bundle.staged, PluginGrants(setOf("net"), setOf("media.example.org"), mapOf(base to grant),
                        deniedFeatures = PluginGrants().deniedFeatures - "probe"))
                    val gate = Gateway(host, LxRegistry(dir.resolve("lx")))
                    gate.refresh()
                    val song = MusicCatalog(gate).search("testmusic", "水").songs.single()
                    MediaCache(dir.resolve("cache"), dns, System::currentTimeMillis, { 128 }).use { cache ->
                        Streams(gate, cache) { "standard" }.use { streams ->
                            streams.inspect = {
                                withContext(Dispatchers.IO) { java.net.URI(it.url).toURL().openStream().use { s -> s.readAllBytes() } }
                                QualityFacts("standard", "PCM", 8000L)
                            }
                            val row = streams.inventory(song).single()
                            val stream = streams.query(song, row)
                            assertEquals(bytes.size.toLong(), stream.verified?.sizeBytes)
                            assertTrue(requireNotNull(stream.verified?.verificationMs) >= 0)
                            val lease = streams.resolve(song, stream.selection, false)
                            withTimeout(5000) { while (!cache.complete(lease.url)) delay(10) }
                            val cachedRow = streams.inventory(song).single { it.cached }
                            streams.inspect = { _ ->
                                streams.invalidate("testmusic")
                                QualityFacts("standard", "PCM", 8000L)
                            }
                            val failure = assertFailsWith<IllegalStateException> { streams.query(song, cachedRow) }
                            assertTrue(failure.message.orEmpty().contains("失效"))
                            assertTrue(stream.selection.pin.isNotBlank())
                        }
                    }
                }
            }
        } finally {
            origin.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test fun aBatchConflictDoesNotAuthorizeEitherVersionOrLoseAnUnrelatedPlugin(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-import").toFile()
        try {
            PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                val gate = Gateway(host,LxRegistry(dir.resolve("lx")))
                val approved = mutableListOf<String>()
                val manage = Management(gate) { manifest, _, _ ->
                    approved += manifest.id
                    PluginGrants(setOf("net"),setOf("media.example.org"))
                }
                val inputs = listOf("repeated", "usable", "repeated").mapIndexed { i, id ->
                    dir.resolve("plugin$i.codaplugin").apply {
                        writeBytes(pack("https://media.example.org/$i", id))
                    }.absolutePath
                }
                manage.installBatch(inputs)
                assertEquals(listOf("usable"), approved)
                assertEquals(listOf("usable"), host.list().map { it.id })
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun installedBatchChangesOnlySelectedGrantsAndRejectsAStaleReview() = runBlocking<Unit> {
        val dir = kotlin.io.path.createTempDirectory("coda-permissions").toFile()
        val ids = listOf("alpha", "bravo")
        pluginInteractions.start()
        try {
            PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                for (id in ids) {
                    val bytes = pack("https://media.example.org/$id",id)
                    val bundle = host.packages.inspect(bytes.inputStream(), "$id.codaplugin") as PluginImport.Bundle
                    host.install(bundle.staged,PluginGrants(),enabled = false)
                }
                LxRegistry(dir.resolve("lx")).use { lx ->
                    val manager = Management(Gateway(host,lx))
                    suspend fun next() = withTimeout(5000) { pluginInteractions.current.first { it is PackageReview } as PackageReview }
                    val edit = async(Dispatchers.IO) { manager.permissionsBatch(ids) }
                    val request = next()
                    val drafts = request.pages.map { coda.ui.ReviewDraft(it) }
                    drafts.first().allowRequested()
                    drafts.last().selected = false
                    request.accept(coda.ui.reviewedChoices(drafts) { fail() })
                    assertEquals(1,edit.await())
                    val changed = host.list().associateBy { it.id }
                    assertTrue(changed.values.none { it.enabled })
                    assertTrue("net" in changed.getValue("alpha").grants.permissions)
                    assertTrue(changed.getValue("bravo").grants.permissions.isEmpty())
                    val stale = async(Dispatchers.IO) { runCatching { manager.permissionsBatch(ids) }.exceptionOrNull() }
                    val second = next()
                    host.grants("alpha",PluginGrants())
                    second.accept(second.pages.associate { it.manifest.id to PackageDecision(PluginGrants(setOf("net")),true) })
                    assertIs<IllegalStateException>(stale.await())
                    assertTrue(host.list().all { it.grants.permissions.isEmpty() && !it.enabled })
                }
            }
        } finally { pluginInteractions.stop(); dir.deleteRecursively() }
    }

    @Test fun schedulingLearnsFromAudioNotUrlsAndAlwaysHonorsExplicitOrder(): Unit = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("coda-routing").toFile()
        try {
            PluginHost(dir.resolve("plugins"),PluginCipher(ByteArray(32))).use { host ->
                for (id in listOf("alpha", "bravo")) {
                    val bytes = pack("https://media.example.org/$id", id, foreign = true, maxCalls = 6)
                    val bundle = host.packages.inspect(bytes.inputStream(), "$id.codaplugin") as PluginImport.Bundle
                    host.install(bundle.staged, PluginGrants(setOf("net"), setOf("media.example.org"),
                        deniedFeatures = PluginGrants().deniedFeatures - "probe" - "automatic"))
                }
                LxRegistry(dir.resolve("lx")).use { lx ->
                    val gate = Gateway(host,lx)
                    gate.refresh()
                    val (first, second) = gate.state.value.sources.map { it.id }
                    MediaCache(dir.resolve("cache")).use { cache ->
                        Streams(gate,cache) { "standard" }.use { streams ->
                            streams.mode = { "custom" }
                            streams.inspect = { QualityFacts("standard", "MP3", 8000) }
                            suspend fun audio(id: String) = streams.resolve(
                                Song("catalog", id, "水波", "A", durationMs = 8000), Selection(), false)
                            streams.sourceOrder = { listOf(second) }
                            val response = audio("a")
                            assertEquals(second, response.provider)
                            streams.sourceOrder = { emptyList() }
                            assertEquals(first, audio("b").provider)
                            assertNotNull(response.onFirstPcm).invoke()
                            assertEquals(second, audio("c").provider)
                            streams.sourceOrder = { listOf(first) }
                            assertEquals(first, audio("d").provider)
                            streams.invalidate(second)
                            streams.sourceOrder = { emptyList() }
                            assertEquals(first, audio("e").provider)
                        }
                    }
                }
            }
        } finally { dir.deleteRecursively() }
    }
}

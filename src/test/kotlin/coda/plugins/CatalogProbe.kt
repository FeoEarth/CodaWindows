// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.library.LoginTransfer
import coda.online.Gateway
import coda.online.LxRegistry
import coda.online.MusicCatalog
import coda.online.playlistReader
import coda.online.exploreShelves
import coda.online.recommendedPreview
import coda.online.entry
import coda.online.rows
import coda.online.song
import coda.online.lxMusicInfo
import coda.core.Category
import coda.core.Page
import coda.core.Song
import coda.core.Source
import coda.lyrics.recording
import coda.online.playbackRecording
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.nio.file.Files

/**
 * Opt-in offline compatibility check. Supply an unmodified index and matching archives at
 * plugins/<id>.codaplugin. No authentication, saved app data, browser, or live HTTP is used.
 */
object CatalogProbe {
    @JvmStatic fun main(args: Array<String>) {
        require(args.isNotEmpty())
        if (args.size == 3 && args.first() == "--upgrade") return upgrade(File(args[1]),File(args[2]))
        val failures = mutableListOf<String>()
        for (arg in args) {
            val input = File(arg)
            val data = Files.createTempDirectory("插件验证").toFile()
            try {
                val cipher = PluginCipher(ByteArray(32))
                val entries = PluginIndex.parse("local:index.json", pluginDocument(input.readText())).entries
                val archives = entries.associate { it.url to File(input.parentFile, "plugins/${it.id}.codaplugin") }
                val packages = PluginPackages(data, cipher = cipher) { address, _ -> archives.getValue(address).inputStream() }
                val index = (packages.inspect(input.inputStream(),input.name) as PluginImport.Subscription).index
                packages.subscribe(index)
                PluginHost(data,cipher).use { host ->
                    for (entry in packages.indexes().single().entries) try {
                        requireNotNull(entry.sha256)
                        val staged = packages.stage(entry)
                        host.install(staged, PluginGrants(staged.manifest.permissions.intersect(setOf("storage", "secrets"))))
                        val source = staged.manifest.sources.first().id
                        val reg = host.registration(source)
                        val methods = reg.keySet().size
                        val search = host.supports(source, "search@1", "searchSongs")
                        val record = host.list().single { it.id == entry.id }
                        if (entry.id == "netease" && entry.sha256 == "5d1d3adb2084dfe86462c0d597fea4f27029e40b9d09180f5efc3ed43d8414ff")
                            neteaseLibrary(host, record)
                        val service = record.manifest.services.singleOrNull { it.protocol == "sodam@1" }
                        val checked = if (service != null && search) {
                            signer(host,record,service)
                            if (source == "qishui" && record.manifest.version == "1.1.1") qishuiSearch(host,record,service)
                            "sodam"
                        } else ""
                        println("${entry.id} ${entry.version}: $methods registered, search=$search $checked")
                    } catch (failure: Throwable) {
                        failures += entry.id
                        println("failed ${entry.id}: " + failure.javaClass.simpleName + " " + (failure as? PluginFailure)?.code)
                        failure.stackTrace.take(6).forEach { println("  $it") }
                    }
                    LxRegistry(data.resolve("lx")).use { lx ->
                        val gateway = Gateway(host,lx)
                        val catalog = MusicCatalog(gateway)
                        runBlocking {
                            gateway.refresh()
                            for (record in host.list()) for (decl in record.manifest.sources) {
                                val id = decl.id
                                if (!host.supports(id,"explore@1","getSectionItems")) continue
                                val expected = host.registration(id).exploreShelves()
                                if (expected.isEmpty()) continue
                                val source = gateway.source(id)
                                check(source.canBrowseShelves && source.shelves == expected)
                                val dynamic = host.supports(id,"explore@1","getShelves")
                                check(dynamic == ("getShelves" in source.members))
                                if (!dynamic) {
                                    val page = catalog.browse(id,"getShelves")
                                    check(page.entries.map { it.id } == expected.map { it.id })
                                    check(page.entries.all { it.installation == record.installation && it.sourceId == id })
                                }
                                println("$id shelves=${expected.size} dynamic=$dynamic")
                                if (id == "qishui" && record.manifest.version == "1.1.1")
                                    qishuiDiscovery(host,record,source)
                            }
                        }
                    }
                }
            } finally { data.deleteRecursively() }
        }
        check(failures.isEmpty()) { failures.joinToString() }
    }

    /** Pair of single-entry upstream catalog snapshots, in ascending version order. */
    private fun upgrade(old: File, next: File) {
        val data = Files.createTempDirectory("同步验证").toFile()
        val cipher = PluginCipher(ByteArray(32))
        val primary = File(data,"primary")
        val replica = File(data,"replica")
        try {
            val packages = PluginPackages(primary, cipher = cipher) { address, _ ->
                val input = listOf(old,next).single { file ->
                    PluginIndex.parse("local:index",pluginDocument(file.readText())).entries.single().url == address
                }
                val entry = PluginIndex.parse("local:index",pluginDocument(input.readText())).entries.single()
                File(input.parentFile,"plugins/${entry.id}.codaplugin").inputStream()
            }
            fun catalog(input: File): PluginIndexEntry {
                val index = (packages.inspect(input.inputStream(),input.name) as PluginImport.Subscription).index
                packages.subscribe(index)
                return index.entries.single().also { requireNotNull(it.sha256) }
            }
            val first = catalog(old)
            val second = catalog(next)
            val id = first.id
            check(id == second.id && isNewerPluginVersion(second.version,first.version))
            fun verify(host:PluginHost, version:String) {
                val entry = host.list().single()
                check(entry.enabled && entry.manifest.version == version)
                val source = entry.manifest.sources.single().id
                check(host.supports(source,"search@1","searchSongs"))
                val result = host.invoke(source,"search@1","searchSongs",JSONArray().put("").put(5).put(0)) as JSONObject
                check(result.getJSONArray("items").length()==0)
            }
            PluginHost(primary,cipher).use { host ->
                host.install(packages.stage(first),PluginGrants(),enabled=false)
                check(!host.list().single().enabled)
                host.enable(id,true)
                verify(host,first.version)
                host.install(packages.stage(second),PluginGrants())
                verify(host,second.version)
                host.enable(id,false)
                val source = host.list().single().manifest.sources.single().id
                check(runCatching { host.registration(source) }.isFailure)
            }
            PluginHost(primary,cipher).use { host ->
                check(!host.list().single().enabled)
                check(host.packages.indexes().size == 2)
                host.enable(id,true)
                host.restart(id)
                verify(host,second.version)
                val record = host.list().single()
                val envelope = host.packageEnvelope(record.id, record.digest)
                val value = host.syncPackages().getValue(id)
                PluginHost(replica,cipher).use { other ->
                    val incoming = other.preparePackage(id,value,envelope)
                    check(other.list().isEmpty())
                    other.applyPackage(incoming,PluginGrants(),enabled=true)
                    verify(other,second.version)
                    check(record.digest==other.list().single().digest)
                }
                host.rollback(id)
                verify(host,first.version)
                host.remove(id)
            }
            PluginHost(replica,cipher).use { host ->
                verify(host,second.version)
                host.remove(id)
            }
            for (dir in listOf(primary,replica)) PluginHost(dir,cipher).use { check(it.list().isEmpty()) }
            println("$id ${first.version} -> ${second.version} · lifecycle, empty search, sync, rollback and removal passed")
        } finally { data.deleteRecursively() }
    }

    // Unmodified NetEase 1.1.0, local session and HTTP fixtures only. The
    // original plugin can request a refresh during restoreSession. This
    // interceptor never proceeds, even for an unexpected destination.
    private fun neteaseLibrary(host: PluginHost, original: PluginRecord) {
        val document = LoginTransfer.decode(
            """{"format":"coda-login","version":1,"accounts":[{"provider":"netease","userID":"42","id":"netease:42",
                "nickname":"测试听众","credentials":{"MUSIC_U":"offline-fixture","__csrf":"fixture","userid":"42"}}]}""",
        )
        val user = document.accounts.single()
        val params = JSONArray().put(document.credentials(user))
        val track = """{"id":17,"name":"海岸","dt":123000,"ar":[{"name":"歌手"}],"al":{"name":"专辑"}}"""
        val other = """{"id":23,"name":"夜航","dt":153000,"ar":[{"name":"歌手"}]}"""
        val playlist = """{"id":9,"specialType":5,"name":"喜欢","creator":{"userId":42},"trackCount":2}"""
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.url.isHttps && request.url.host == "interface.music.163.com")
            val json = when (request.url.encodedPath) {
                "/eapi/login/token/refresh" -> """{"code":200}"""
                "/eapi/nuser/account/get" -> """{"code":200,"profile":{"userId":42,"nickname":"测试听众"}}"""
                "/eapi/user/playlist" -> """{"code":200,"playlist":[$playlist]}"""
                "/eapi/song/like/get" -> """{"code":200,"ids":[17,23]}"""
                "/eapi/v3/song/detail" -> """{"code":200,"songs":[$track,$other]}"""
                "/eapi/v6/playlist/detail" -> JSONObject().put("code",200).put("playlist",JSONObject(playlist)
                    .put("trackIds",JSONArray("""[{"id":23},{"id":17}]"""))
                    .put("tracks",JSONArray("[$track,$other]"))).toString()
                "/eapi/play-record/song/list" ->
                    """{"code":200,"data":{"list":[{"data":$track,"playTime":1720000000000}]}}"""
                "/eapi/v1/cloud/get" ->
                    """{"code":200,"data":[{"simpleSong":$track,"songId":91,"fileSize":500}],"size":"500","maxSize":"1024"}"""
                else -> error("Unexpected simulated route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(json.toResponseBody()).build()
        }.build()
        val record = original.copy(grants = PluginGrants(setOf("net", "storage", "secrets"), setOf("*.music.163.com")))
        withTransport(host, record, user.sourceId, transport) { calls ->
            fun auth(operation: String) = calls.invoke(user.sourceId, "auth@1", operation, params)
            auth("restoreSession")
            check(auth("validate") == "valid")
            check((auth("getProfile") as JSONObject).getString("userId") == user.id)
            val lists = calls.invoke(user.sourceId,"library@1","getUserPlaylists",JSONArray()) as JSONArray
            val liked = lists.getJSONObject(0)
            check(liked.getBoolean("isLiked"))
            val entry = liked.entry(user.sourceId,user.id,Category.PLAYLIST,record.installation)
            val method = checkNotNull(entry.playlistReader(setOf("getPlaylistDetail","getLikedSongs")))
            val detail = calls.invoke(user.sourceId,"catalog@1",method,JSONArray().put(liked)) as JSONObject
            val likes = calls.invoke(user.sourceId,"library@1","getLikedSongs",JSONArray()) as JSONArray
            check(detail.getJSONArray("songs").rows().map { it.getString("id") } == listOf("23","17"))
            check(likes.rows().map { it.getString("id") } == listOf("17","23"))
            println("NetEase playlist order and separate account likes passed with simulated responses")
            val recent = calls.invoke(user.sourceId, "library@1", "getRecentSongs", JSONArray().put(100)) as JSONArray
            val song = recent.getJSONObject(0).song(user.sourceId, user.id, record.installation)
            check(song.id == "17" && song.title == "海岸" && song.artist == "歌手" && song.accountId == "42")
            val cloud = calls.invoke(user.sourceId, "coda.cloud@1", "getCloudTracks", JSONArray()) as JSONObject
            val file = cloud.getJSONArray("items").getJSONObject(0).song(user.sourceId, user.id, record.installation)
            check(file.id == song.id && file.kind == "cloud" && JSONObject(file.raw!!).getLong("_drive") == 91L)
            check(cloud.getLong("size") == 500L && cloud.getLong("maxSize") == 1024L)
            println("NetEase login format, account, recent songs and cloud rows passed with simulated responses")
        }
    }

    private suspend fun qishuiDiscovery(host: PluginHost, original: PluginRecord, source: Source) {
        val paths = mutableListOf<String>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.header("Authorization") == null && request.header("Cookie").isNullOrEmpty())
            val path = request.url.encodedPath
            paths += path
            val json = when (path) {
                "/luna/discover/mix" -> """{"status_code":1234}"""
                "/luna/pc/discover/mix" -> """{"inner_block":[{"resources":[{"entity":{"playlist":{"id":"8","title":"Public"}}}]}]}"""
                else -> error("Unexpected request")
            }
            Response.Builder().request(request).code(200).protocol(Protocol.HTTP_1_1)
                .message("fixture").body(json.toResponseBody()).build()
        }.build()
        val record = original.copy(grants = PluginGrants(original.manifest.permissions,original.manifest.hosts))
        withTransport(host,record,source.id,transport) { calls ->
            val failure = runCatching {
                calls.invoke(source.id,"recommendations@1","getRecommendedCollections",JSONArray().put(50))
            }.exceptionOrNull() as PluginFailure
            val preview = source.recommendedPreview(failure) { shelf ->
                val result = calls.invoke(source.id,"explore@1","getSectionItems",JSONArray().put(shelf).put(0).put(50)) as JSONObject
                Page(entries = result.getJSONArray("items").rows().map {
                    it.entry(source.id,"",Category.PLAYLIST,record.installation)
                })
            }
            check(preview.entries.single().id == "8")
            check(paths == listOf("/luna/discover/mix","/luna/pc/discover/mix"))
            println("Qishui HTTP 200 rejection and public PC shelf passed with simulated responses")
        }
    }

    private fun qishuiSearch(host: PluginHost, original: PluginRecord, spec: ServiceSpec) {
        val endpoint = "https://service.example.org/sign"
        val binding = ServiceBinding(spec,original.digest,endpoint,null,true)
        val record = original.copy(grants = PluginGrants(original.manifest.permissions,original.manifest.hosts),
            services = mapOf(spec.id to binding))
        val id = "7234567890123456789"
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.header("Authorization") == null && request.header("Cookie").isNullOrEmpty())
            val json = if (request.url.toString() == endpoint) {
                """{"x-helios":"fixture","x-medusa":"fixture"}"""
            } else {
                check(request.url.encodedPath == "/luna/pc/search/track" && request.url.queryParameter("q") == "离岸 甲")
                """{"result_groups":[{"data":[
                   {"entity":{"track":{"id":"8","name":"离岸","artists":[{"name":"乙"}],"duration":180000}}},
                   {"entity":{"track":{"id":"$id","name":"离岸","artists":[{"name":"甲"}],"duration":180300}}}
                ]}]}"""
            }
            Response.Builder().request(request).code(200).protocol(Protocol.HTTP_1_1)
                .message("fixture").body(json.toResponseBody()).build()
        }.build()
        withTransport(host,record,spec.source,transport) { calls ->
            val result = calls.invoke(spec.source,"search@1","searchSongs",JSONArray().put("离岸 甲").put(10).put(0)) as JSONObject
            val songs = result.getJSONArray("items").rows().map { it.song(spec.source,"",record.installation) }
            val song = Song("netease","123","离岸","甲","专辑",180000)
            val match = checkNotNull(playbackRecording(song.recording(),songs))
            val info = lxMusicInfo(match,"qs")
            check(info.get("songmid") == id && info.get("id") == id)
            println("Qishui search, recording match and LX track ID passed with simulated responses")
        }
    }

    private fun signer(host: PluginHost, original: PluginRecord, spec: ServiceSpec) {
        val custom = "https://service.example.org/sign"
        val preferred = spec.recommendedEndpoint
        val scenarios = buildList {
            for ((status, expected) in listOf(401 to "signer-token-required",401 to "signer-token-rejected",
                    403 to "signer-forbidden",429 to "rate-limited",503 to "signer-unavailable")) {
                add(Triple(custom, status to expected, expected != "signer-token-required"))
            }
            if (preferred != null && spec.canUseBundledToken(preferred)) {
                // Exercise the actual plugin-provided header, then a manual override on the same route.
                add(Triple(preferred, 401 to "signer-token-rejected", false))
                add(Triple(preferred, 401 to "signer-token-rejected", true))
            }
        }
        for ((endpoint, scenario, manual) in scenarios) {
            val (status, expected) = scenario
            val token = PluginSecret("fixture").takeIf { manual }
            val binding = ServiceBinding(spec,original.digest,endpoint,token,true)
            val record = original.copy(grants = PluginGrants(original.manifest.permissions,original.manifest.hosts),
                services = mapOf(spec.id to binding))
            var sent = 0
            val transport = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.toString() == endpoint)
                val authorization = request.header("Authorization")
                if (endpoint == preferred && token == null) {
                    check(SigningRecommendations.local.bundledCredential(spec, endpoint, authorization) != null)
                } else check(authorization == token?.let { "Bearer ${it.value}" })
                check(request.header("Cookie") == null)
                sent++
                Response.Builder().request(request).code(status).protocol(Protocol.HTTP_1_1)
                    .message("fixture").body("".toResponseBody()).build()
            }.build()
            withTransport(host,record,spec.source,transport) { calls ->
                repeat(2) {
                    val failed = runCatching {
                        calls.invoke(spec.source,"search@1","searchSongs",JSONArray().put("fixture-$it").put(1).put(0))
                    }.exceptionOrNull()
                    println("signer status=$status expected=$expected actual=" + (failed as? PluginFailure)?.code)
                    check((failed as? PluginFailure)?.code == expected) {
                        "expected $expected, got ${(failed as? PluginFailure)?.code}"
                    }
                }
                check(sent == if (status == 401) 1 else 2)
            }
        }
    }

    private inline fun withTransport(host: PluginHost, record: PluginRecord, source: String,
                                     transport: OkHttpClient, action: (CodaCalls) -> Unit) {
        val access = PluginAccess(record,source,null,emptyMap(),PluginData(JSONObject()) {}) { true }
        try {
            val network = PluginNetwork(access) { _, _, live -> live(); transport }
            val bridge = object : CodaBridge {
                override val deviceId = "fixture"
                override fun changed(source: String) {}
                override fun call(method: String, args: JSONArray, progress: (Long,Long)->Unit): Any? = when {
                    method == "log" -> null
                    method.startsWith("storage.") || method.startsWith("secrets.") -> access.stored(method,args)
                    else -> network.call(method,args,progress)
                }
            }
            WorkerPool().use { pool ->
                lateinit var link: WorkerPool.Link
                val calls = CodaCalls(record.manifest,bridge,{op,bytes -> link.send(op,bytes)},{ link.close() })
                link = pool.open { frame ->
                    if (frame.op in setOf("runtime_lost","timeout","script")) calls.close(frame.op)
                    else link.acknowledge(frame, calls.request(frame.op,frame.seq,frame.data).toByteArray())
                }
                val dir = host.packages.directory(record.id,record.digest)
                calls.activate(CodaWire.load(record.manifest,dir,JSONObject().put("language","zh-CN")))
                try { action(calls) } finally { calls.close() }
            }
        } finally { access.close() }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.network.coversHost
import coda.network.originKey
import coda.core.Category
import coda.library.toDisk
import coda.library.fromDisk
import coda.plugins.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface
import org.json.JSONObject
import javax.imageio.ImageIO
import kotlin.test.*

class ArtworkTest {
    @Test fun diskSweepProtectsOfflineAndUnrelatedImagesAndRecountsAfterDeletion() {
        val dir = java.nio.file.Files.createTempDirectory("coda-cover-budget").toFile()
        try {
            val budget = ArtworkDiskBudget(dir)
            val offline = dir.resolve("offline-" + "a".repeat(64) + ".jpg").apply { createNewFile() }
            val other = dir.resolve("unrelated.jpg").apply { createNewFile() }
            val files = List(401) { index ->
                budget.reserve()
                dir.resolve(index.toString().padStart(64, '0') + ".jpg").apply {
                    createNewFile()
                    assertTrue(setLastModified(1_700_000_000_000L + index * 10_000L))
                }
            }
            assertTrue(files.take(40).none { it.exists() })
            assertTrue(files.drop(40).all { it.exists() })
            assertTrue(offline.exists() && other.exists())
            files.drop(40).take(100).forEach { it.delete() }
            repeat(40) { budget.reserve() }
            assertTrue(files.drop(140).all { it.exists() })
        } finally { dir.deleteRecursively() }
    }

    @Test fun crossSourceAudioNeverCarriesOpaqueState() {
        val song = coda.core.Song("radio","track","Title",accountId = "alice",
            cover = "https://example.org/signed?token=secret",
            raw = """{"data":{"qqMediaMid":"mid","qqSongId":3,"kugouAlbumAudioId":"https://example.org/private",
                "isrc":{"nested":"secret"},"headers":{"Cookie":"secret"},"session":"secret","url":"secret"}}""")
        val foreign = song.foreign()
        assertEquals(setOf("qqMediaMid","qqSongId"),foreign.getJSONObject("data").keySet())
        assertEquals(3L,foreign.getLong("songId"))
        assertFalse("secret" in foreign.toString())
        assertFalse("alice" in foreign.toString())
        assertFails { song.copy(kind = "cloud").foreign() }
        assertFails { song.copy(raw = """{"data":{"kugouCloud":true}}""").foreign() }
        assertFails { song.copy(id = "https://example.org/private").foreign() }
    }

    @Test fun cacheSeparatesSessionVersionAndSwitch() {
        val manifest = PluginManifest.parse(JSONObject("""{"coda":1,"id":"atlas","version":"1.0.0","name":"Atlas",
            "main":"test.js","permissions":["net"],"hosts":["*.example.org"],
            "sources":[{"id":"radio","name":"R","requires":["search@1"]}]}"""))
        val owner = PluginRecord(manifest,"package",null,"local",null,true,true,
            mapOf("radio" to SourceMode.Enabled), PluginGrants(manifest.permissions,manifest.hosts))
        val song = coda.core.Song("radio","abc","Title",cover = "https://cdn.example.org/image",accountId = "alice")
        val signed = song.copy(cover = "https://cdn.example.org/image?token=private",
            raw = """{"data":{"url":"https://cdn.example.org/private"}}""")
        val offline = offlineArtworkName(owner.installation,signed)
        assertEquals(offline,offlineArtworkName(owner.copy(revision = 2).installation,signed.toDisk().fromDisk()))
        assertNotEquals(offline,offlineArtworkName(owner.installation,signed.copy(accountId = "bob")))
        assertNotEquals(offline,offlineArtworkName("replacement",signed))
        val key = artworkCacheKey(owner,song,true)
        assertNotEquals(key,artworkCacheKey(owner,song,false))
        assertNotEquals(key,artworkCacheKey(owner.copy(digest = "new"),song,true))
        assertNotEquals(key,artworkCacheKey(owner.copy(installation = "replacement"),song,true))
        assertNotEquals(key,artworkCacheKey(owner.copy(revision = 2),song,true))
        assertNotEquals(key,artworkCacheKey(owner,song.copy(accountId = "bob"),true))
        assertNotEquals(key,artworkCacheKey(owner,song.copy(kind = "ALBUM"),true))
    }

    @Test fun checksEveryHopAndNeverForwardsCredentials() {
        val calls = mutableListOf<okhttp3.Request>()
        val client = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            calls += req
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(302).message("Found").body("".toResponseBody())
                .header("Set-Cookie","secret=hidden")
                .header("Location",if (calls.size == 1) "/final" else "https://other.example.org/private").build()
        }.build()
        val start = "https://cdn.example.org/first".toHttpUrl()
        assertFailsWith<PluginFailure> {
            kotlinx.coroutines.runBlocking {
                ArtworkRequests(client).fetch(start) { PluginNetworkPolicy.url(it.toString(), { host -> host == start.host }) }
            }
        }
        assertEquals(listOf("/first","/final"),calls.map { it.url.encodedPath })
        for (request in calls) {
            for (name in listOf("Cookie","Authorization","Referer")) assertNull(request.header(name))
            assertTrue(request.header("Accept")!!.contains("image/webp"))
        }
    }

    @Test fun pluginModelsAndPlaylistPatches() {
        val address = "https://p1.music.126.net/x.jpg"
        val song = JSONObject("""{"id":"1","album":{"coverUrl":"//p1.music.126.net/x.jpg"}}""").song("source","alice","owner")
        assertEquals(address,song.cover)
        assertEquals("alice",song.accountId)
        val list = JSONObject("""{"id":"p"}""").entry("source","alice",Category.PLAYLIST,"owner")
        assertEquals(address,list.resolvedPlaylist(JSONObject("""{"playlist":{"id":"p","coverUrl":"$address"}}""")).cover)
        assertEquals(address,list.resolvedPlaylist(JSONObject("""{"songs":[{"coverUrl":"$address"}]}""")).cover)
        val artist = list.copy(category = Category.ARTIST)
        assertEquals(address,artist.resolvedHeader(JSONObject("""{"artist":{"id":"p","avatarUrl":"$address"}}""")).cover)
        val album = list.copy(category = Category.ALBUM)
        assertEquals(address,album.resolvedHeader(JSONObject("""{"album":{"id":"p","picUrl":"$address"}}""")).cover)
        assertFails { album.resolvedHeader(JSONObject("""{"album":{"id":"other","coverUrl":"$address"}}""")) }
    }

    @Test fun upgradesAndPreservesImagePipeline() {
        val address = artworkUrl("http://p1.music.126.net/a?imageView=1&watermark&type=1&param=80y80")!!
        assertEquals("https://p1.music.126.net/a?imageView=1&watermark&type=1&param=960y960",
            address.sizedArtwork().toString())
        val opaque = "https://signed.example.com/image?sig=a%2Fb%3D&k=1&k=2"
        assertEquals(opaque,artworkUrl(opaque)!!.sizedArtwork().toString())
        for (bad in listOf("file:///x","http://foo:bar@example.com/a","https://127.0.0.1/img",
            "https://0x7f000001/","https://[::1]/","https://example.com/x#frag","https://intranet.local/a"))
            assertNull(artworkUrl(bad))
        for (bad in listOf("http://p1.music.126.net/","//localhost/","https://name@cdn.example.com/"))
            assertFails { imageRedirect(address,bad) }
        assertEquals("https://p1.music.126.net/b",imageRedirect(address,"/b").toString())
    }

    @Test fun imageOnlyGrantIsBoundToVerifiedPackageAndExplicitConsent() {
        val digest = "cebc7423cfbd1274d53ee79add8bef47106690d17280e1f1faebc18505d6b6ec"
        val grants = PluginGrants(setOf("net"),setOf("bd-api.kuwo.cn","mlyric.kuwo.cn"))
        val image = "https://img1.kuwo.cn/star/albumcover/500/x.jpg".toHttpUrl()
        assertTrue(displayOrigin(digest,"bodian",grants,image))
        assertTrue(displayOrigin("fb4a8bbf54c80b183a04a4e1b0081306f251dcc1ce3933e7bf6ced149518fbd0","bodian",grants,image))
        assertFalse(displayOrigin("fake","bodian",grants,image))
        assertFalse(displayOrigin(digest,"other",grants,image))
        assertFalse(displayOrigin(digest,"bodian",grants.copy(permissions = emptySet()),image))
        assertFalse(displayOrigin(digest,"bodian",grants.copy(hosts = emptySet()),image))
        for (origin in listOf(image.originKey(),"https://bd-api.kuwo.cn"))
            assertFalse(displayOrigin(digest,"bodian",grants.copy(addresses = mapOf(origin to AddressGrant.deny(origin))),image))
        for (url in listOf("https://img1.kuwo.cn.evil.com/a","https://img1.kuwo.cn:8443/a",
            "http://img1.kuwo.cn/","https://bd-api.kuwo.cn/api/","https://evil.kuwo.cn/"))
            assertFalse(displayOrigin(digest,"bodian",grants,url.toHttpUrl()))
        // The plugin itself still cannot fetch this image host.
        assertFailsWith<PluginFailure> { PluginNetworkPolicy.url(image.toString(),grants.hosts::coversHost,grants = grants) }
    }

    @Test fun qishuiImagesAreBoundToTheAuditedCdnAndNeverGrantedToScriptHttp() {
        val digest = "6e72190e6bf96eec5a428945b2b1c7f9e2b43a2fab7dc8afd0c2cf7be0d5c130"
        val grants = PluginGrants(setOf("net"),setOf("*.qishui.com"))
        val image = "https://p3-luna.douyinpic.com/img/tos-cn-i-b829550vbb/discover-mix-tophits~tplv-b829550vbb-resize:960:960.png".toHttpUrl()
        assertTrue(displayOrigin(digest,"qishui",grants,image))
        assertTrue(displayOrigin(digest,"qishui",grants,image.newBuilder().host("p6-luna.douyinpic.com").build()))
        assertFalse(displayOrigin(digest,"qishui",grants,image.newBuilder().host("p5-luna.douyinpic.com").build()))
        assertFalse(displayOrigin(digest,"other",grants,image))
        assertFalse(displayOrigin("unknown","qishui",grants,image))
        assertFalse(displayOrigin(digest,"qishui",grants.copy(hosts = emptySet()),image))
        assertFalse(displayOrigin(digest,"qishui",grants.copy(permissions = emptySet()),image))
        for (origin in listOf(image.originKey(),"https://api.qishui.com"))
            assertFalse(displayOrigin(digest,"qishui",grants.copy(addresses = mapOf(origin to AddressGrant.deny(origin))),image))
        for (bad in listOf("https://p3-luna.douyinpic.com/api/", "https://p3-luna.douyinpic.com:8443/img/a",
            "http://p3-luna.douyinpic.com/img/a", "https://sub.p3-luna.douyinpic.com/img/a",
            "https://p3-luna.douyinpic.com.evil.org/img/a", "https://p3-luna.douyinpic.com/img/../api/"))
            assertFalse(displayOrigin(digest,"qishui",grants,bad.toHttpUrl()))
        assertFailsWith<PluginFailure> { PluginNetworkPolicy.url(image.toString(),grants.hosts::coversHost,grants = grants) }
    }

    @Test fun webpAndPngAreBoundedAndReencodedForWindows() {
        Surface.makeRasterN32Premul(1440,720).use { surface ->
            surface.canvas.clear(0xff2266cc.toInt())
            surface.makeImageSnapshot().use { image ->
                for (type in listOf(EncodedImageFormat.WEBP,EncodedImageFormat.PNG,EncodedImageFormat.JPEG)) {
                    val bytes = image.encodeToData(type,95)!!.use { it.bytes }
                    val output = displayJpeg(bytes)
                    assertEquals(255,output[0].toInt() and 255)
                    val picture = ImageIO.read(output.inputStream())
                    assertEquals(1200,picture.width)
                    assertEquals(600,picture.height)
                    assertTrue(picture.getRGB(12,12) and 255 > 180)
                }
            }
        }
        assertFails { displayJpeg("<html>denied</html>".toByteArray()) }
        assertFails { displayJpeg(ByteArray(8_388_609)) }
    }
}

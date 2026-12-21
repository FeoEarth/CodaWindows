// SPDX-License-Identifier: AGPL-3.0-or-later
// Cases adapted from FeoEarth/CodaAndroid PlatformMarksTest and PlatformPresetsTest.
package coda.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.*
import coda.core.*
import coda.online.extensionDetails
import coda.plugins.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class PlatformMarksTest {
    private fun record(extra: String = ""): PluginRecord {
        val manifest = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"qq","name":"Music","version":"1","main":"index.js","assets":"icons",
             "sources":[{"id":"custom","name":{"zh":"自定义","en":"Spotify"},"shortName":"单字",
               "requires":["search@1"],"mark":{"glyph":"S","image":"badge.png"}}$extra]}
        """))
        return PluginRecord(manifest,"a".repeat(64),null,"local",null,true,false,emptyMap(),PluginGrants())
    }

    private val labels = mapOf(
        "netease" to "网易云", "qq" to "ＱＱ 音乐", "kugou" to "酷狗音樂", "qishui" to "汽水", "bodian" to "波點音樂",
        "spotify" to "Spotify", "apple-music" to "蘋果音樂", "youtube_music" to "YT Music", "tidal" to "TIDAL",
        "deezer" to "Deezer", "soundcloud" to "Sound Cloud", "joox" to "JOOX", "linemusic" to "LINE 音乐",
        "amazonmusic" to "Amazon Music", "pandora" to "Pandora Radio",
    )

    @Test fun localizedLabelsResolveToTheSameVectorAndKeepContrastOnLightAndDarkSurfaces() = withHeadlessGraphics {
        val vectors = labels.map { (id,label) ->
            val preset = assertNotNull(PlatformPresets.resolve(id))
            assertSame(preset,PlatformPresets.resolve("other",names = listOf("未知",label)))
            assertSame(preset,PlatformPresets.resolve("other","org.example.$id.plugin"))
            for (surface in listOf(Color.White,Color.Black,Color(0xff828282))) {
                val ink = readablePlatformTint(preset.brand,surface).luminance() + .05f
                val paper = surface.luminance() + .05f
                assertTrue(maxOf(ink,paper) >= 3f * minOf(ink,paper),id)
            }
            assertTrue(preset.vector.root.size > 0)
            preset.vector
        }
        assertEquals(15,vectors.distinct().size)
        assertNull(PlatformPresets.resolve("not-spotify","com.qq.example",listOf("Spotify Radio","网易云盘")))
        assertSame(PlatformPresets.resolve("applemusic"),PlatformPresets.resolve("com.apple.android.music"))
        assertSame(PlatformPresets.resolve("spotify"),PlatformPresets.resolve("ＳＰＯＴＩＦＹ．ＰＬＵＧＩＮ"))
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Test fun smallMarksHaveVisibleInkInBothThemes() = withHeadlessGraphics {
        val sample = record().extensionDetails(File("verified")).sources.getValue("custom")
            .copy(asset = null,singleSourcePlugin = null,names = emptySet(),shortName = null)
        val sources = (labels + ("other" to "Sample")).map { (id,name) -> sample.copy(id = id,name = name) }
        val themes = listOf(day,night)
        val scene = ImageComposeScene(width = 16 * sources.size,height = 16 * themes.size) {
            Column {
                for (scheme in themes) MaterialTheme(colorScheme = scheme) {
                    Row(Modifier.background(scheme.surface)) {
                        for (source in sources) SourceMark(source,source.name,16)
                    }
                }
            }
        }
        try {
            scene.render(0L).use { image ->
                org.jetbrains.skia.Bitmap.makeFromImage(image).use { bitmap ->
                    for ((row,scheme) in themes.withIndex()) {
                        val paper = scheme.surface.luminance() + .05f
                        val shapes = sources.indices.map { column ->
                            val mask = List(256) {
                                val ink = Color(bitmap.getColor(column * 16 + it % 16,row * 16 + it / 16)).luminance() + .05f
                                maxOf(ink,paper) >= 1.6f * minOf(ink,paper)
                            }
                            assertTrue(mask.count { it } in 18..212,sources[column].id)
                            mask
                        }
                        assertEquals(sources.size,shapes.distinct().size)
                    }
                }
            }
        } finally { scene.close() }
    }

    @Test fun pathBrandAndGraphemeFallbacksAgreeAcrossInstalledAndActiveSources() = withHeadlessGraphics {
        val root = File("verified")
        val source = record().extensionDetails(root).sources.getValue("custom")
        fun resolve(s: ExtensionSource) = PlatformMarks.resolve(s.id,s,s.name)
        val brand = assertNotNull(PlatformPresets.resolve("spotify"))
        assertSame(brand.vector,resolve(source).vector)
        assertSame(PlatformPresets.resolve("netease")?.vector,resolve(source.copy(id = "netease")).vector)
        assertSame(brand.vector,resolve(source.copy(glyph = "1 1 m 3 3 l")).vector)
        val path = "12 2 m 22 22 l 2 22 l h"
        val drawing = assertNotNull(PluginDrawing.parse(path))
        assertSame(drawing,resolve(source.copy(glyph = path)).vector)
        assertEquals(PathNode.MoveTo(12f,2f),(drawing.root[0] as VectorPath).pathData.first())
        val single = source.copy(names = setOf("独立"),name = "独立")
        assertSame(PlatformPresets.resolve("qq")?.vector,resolve(single).vector)
        val many = record(""",{"id":"other","name":"Other","requires":["search@1"]}""")
            .extensionDetails(root).sources.getValue("other")
        assertNull(resolve(many).vector)
        assertEquals("O",resolve(many).letter)
        assertEquals("酷",resolve(many.copy(glyph = "酷")).letter)
        assertEquals("单",resolve(many.copy(glyph = "not a path",shortName = "单字")).letter)
        assertEquals("é",resolve(many.copy(glyph = "e\u0301")).letter)
        assertEquals("O",resolve(many.copy(glyph = "\uD800")).letter)
        assertSame(brand.vector,resolve(source).vector)
        assertEquals(Color(0xff2B4D45),resolve(source.copy(palette = listOf("#2B4D45"))).brand)
    }

    @Test fun onlyTheActiveOwnerCanSupplyAnIconOutsidePluginSettings() {
        val details = record().extensionDetails(File("verified"))
        val provider = Source("custom","音乐","qq",emptySet(),installation = "current")
        val plugin = Extension("qq","音乐","1",true,emptySet(),emptySet(),listOf("custom"),false,false,
            modes = mapOf("custom" to "MatchOnly"), details = details)
        val other = plugin.copy(id = "other",enabled = false)
        val state = PlatformState(listOf(provider),listOf(other,plugin))
        val marks = state.activeMarks()
        assertSame(details.sources.getValue("custom"),marks.declaration(provider))
        assertNull(marks.declaration(provider.copy(installation = "previous")))
        assertNull(marks.declaration(provider.copy(pluginId = other.id)))
        assertEquals(marks,state.copy(sources = listOf(provider.copy(account = "another"))).activeMarks())
        for (invalid in listOf(plugin.copy(enabled = false),plugin.copy(details = details.copy(approved = false)),
            plugin.copy(modes = mapOf("custom" to "Disabled")))) {
            assertNull(state.copy(plugins = listOf(invalid)).activeMarks().declaration(provider))
        }
    }

    @Test fun packageImageLimitsApprovalTintAndCacheAreBoundToTheReviewedVersion() = withHeadlessGraphics {
        val root = createTempDirectory("platform-image").toFile().canonicalFile
        try {
            val record = record()
            fun asset(owner: PluginRecord) = owner.extensionDetails(root).sources.getValue("custom").asset
            val first = assertNotNull(asset(record))
            val second = assertNotNull(asset(record.copy(digest = "b".repeat(64))))
            assertNotEquals(first,second)
            assertNull(asset(record.copy(approved = false)))
            val png = root.resolve("icons").apply { mkdir() }.resolve("badge.png")
            root.resolve("badge.png").writeText("corrupt root image")
            fun save(w: Int = 256, h: Int = 128, format: String = "png", color: (Int) -> Int) {
                val image = BufferedImage(w,h,BufferedImage.TYPE_INT_ARGB)
                for (y in 0 until h) for (x in 0 until w) image.setRGB(x,y,color(x))
                assertTrue(ImageIO.write(image,format,png))
            }
            save { 0 }
            assertNull(PlatformMarkImages.decode(first))
            save { -1 }
            assertNull(PlatformMarkImages.decode(first))
            save(w = 2049,h = 4) { if (it < 1024) -1 else 0 }
            assertNull(PlatformMarkImages.decode(first))
            save(format = "gif") { if (it < 128) -1 else 0 }
            assertNull(PlatformMarkImages.decode(first))
            save { if (it < 128) -1 else 0 }
            val mask = assertNotNull(PlatformMarkImages.load(first))
            assertTrue(mask.tintable)
            assertEquals(128,mask.bitmap.width)
            assertEquals(64,mask.bitmap.height)
            save { if (it < 128) -1 else 0xff44cc88.toInt() }
            assertSame(mask,PlatformMarkImages.load(first))
            val colored = assertNotNull(PlatformMarkImages.load(second))
            assertFalse(colored.tintable)
            Image.makeFromBitmap(colored.bitmap.asSkiaBitmap()).use { image ->
                for (format in listOf(EncodedImageFormat.JPEG,EncodedImageFormat.WEBP)) {
                    assertNotNull(image.encodeToData(format,95)).use { png.writeBytes(it.bytes) }
                    assertFalse(assertNotNull(PlatformMarkImages.decode(second)).tintable)
                }
            }
            png.writeBytes(ByteArray(1_048_577))
            assertNull(PlatformMarkImages.decode(first))
            if (!System.getProperty("os.name").startsWith("Windows")) {
                save { if (it < 128) -1 else 0 }
                val actual = root.resolve("real.png")
                Files.move(png.toPath(),actual.toPath())
                Files.createSymbolicLink(png.toPath(),actual.toPath())
                assertTrue(actual.isFile && Files.isSymbolicLink(png.toPath()))
                assertNull(PlatformMarkImages.decode(first))
            }
        } finally { root.deleteRecursively() }
    }
}

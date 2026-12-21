// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.plugins.*
import coda.ui.PluginDrawing
import coda.ui.withHeadlessGraphics
import org.json.JSONObject
import java.io.File
import kotlin.test.*

class ExtensionWorkflowTest {
    private val manifest = PluginManifest.parse(JSONObject("""
        {"coda":1,"id":"demo","version":"1.2.3","main":"index.js","name":"Demo",
         "permissions":["net"],"hosts":["example.org"],"assets":"icons",
         "sources":[{"id":"first","name":"One","requires":["search@1","lyrics@1"],
                     "mark":{"image":"badge.png","glyph":"A"}},
                    {"id":"second","name":"Two","requires":["search@1"]}]}
    """))
    private val record = PluginRecord(manifest,"digest",null,"https://example.org/index?key=secret",null,true,false,
        mapOf("first" to SourceMode.MatchOnly, "second" to SourceMode.Enabled),PluginGrants())

    @Test fun packageFailuresExplainTheStageWithoutLeakingPrivateLinks() {
        val secret = "https://example.org/private?token=secret"
        val cases = listOf(
            PackageReadFailure("http",secret,status=403) to "HTTP 403",
            PackageReadFailure("package-hash",secret) to "SHA-256",
            PackageReadFailure("package-kind",secret) to "直链",
            PackageReadFailure("package-index",secret) to "index.json",
            PackageReadFailure("package-archive",secret) to ".codaplugin",
            java.net.UnknownHostException(secret) to "DNS",
            javax.net.ssl.SSLHandshakeException(secret) to "HTTPS",
            java.net.SocketTimeoutException(secret) to "超时",
        )
        for ((error, hint) in cases) {
            val message = installationProblem(error)
            assertContains(message, hint)
            assertFalse(message.contains("secret"))
        }
    }

    @Test fun enablingSingleSourceDoesNotClaimOtherDormantSources() {
        assertEquals(mapOf("first" to SourceMode.Enabled, "second" to SourceMode.Disabled),
            record.changedModes("first", SourceMode.Enabled))
        assertEquals(SourceMode.Enabled, record.copy(enabled = true).changedModes("first", SourceMode.Disabled)["second"])
        assertEquals(record.modes, manifest.sourceModes(record.modes, true))
    }

    @Test fun matchingPreservesSongLookupAndLyricsWithoutCatalogOrAuthentication() {
        val required = setOf("searchSongs","getSongs","getLyrics","getAudioSource","qualityOptions")
        assertEquals(required, matchingMembers(required + setOf("getHomeFeed","webLogin","getUserPlaylists","likeSong")))
        assertEquals(setOf("getLyrics"), matchingMembers(setOf("getLyrics","webLogin")))
    }

    @Test fun displayMetadataRespectsTrustAndOmitsSubscriptionSecrets() {
        val root = File("verified-package")
        val details = record.extensionDetails(root)
        assertFalse("secret" in details.toString())
        assertEquals("One", details.sources.getValue("first").name)
        assertEquals(listOf(File(root,"badge.png"), File(root,"icons/badge.png")), details.sources.getValue("first").images)
        assertTrue(record.copy(approved = false).extensionDetails(root).sources.getValue("first").images.isEmpty())
    }

    @Test fun lxReceivesOnlyPublicMusicMetadata() {
        val song = coda.core.Song("qq","public","title", accountId = "private-user",
            cover = "https://example.org/private-user/image.png?token=secret",
            raw = """{"data":{"qqMid":"https://private","qqMediaMid":"media-id","session":"private-user"},"album":{"id":"https://private"}}""")
        val info = lxMusicInfo(song,"tx")
        assertEquals("", info.getString("img"))
        assertEquals("public", info.getString("songmid"))
        assertEquals("media-id", info.getString("strMediaMid"))
        assertFalse("private" in info.toString())
        assertFails { lxMusicInfo(song.copy(kind = "cloud"), "tx") }
        assertFails { lxMusicInfo(song.copy(raw = """{"cloudId":"123"}"""), "tx") }
        assertFails { lxMusicInfo(song.copy(id = "https://example.org/private"), "tx") }
    }

    @Test fun lxKeepsPlatformIdentifiersWhenTheCatalogUsesADifferentId() {
        val song = coda.core.Song("qq","other","title",raw = """{"data":{"qqMid":"003abcd1234EFG","qqSongId":"123"}}""")
        val qq = lxMusicInfo(song,"tx")
        assertEquals("003abcd1234EFG",qq.getString("songmid"))
        assertEquals("003abcd1234EFG",qq.getString("strMediaMid"))
        assertEquals(123L,qq.getLong("songId"))
        val hash = "0123456789abcdef".repeat(2)
        val kg = song.copy(sourceId = "kugou",raw = """{"data":{"kugouHash":"$hash","kugouAlbumAudioId":"99"}}""")
        assertEquals(hash.uppercase(),lxMusicInfo(kg,"kg").getString("hash"))
        assertEquals("99",lxMusicInfo(kg,"kg").getString("songmid"))
    }

    @Test fun pluginGlyphsUseBoundedSwiftPaths() = withHeadlessGraphics {
        assertNotNull(PluginDrawing.parse("1 1 m 10 1 l 10 10 l h"))
        assertNull(PluginDrawing.parse("1 1 m 2 2 l NaN 4 l h"))
        assertNull(PluginDrawing.parse("0 0 m 400 2 l 2 2 l h"))
        assertNull(PluginDrawing.parse("M1,2 L12,24 Z"))
        assertNull(PluginDrawing.parse("1 1 m 10 1 l 10 10 l h ".repeat(65)))
        assertNull(PluginDrawing.parse("2 2 m 4 4 l"))
        assertNull(PluginDrawing.parse("0 0 m 5 5 l 10 10 l h"))
        assertNull(PluginDrawing.parse("20 48 m 48 20 l 48 48 l h"))
    }
}

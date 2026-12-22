// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DocumentsTest {
    private val root = Files.createTempDirectory("CodaLyrics").toFile()
    private val folder = root.resolve("cache/lyrics")
    private val documents = Documents(folder)

    @AfterTest fun clear() {
        root.deleteRecursively()
    }

    private fun selection(text: String): LyricSelection {
        val document = LyricDocument(plain = text)
        return LyricSelection(
            LyricSource("测试来源"),
            null,
            document,
            LyricMatch(104.0, LyricConfidence.Direct),
            LyricQuality.evaluate(document, 0),
        )
    }

    @Test fun customCacheNeverMovesPinnedLyricsAndStillReadsOfflineCopiesAfterReset() {
        val data = folder.parentFile.toPath()
        Files.createDirectories(data)
        val parent = Files.createDirectory(root.toPath().resolve("另一位置"))
        val area = coda.library.StorageArea.Lyrics
        coda.library.StoragePaths(data).select(setOf(area),parent)
        val live = coda.library.StoragePaths(data)
        val custom = Documents(folder,live)
        val id = "offset-" + "1".repeat(32)
        custom.write(id,selection("手选"),true)
        custom.write(id,selection("自动"),false)
        assertTrue(folder.resolve("chosen-$id.json").isFile)
        assertTrue(Files.isRegularFile(live.current(area).resolve("auto-$id.json")))
        live.select(setOf(area),null)
        val reset = coda.library.StoragePaths(data)
        val docs = Documents(folder,reset)
        assertEquals("自动",docs.read(id,false,true)?.document?.plain)
        reset.clearGenerated(area)
        assertNull(docs.read(id,false,true))
        assertEquals("手选",docs.read(id,true,true)?.document?.plain)
    }

    @Test fun oversizedManualLyricsStayOnDiskWithoutDisplacingOtherDocuments() {
        val small = selection("保留")
        val large = selection("a".repeat(1_600_000))
        documents.write("small", small, false)
        documents.write("large", large, true)
        assertTrue(documents.read("small", false, true) === small)
        val reopened = documents.read("large", true, true)
        assertNotSame(large, reopened)
        assertEquals(large.document, reopened?.document)
        documents.clearCache()
        assertNotSame(small, documents.read("small", false, true))
    }

    @Test fun replacementKeepsManualChoiceAndAutomaticCacheSeparate() {
        documents.write("track", selection("手动选择"), true)
        documents.write("track", selection("初版"), false)
        documents.write("track", selection("修订版"), false)
        assertEquals(setOf("chosen-track.json", "auto-track.json"), folder.list()!!.toSet())
        val reopened = Documents(folder)
        assertEquals("手动选择", reopened.read("track", true, true)?.document?.plain)
        assertEquals("修订版", reopened.read("track", false, true)?.document?.plain)
        assertTrue(reopened.delete("track", false))
        assertNull(documents.read("track", false, true))
        assertEquals("手动选择", documents.read("track", true, true)?.document?.plain)
    }

    @Test fun failedMoveLeavesNoTemporaryFileOrDamageToOtherChoices() {
        documents.write("track", selection("保留"), true)
        val blocked = folder.resolve("auto-track.json")
        assertTrue(blocked.mkdir())
        blocked.resolve("existing").writeText("original")
        assertFailsWith<IOException> { documents.write("track", selection("不可写"), false) }
        assertEquals("original", blocked.resolve("existing").readText())
        assertEquals("保留", documents.read("track", true, true)?.document?.plain)
        assertEquals(setOf("chosen-track.json", "auto-track.json"), folder.list()!!.toSet())
    }
}

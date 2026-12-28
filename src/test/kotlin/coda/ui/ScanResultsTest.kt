// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.ScanFailure
import coda.core.ScanReport
import coda.core.Source
import kotlin.test.*

class ScanResultsTest {
    @Test fun failedImportNamesOnlyItsOwnFailuresForRetry() {
        val paths = listOf("C:/音乐/损坏.mp3", "D:/另一份/损坏.mp3")
        val result = ScanResult(ScanReport(emptyList(), 0, 0, 0, paths.map { ScanFailure(it, "无法读取") }, 3))
        assertEquals("新增 0 · 更新 0 · 跳过 0 · 失败 2\n库中有 3 首文件缺失或暂时无法读取", result.summary)
        assertEquals(paths, result.failures.map { it.path })
    }

    @Test fun dropOnlyOffersPlaybackForASingleSuccessfullyScannedAudioFile() {
        val dir = java.nio.file.Files.createTempDirectory("folder.zip").toFile()
        try {
            val file = java.io.File(dir, "单 曲.MP3").toURI().toString()
            val plugin = java.io.File(dir, "source.js").toURI().toString()
            val batch = droppedFiles(listOf(file, plugin, dir.toURI().toString(), "https://example.org/x.mp3", "bad path",
                java.io.File(dir, "x.exe").toURI().toString()))
            assertEquals(2, batch.music.size)
            assertTrue(batch.music.first().endsWith("单 曲.MP3"))
            assertEquals(1, batch.plugins.size)
            assertEquals(3, batch.skipped)
            assertEquals(2, droppedFiles(listOf("file:///invalid%00.mp3", "file://example.com/x.mp3")).skipped)
            assertFalse(batch.singleAudio)
            assertFalse(droppedFiles(listOf(dir.toURI().toString())).singleAudio)
            assertTrue(droppedFiles(listOf(file)).singleAudio)
            val song = coda.core.Song("local", "a", "单曲")
            val report = ScanReport(listOf(song), 1, 0, 0, emptyList(), 0)
            val offer = ScanResult(report, true)
            assertEquals(song.key, offer.playKey)
            assertTrue(Notice(offer.summary, offer).durationMs > Notice(offer.summary).durationMs)
            assertNull(ScanResult(report).playKey)
            assertNull(ScanResult(report.copy(songs = emptyList()), true).playKey)
        } finally { dir.delete() }
    }

    @Test fun successfulRetryHasNoStaleWarnings() {
        val result = ScanResult(ScanReport(emptyList(), 1, 2, 3, emptyList(), 0))
        assertEquals("新增 1 · 更新 2 · 跳过 3 · 失败 0", result.summary)
        assertTrue(result.failures.isEmpty())
    }

    @Test fun welcomeRequiresAnAvailableLoginMethod() {
        val source = Source("source", "平台", "owner", setOf("searchSongs"))
        assertFalse(source.canSignIn())
        val login = source.copy(members = setOf("webLogin"))
        assertTrue(login.canSignIn())
        assertFalse(login.copy(matchOnly = true).canSignIn())
    }
}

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
        assertEquals("新增 0 · 更新 0 · 跳过 0 · 失败 2\n库中缺失 3 首", result.summary)
        assertEquals(paths, result.failures.map { it.path })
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

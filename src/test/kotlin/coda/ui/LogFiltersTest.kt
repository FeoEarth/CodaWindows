// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.Diagnostics
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class LogFiltersTest {
    @Test fun filtersActualDiagnosticRecordsWithoutExposingExceptionMessages() {
        val directory = createTempDirectory().toFile()
        try {
            val log = Diagnostics(directory)
            log.event("startup")
            log.event("plugins.refresh", IllegalStateException("private detail").apply { stackTrace = emptyArray() })
            log.event("download.cover.failed")
            log.event("sync.completed")
            log.event("playback.error")
            val rows = log.read()
            assertEquals(listOf("播放", "同步", "下载", "插件", "应用"), rows.map(::eventCategory))
            assertEquals(listOf(true, false, true, true, false), rows.map(::isFailedEvent))
            assertFalse(rows.any { "private detail" in it })
        } finally { directory.deleteRecursively() }
    }
}

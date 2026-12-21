// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import kotlin.test.*

class DownloadProgressTest {
    private val song = Song("local", "𝄞:13", "音符")
    private val task = Download("one", song, DownloadStatus.RUNNING, quality = "lossless")
    private val other = task.copy(id = "two")
    private val view = CollectionState(local = listOf(song), downloads = listOf(task, other),
        history = listOf(song), error = "保留扫描结果", scanning = true)

    @Test fun interleavedCallbacksKeepTheScanPreviewAndOtherTasks() {
        val first = view.withProgress("two", 8, 40)
        assertSame(task, first.downloads[0])
        assertSame(view.local, first.local)
        assertSame(view.history, first.history)
        val next = first.withProgress("one", 32, 71)
        assertEquals(view.copy(downloads = listOf(task.copy(bytes = 32, total = 71),
            other.copy(bytes = 8, total = 40))), next)
        assertTrue(sameDownloadContent(view.downloads, next.downloads))
        assertSame(next, next.withProgress("missing", 32, 71))
        assertSame(next, next.withProgress("two", 8, 40))
        assertEquals(listOf(task, other), view.downloads)
    }

    @Test fun updatesToFilesStatusAndOrderStillReachTheLibrary() {
        val before = view.downloads
        assertFalse(sameDownloadContent(before, before.reversed()))
        assertFalse(sameDownloadContent(before, before.take(1)))
        assertFalse(sameDownloadContent(before, listOf(task.copy(song = song.copy(id = "new")), other)))
        for (state in DownloadStatus.entries.filterNot { it == DownloadStatus.RUNNING }) {
            val after = view.copy(downloads = listOf(task.copy(status = state), other))
            assertFalse(sameDownloadContent(before, after.downloads))
            assertSame(after, after.withProgress(task.id, 2, 10))
            assertFalse(sameDownloadContent(after.downloads, listOf(task.copy(status = state, bytes = 10), other)))
        }
    }

    @Test fun transferJournalRoundTripAndAppliesTheLatestBytes() {
        val samples = mapOf("one" to TransferSample(32, 80), "two" to TransferSample(8, 40))
        assertEquals(samples, parseTransferJournal(transferJournal(samples)))
        assertNull(parseTransferJournal("{\"format\":\"nope\"}".toByteArray()))
        val catalog = Catalog(view, tasks = listOf(
            Task(task, Selection(), "dir"),
            Task(other, Selection(), "dir"),
        ))
        val restored = catalog.withTransfers(samples)
        assertEquals(32L, restored.tasks[0].job.bytes)
        assertEquals(8L, restored.tasks[1].job.bytes)
        assertEquals(80L, restored.tasks[0].job.total)
    }

    @Test fun keysRemainCompatibleForEmptyUnicodeAndDelimitedFields() {
        for (row in listOf(song, song.copy(sourceId = "a:b", accountId = "1:2", kind = "", id = "中"))) {
            val expected = listOf(row.sourceId, row.kind, row.id, row.accountId)
                .joinToString("") { it.length.toString() + ":" + it }
            assertEquals(expected, row.key)
        }
    }
}

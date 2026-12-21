// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Download
import coda.core.DownloadStatus
import coda.core.Song
import kotlin.test.*

class DownloadSelectionTest {
    private val song = Song("p", "one", "同一首")
    private val rows = List(8) { Download("task-$it", song, DownloadStatus.COMPLETE, quality = "q$it") }

    @Test fun repeatedSongsRemainIndependentAndShiftUsesTheLiveOrder() {
        val selection = DownloadSelection()
        selection.pick(rows, 5, false)
        val next = listOf(rows[1], rows[5], rows[4], rows[2], rows[7], rows[6])
        selection.pick(next, 4, true)
        assertEquals(next.subList(1, 5), selection.ordered(next))
        assertEquals(listOf(rows[2], rows[4], rows[5], rows[7]), selection.ordered(rows))
        selection.pick(rows, 4, false)
        assertFalse(rows[4].id in selection)
        assertEquals(3, selection.size)
        selection.clear()
        selection.pick(rows, 3, true)
        assertEquals(listOf(rows[3]), selection.ordered(rows))
    }

    @Test fun pendingSortAndRemovedAnchorsDoNotReplaceAValidSelection() {
        val selection = DownloadSelection()
        selection.pick(rows, 1, false)
        selection.pick(rows, 5, false)
        selection.all(null)
        assertEquals(listOf(rows[1], rows[5]), selection.ordered(rows))
        val next = rows.filterIndexed { index, _ -> index != 5 }
        selection.retain(selection.ordered(next))
        selection.pick(next, 4, true)
        assertEquals(listOf(rows[1], rows[4]), selection.ordered(rows))
        selection.all(next)
        assertEquals(next, selection.ordered(rows))
        selection.all(emptyList())
        assertEquals(0, selection.size)
    }

    @Test fun lateCompletionCannotClearAReselectedTaskAndOnlyRemovesSuccessfulJobs() {
        val selection = DownloadSelection()
        selection.all(rows)
        val submitted = selection.snapshot()
        selection.pick(rows, 2, false)
        selection.pick(rows, 2, false)
        selection.complete(submitted, setOf(rows[1].id, rows[2].id, "unknown"))
        assertEquals(rows - rows[1], selection.ordered(rows))
        assertEquals(8, submitted.size)
        val pending = selection.snapshot()
        selection.all(rows)
        selection.complete(pending, pending.keys)
        assertEquals(rows, selection.ordered(rows))
    }

    @Test fun largeSelectionsKeepOnlyNewChoicesAcrossCompactionAndLateCompletion() {
        val jobs = List(20_000) { Download("id-$it", song, DownloadStatus.PAUSED) }
        val selection = DownloadSelection()
        selection.all(jobs)
        val original = selection.snapshot()
        val updated = (0 until 100).map { it * 143 }
        for (index in updated) {
            selection.pick(jobs, index, false)
            selection.pick(jobs, index, false)
        }
        assertEquals(jobs.size, original.size)
        assertEquals(jobs.size, selection.size)
        selection.complete(original, original.keys)
        assertEquals(updated.map { jobs[it] }, selection.ordered(jobs))
        val shown = jobs.asReversed().take(10_000)
        selection.retain(shown)
        assertEquals(updated.asReversed().filter { it >= 10_000 }.map { jobs[it] }, selection.ordered(shown))
        selection.all(shown)
        val current = selection.snapshot()
        selection.complete(current, current.keys)
        assertEquals(0, selection.size)
        assertEquals(10_000, current.size)
    }

    @Test fun downloadSelectionIsScopedToItsRouteAndClearedWithAccountData() {
        val nav = Navigation()
        assertNull(nav.route.downloadPicks)
        val jobs = listOf(Route(Page.Downloads), Route(Page.Pending))
        jobs.forEach { r -> nav.push(r); r.downloadPicks!!.all(rows) }
        nav.route.clearSelection()
        assertEquals(0, nav.route.downloadPicks!!.size)
        assertTrue(nav.pop())
        assertEquals(8, nav.route.downloadPicks!!.size)
        nav.renewAccounts()
        assertEquals(0, nav.route.downloadPicks!!.size)
    }
}

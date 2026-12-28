// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Download
import coda.core.DownloadStatus
import coda.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlin.test.*

class LibraryFilteringTest {
    private val songs = listOf(
        Song("a", "1", "Bravo", "组合", "乙", 2),
        Song("b", "1", "ALPHA", "bravo", "甲", 3),
        Song("b", "2", "alpha", "Angel", "Bravo", 1),
        Song("a", "1", "Bravo", "组合", "乙", 2),
        Song("a", "3", "无关"),
    )

    @Test fun searchAcrossFieldsAndChineseSortingKeepsBlanksLast() {
        val row = Song("a","a","春日","小林")
        val rows = listOf(row,Song("a","b","夏日","小周"))
        for (text in listOf("春日 小林"," 小林   春日 ")) assertEquals(listOf(row),rows.match(text))
        assertTrue(rows.match("春日 小周").isEmpty())
        val titles = listOf("", "林", "阿").map { Song("a",it,it) }
        assertEquals(listOf("阿","林",""),titles.filtered("",1).map { it.title })
    }

    @Test fun filteringPreservesSlotsAndDownloadIdsForEveryOrder() {
        val jobs = songs.mapIndexed { i, song -> Download("job$i", song, DownloadStatus.COMPLETE) }
        val expected = listOf(
            listOf(0, 1, 2, 3), listOf(1, 2, 0, 3), listOf(2, 1, 0, 3),
            listOf(2, 1, 0, 3), listOf(2, 0, 3, 1), listOf(3, 2, 1, 0),
        )
        expected.forEachIndexed { order, indices ->
            val matches = songs.filtered("  bRAVo ", order)
            assertEquals(indices.size, matches.size)
            indices.forEachIndexed { i, index -> assertSame(songs[index], matches[i]) }
            assertEquals(indices.map(jobs::get), filteredDownloads(jobs, "  bRAVo ", order))
        }
        assertSame(songs, songs.match("  "))
        assertSame(jobs, filteredDownloads(jobs, "", 0))
        assertTrue(songs.filtered("缺失", 1).isEmpty())
    }

    @Test fun longListReadsEachTextSortKeyOnceAndKeepsUnicodeOrdering() {
        val rows = List(10_000) { i -> Song("local", "$i", "İAbC${i * 71 % 997}") }
        var reads = 0
        val sorted = libraryRows(rows, "", 1) { reads++; it }
        assertEquals(rows.size, reads)
        assertEquals(rows.sortedBy { it.title.lowercase() }, sorted)
    }

    @Test fun cancelledRequestsStopDuringMatchingAndSorting() {
        val rows = List(4_096) { songs[it % songs.size] }
        for ((term, order) in listOf("Bravo" to 0, "" to 1, "" to 4)) {
            val job = Job()
            var reads = 0
            assertFailsWith<CancellationException> {
                libraryRows(rows, term, order, job) {
                    if (++reads == 32) job.cancel()
                    it
                }
            }
            assertTrue(reads < 40)
        }
    }

    @Test fun selectAllWhileSortingKeepsTheSelectionUntilTheSnapshotIsReady() {
        val route = Route(Page.Library)
        route.pick(songs, 2, false)
        route.selectLoadedSongs(null)
        assertEquals(mapOf(songs[2].key to songs[2]), route.selected.toMap())
        assertEquals(songs[2].key, route.selected.anchorKey)
        route.selectLoadedSongs(songs)
        assertEquals(songs.associateBy { it.key }, route.selected.toMap())
        assertNull(route.selected.anchorKey)
        route.selectLoadedSongs(emptyList())
        assertTrue(route.selected.isEmpty())
    }
}

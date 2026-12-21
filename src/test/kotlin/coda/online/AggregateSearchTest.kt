// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class AggregateSearchTest {
    @Test fun preferenceDoesNotLosePlatformKeysOrCollapseVersions() = runBlocking {
        val first = Song("a","1","离岸","甲 / 乙","海",120000,raw = """{"isrc":"US-A12-26-12345"}""")
        val match = first.copy(sourceId = "b", id = "2")
        val live = match.copy(id = "3", title = "离岸 (Live)")
        val other = first.copy(sourceId = "c", raw = """{"isrc":"US-A12-26-12346"}""")
        val groups = groupRecordings(listOf(listOf(first,first),listOf(live,match),listOf(other)),setOf("b"))
        assertEquals(3,groups.size)
        assertEquals(match, groups.first().primary)
        assertEquals(listOf(match, first),groups.first().versions)
        assertEquals(setOf(live,other),groups.drop(1).map { it.primary }.toSet())
    }

    @Test fun unequalPagesDeduplicateInRankOrderAndKeepStableTies() = runBlocking {
        val tracks = List(6) { Song("a", "$it", "歌 $it", "甲", "专辑", 90_000) }
        val mirror = tracks[3].copy(sourceId = "b", id = "early")
        val extra = tracks.first().copy(sourceId = "c", id = "late", title = "另一首")
        val groups = groupRecordings(listOf(tracks, emptyList(), listOf(mirror, mirror), listOf(extra)), setOf("b"))
        assertEquals(listOf(mirror, tracks[0], extra, tracks[1], tracks[2], tracks[4], tracks[5]), groups.map { it.primary })
        assertEquals(listOf(mirror, tracks[3]), groups.first().versions)
        assertEquals(tracks, groupRecordings(listOf(emptyList(), tracks + tracks), emptySet()).map { it.primary })
    }

    @Test fun ambiguousAndPrivateSongsNeverBorrowAnotherPlatformsRecording() = runBlocking {
        val first = Song("a", "id", "合唱", "甲 / 乙", "海", 120_000)
        val second = first.copy(id = "another")
        val hidden = first.copy(sourceId = "b", raw = """{"data":{"privateCloud":true}}""")
        val late = first.copy(sourceId = "b", id = "new")
        val groups = groupRecordings(listOf(listOf(first, second), listOf(hidden, late)), emptySet())
        assertEquals(listOf(first, hidden, second, late), groups.map { it.primary })
        assertTrue(groups.all { it.versions.size == 1 })
    }

    @Test fun aMatchBeyondTheComparisonLimitCannotMakeAnAmbiguousTitleLookUnique() = runBlocking {
        val base = Song("a", "id", "重名", "歌手", "专辑", 120_000)
        val namesakes = List(65) { i ->
            base.copy(id = "$i", artist = if (i == 0 || i == 64) base.artist else "歌手 $i")
        }
        val later = List(65) { i -> Song("b", "$i", "序曲 $i") } + base.copy(sourceId = "b")
        val groups = groupRecordings(listOf(namesakes, later), emptySet())
        assertEquals(namesakes.size + later.size, groups.size)
        assertTrue(groups.all { it.versions.size == 1 })
    }

    @Test fun cancelledSearchStopsBeforeReadingTheRestOfTheProvider() {
        var reads = 0
        assertFailsWith<CancellationException> {
            runBlocking {
                val job = coroutineContext[Job]!!
                val rows = object : AbstractList<Song>() {
                    override val size = 2000
                    override fun get(index: Int): Song {
                        if (++reads == 15) job.cancel()
                        return Song("a", "$index", "星星 $index")
                    }
                }
                groupRecordings(listOf(rows, listOf(Song("b", "id", "月亮"))), emptySet())
            }
        }
        assertTrue(reads in 15..18, "cancelled after $reads reads")
    }
}

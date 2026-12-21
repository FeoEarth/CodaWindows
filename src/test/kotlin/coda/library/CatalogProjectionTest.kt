// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.CollectionState
import coda.core.Download
import coda.core.DownloadStatus
import coda.core.Selection
import coda.core.Song
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CatalogProjectionTest {
    @Test fun missingQueueRowsNeverRescanAnIndexedLibrary() {
        var visits = 0
        val entries = object : AbstractList<Entry>() {
            override val size = 1024
            override fun get(index: Int): Entry {
                visits++
                val track = Song("local", "id-$index", "曲$index", path = "$index.wav")
                return Entry(track, "digest", 1, 1, missing = false)
            }
        }
        val snapshot = Catalog(CollectionState(), entries)
        assertEquals("8.wav", snapshot.localPath(Song("local", "id-8", "旧标题")))
        val indexed = visits
        repeat(512) { i ->
            assertEquals(null, snapshot.localPath(Song("local", "missing-$i", "无匹配")))
            assertEquals(null, snapshot.localPath(Song("local", "id-$i", "其他账号", accountId = "other")))
        }
        assertEquals(indexed, visits)
    }

    @Test fun listeningCheckpointReusesTheVisibleLibrary() {
        val songs = List(12_000) { Song("local", it.toString(), "曲$it", "歌手$it") }
        val entries = songs.map { Entry(it, "digest", 1, 1, missing = false) }
        val running = Download("job", songs[0], DownloadStatus.RUNNING, bytes = 10, total = 100)
        val catalog = Catalog(CollectionState(favorites = listOf(songs[0])), entries, listOf(Task(running, Selection(), "dir")))
        val shown = catalog.projection().copy(downloads = listOf(running.copy(bytes = 80)))
        val checkpoint = catalog.copy(events = listOf(ListeningEvent("event", songs[0], 5, 20_000, 180_000)))

        val kept = checkpoint.visibleState(catalog, shown)
        assertSame(shown, kept)
        assertSame(shown.local, kept.local)
        assertEquals(80, kept.downloads.single().bytes)

        val edited = catalog.copy(view = catalog.view.copy(favorites = listOf(songs[1])))
        val next = edited.visibleState(catalog, shown)
        assertSame(shown.local, next.local)
        assertSame(shown.downloads, next.downloads)
        assertEquals(listOf(songs[1]), next.favorites)

        val hidden = catalog.copy(entries = entries.dropLast(1))
        assertEquals(11_999, hidden.visibleState(catalog, shown).local.size)

        val fresh = measureNanoTime { repeat(40) { catalog.projection() } }
        val reused = measureNanoTime { repeat(40) { checkpoint.visibleState(catalog, shown) } }
        println("catalog-projection freshNs=$fresh reusedNs=$reused songs=12000 repeats=40")
        assertTrue(reused < fresh, "reused $reused ns, fresh $fresh ns")
        assertTrue(reused == 0L || fresh / reused >= 10, "expected reuse to skip the song copy, fresh $fresh reused $reused")
    }
}

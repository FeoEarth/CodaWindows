// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.CollectionState
import coda.core.Playlist
import coda.core.Song
import kotlin.test.*

class CoverFlowAlbumTest {
    private val track = Song("local", "a", "远山", "独唱", "精选集", albumArtist = "河岸乐队")

    private fun rows(data: CollectionState, filter: String = "") =
        libraryFlowRows(Page.Library, data, filter, 0, emptyMap(), emptyList(), emptyList(), emptyList())

    private fun albums(vararg tracks: Song) = rows(CollectionState(local = tracks.toList()))
        .values.single { it.first().index < 0 }

    @Test fun filterCanBeClearedInPlaceEvenWithUnrelatedPlaylists() {
        val data = CollectionState(local = listOf(track), playlists = listOf(Playlist("id", "旅途", listOf(track))))
        val route = Route(Page.Library).apply { filter = " xyz " }
        assertEquals("xyz", route.flowFilter)
        assertTrue(rows(data, route.flowFilter).isEmpty())
        route.clearFlowFilter()
        assertEquals("", route.filter)
        assertEquals(rows(data), rows(data, route.flowFilter))
        assertTrue(rows(data, "河岸").values.any { it.single().cover == track })
    }

    @Test fun clearingSearchPreservesSourceAndFeedIdentifiers() {
        for (page in listOf(Page.Cloud, Page.Detail)) {
            val route = Route(page).apply { filter = "source"; query = "歌手" }
            assertEquals("歌手", route.flowFilter)
            route.clearFlowFilter()
            assertEquals("", route.query)
            assertEquals("source", route.filter)
        }
    }

    @Test fun sameNamedAlbumsHaveSeparateQueuesAndStableFocus() {
        val other = track.copy(id = "b", albumArtist = "晨光合唱团")
        val cards = albums(track, other)
        assertEquals(listOf("河岸乐队", "晨光合唱团"), cards.map { it.subtitle })
        assertEquals(listOf(listOf(track), listOf(other)), cards.map { it.tracks })
        assertEquals(1, sleeveIndex(albums(other, track), 0, cards.first().identity))
    }

    @Test fun compilationCreditSurvivesSortingAndTagVariants() {
        val a = track.copy(album = " Ｍix  One ", albumArtist = "Various Artists", path = "D:/1/a")
        val b = track.copy(id = "b", artist = "客座", album = "mix one", albumArtist = " various artists ", path = "D:/2/b")
        val card = albums(a, b).single()
        assertEquals(listOf(a, b), card.tracks)
        assertEquals(card.identity, albums(b, a).single().identity)
    }

    @Test fun incompleteTagsUseTrackArtistThenDirectoryOrTrack() {
        val a = track.copy(albumArtist = null, path = "D:/1/a")
        val b = a.copy(id = "b", artist = "另一位", albumArtist = "", path = "D:/1/b")
        assertEquals(2, albums(a, b).size)
        val unknown = a.copy(artist = "")
        assertEquals(1, albums(unknown, b.copy(artist = "")).size)
        assertEquals(2, albums(unknown, unknown.copy(id = "b", path = "D:/2/b")).size)
        assertEquals(2, albums(unknown.copy(path = null), unknown.copy(id = "b", path = null)).size)
    }
}

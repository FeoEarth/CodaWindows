// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.lazy.LazyListState
import coda.core.Category
import coda.core.Entry
import coda.core.Source
import coda.core.Song
import kotlin.test.*

class SearchCatalogTest {
    private val first = Entry("a", Category.ARTIST, "x", "Artist", accountId = "user", installation = "one")
    private val second = first.copy(sourceId = "b", title = " artist ", cover = "art", installation = "two")

    @Test fun reconnectRetriesOnlyUnfinishedInitialNetworkSearchesOnce() {
        fun failure() = Request().apply {
            loading = false
            error = "连接失败"
            recovery = RequestRecovery.Network
        }
        val failed = List(4) { failure() }
        val tracks = failure().apply { page = page.copy(songs = listOf(Song("a", "1", "歌")), more = true) }
        val artists = failure().apply { page = page.copy(entries = listOf(first), more = true) }
        val others = listOf(tracks, artists, Request(), failure().apply { loading = true },
            failure().apply { recovery = RequestRecovery.Login },
            failure().apply { recovery = RequestRecovery.Permission },
            failure().apply { error = null })
        val requests = failed + others
        assertEquals(failed, requests.filter { it.initialSearchNetworkError })
        retryNetworkSearch(requests)
        retryNetworkSearch(requests)
        assertTrue(failed.all { it.loading && it.round == 1 && it.error == null && it.recovery == null })
        assertTrue(others.all { it.round == 0 })
        assertEquals("歌", tracks.page.songs.single().title)
        assertEquals(first, artists.page.entries.single())
    }

    private fun catalog(a: Entry, b: Entry) = searchCatalog(listOf(listOf(listOf(a)), listOf(listOf(b))))

    @Test fun groupsArtistsAndPreservesTheActualProviderRecords() {
        val result = catalog(first, second)
        assertEquals(listOf(second), result.cards)
        assertEquals(listOf(second, first), result.versions[second])
        assertEquals(2, catalog(first.copy(title = "歌手."), second.copy(title = "歌手.")).cards.size)
        assertEquals(2, catalog(first.copy(category = Category.PLAYLIST), second.copy(category = Category.PLAYLIST)).cards.size)
        val ambiguous = searchCatalog(listOf(listOf(listOf(first, first.copy(id = "y"))), listOf(listOf(second))))
        assertEquals(3, ambiguous.cards.size)
        assertTrue(ambiguous.versions.isEmpty())
    }

    private fun provider(entry: Entry, vararg members: String) = Source(
        entry.sourceId, entry.sourceId, "p", members.toSet(), entry.accountId, installation = entry.installation
    )

    @Test fun usableAlbumWinsOverSearchOnlyArtworkAcrossOverlappingPages() {
        val a = first.copy(category = Category.ALBUM, subtitle = "A")
        val b = second.copy(category = Category.ALBUM, subtitle = "A")
        val other = b.copy(id = "next", title = "Next")
        val pages = listOf(listOf(listOf(a), listOf(a)), listOf(listOf(other), listOf(other, b)))
        val capable = provider(a, "searchAlbums", "getAlbumDetail")
        val limited = provider(b, "searchAlbums")
        val results = searchCatalog(pages, mapOf("a" to capable, "b" to limited))
        assertEquals(listOf(a, other), results.cards)
        assertEquals(listOf(a, b), results.versions[a])
        assertEquals(CatalogAccess.Unavailable, b.catalogAccess(limited))
        assertEquals(CatalogAccess.Tracks, a.catalogAccess(capable))
        val both = searchCatalog(pages, mapOf("a" to capable, "b" to provider(b, "searchAlbums", "getAlbumDetail")))
        assertEquals(listOf(b, other), both.cards)
        assertEquals(listOf(b, a), both.versions[b])
    }

    @Test fun artistTabsWithoutSongsCanOpenButDoNotOfferPlayback() {
        val browse = provider(first, "searchArtists", "getArtistAlbums")
        val limited = provider(second, "searchArtists")
        val results = searchCatalog(listOf(listOf(listOf(first)), listOf(listOf(second))),
            mapOf("a" to browse, "b" to limited))
        assertEquals(listOf(first), results.cards)
        assertEquals(CatalogAccess.Browse, first.catalogAccess(browse))
        assertEquals(CatalogAccess.Tracks, first.catalogAccess(provider(first, "getArtistTracks")))
        assertEquals(CatalogAccess.Unavailable, first.catalogAccess(browse.copy(account = "changed")))
        assertEquals(CatalogAccess.Unavailable, first.catalogAccess(browse.copy(installation = "old")))
        assertEquals(CatalogAccess.Unavailable, second.catalogAccess(limited))
    }

    @Test fun accountLikesCannotStandInForSomeoneElsesPlaylist() {
        val mine = first.copy(category = Category.PLAYLIST, raw = """{"isLiked":true,"ownerId":"user"}""")
        val likesOnly = provider(mine, "getLikedSongs")
        assertEquals(CatalogAccess.Tracks, mine.catalogAccess(likesOnly))
        assertEquals(CatalogAccess.Unavailable, mine.copy(raw = "{}").catalogAccess(likesOnly))
        val foreign = mine.copy(raw = """{"isLiked":true,"ownerId":"other"}""")
        assertEquals(CatalogAccess.Unavailable, foreign.catalogAccess(likesOnly))
        assertEquals(CatalogAccess.Unavailable, mine.copy(raw = """{"isLiked":true,"isOwned":false}""").catalogAccess(likesOnly))
        assertEquals(CatalogAccess.Tracks, foreign.catalogAccess(provider(mine, "getPlaylistDetail", "getLikedSongs")))
    }

    @Test fun respectsAlbumEditionsCreditsAndTrackCounts() {
        val a = first.copy(category = Category.ALBUM, subtitle = "A", raw = """{"size":10}""")
        val b = second.copy(category = Category.ALBUM, subtitle = "a", raw = """{"trackCount":11}""")
        assertEquals(1, catalog(a, b).cards.size)
        assertEquals(2, catalog(a, b.copy(subtitle = "B")).cards.size)
        assertEquals(2, catalog(a, b.copy(title = "Artist (Deluxe)")).cards.size)
        assertEquals(2, catalog(a, b.copy(raw = """{"size":1}""")).cards.size)
        assertEquals(2, catalog(a.copy(subtitle = ""), b.copy(subtitle = "")).cards.size)
    }

    @Test fun routeBoundsBothCachesAndKeepsRecentEntries() {
        val route = Route(Page.Home)
        repeat(64) { route.cached[it] = Request(); route.scrolls[it] = LazyListState() }
        val recent = route.cached[0]
        val scroll = route.scrolls[0]
        route.cached[64] = Request()
        route.scrolls[64] = LazyListState()
        assertEquals(64, route.cached.size)
        assertEquals(64, route.scrolls.size)
        assertSame(recent, route.cached[0])
        assertSame(scroll, route.scrolls[0])
        assertFalse(1 in route.cached || 1 in route.scrolls)
    }

    @Test fun refreshingDropsSupersededPagesAcrossTabsWithoutLosingSearch() {
        val nav = Navigation()
        val home = nav.route
        val source = Source("a", "第一", "p", setOf("searchArtists"))
        home.cached[listOf(source, "getDailySongs", 2)] = Request()
        nav.push(Route(Page.Detail))
        val detail = nav.route
        detail.cached[listOf(2, source, "getAlbums", "")] = Request()
        nav.select(Page.Search)
        val search = SearchRequestKey(source, "词", Category.ARTIST, 2)
        nav.route.cached[search] = Request()
        nav.route.cached[listOf(source, "getShelves", 3)] = Request()
        nav.forgetRevision(2)
        assertTrue(home.cached.isEmpty() && detail.cached.isEmpty())
        assertEquals(2, nav.route.cached.size)
        assertTrue(search in nav.route.cached)
    }

    @Test fun switchingSearchKeepsBrowseCursorsAndDrillDownSharesOnlyMatchingResults() {
        val source = Source("a", "第一", "p", setOf("searchArtists"))
        val key = SearchRequestKey(source, "词", Category.ARTIST, 3)
        val parent = Route(Page.Search).apply {
            keyword = "词"
            searchVersion = 3
            cached[key] = Request()
            cached[key.copy(category = Category.SONG)] = Request()
            cached[key.copy(source = source.copy(id = "b"))] = Request()
            cached["explore"] = Request()
            scrolls["explore"] = LazyListState()
            scrolls[SearchPosition("", Category.ARTIST)] = LazyListState()
        }
        val next = parent.searchSection("a", Category.ARTIST, 0)
        assertEquals(3, next.searchVersion)
        assertSame(parent.cached[key], next.cached.values.single())
        assertTrue(next.scrolls.isEmpty())
        parent.resetSearchResults()
        assertEquals(4, parent.searchVersion)
        assertEquals("explore", parent.cached.keys.single())
        assertEquals("explore", parent.scrolls.keys.single())
    }

    @Test fun openingDailyRecommendationsKeepsTheDisplayedBatchUntilRefresh() {
        val provider = Source("a", "第一", "p", setOf("getDailySongs"))
        val loaded = Request()
        val detail = recommendationDetail(provider, "getDailySongs", 1, loaded)
        assertSame(loaded, detail.cached[listOf(1, provider, detail.member, "")])
        assertNull(detail.cached[listOf(2, provider, detail.member, "")])
        assertNull(detail.cached[listOf(1, provider.copy(account = "other"), detail.member, "")])
    }

    @Test fun homeKeepsOrderAndPartialOverlapButSkipsRepeatedShelves() {
        fun song(id: Int) = Song("a", "$id", "歌$id", artist = "A / B / C$id")
        val shelves = HomeSongShelves()
        val daily = (1..4).map(::song)
        assertEquals(daily, shelves.include(daily))
        assertTrue(shelves.include((3..6).map(::song)).isEmpty())
        val partiallyShared = (4..6).map(::song)
        assertEquals(partiallyShared, shelves.include(partiallyShared + song(5)))
        assertEquals("A、B、C1、C2、C3、C4", featuredArtists(daily))
        assertEquals("A、B、C1、C2、C3、C4以及其他", featuredArtists(daily + song(5)))
    }

    @Test fun personalModulesRequireAnAccountEvenWithGuestBrowsingEnabled() {
        val guest = Source("a", "第一", "p", setOf("getDailySongs", "getRadarPlaylists"))
        val active = guest.copy(account = "me")
        assertEquals(HomeAction.None, homeAction(listOf(guest), emptyList()))
        assertEquals(HomeAction.Participate, homeAction(listOf(active), emptyList()))
    }
}

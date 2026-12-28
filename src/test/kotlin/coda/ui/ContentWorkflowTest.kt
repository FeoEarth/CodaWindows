// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.*
import coda.library.Catalog
import kotlin.test.*

class ContentWorkflowTest {
    @Test fun aBackupWithPendingLocalSongsCannotReplaceTheQueueOrChangeTheClickedOccurrence() {
        val pending = Song("local", "same", "待匹配")
        val other = Song("music", "same", "远端", accountId = "one")
        val linked = Song("local", "file", "本地", path = "C:/Music/song.wav")
        val data = Catalog(CollectionState())
        val songs = listOf(other, pending, linked, pending, other, pending)
        assertEquals(listOf(other, linked, other), data.playableRows(songs).songs)
        assertEquals(2, data.playableRows(songs, 4).start)
        assertEquals(1, data.playableRows(songs, 2).start)
        assertTrue(data.playableRows(songs, 1).songs.isEmpty())
        assertTrue(data.playableRows(listOf(pending)).songs.isEmpty())
        assertEquals(listOf(other), data.playableRows(listOf(pending, other)).songs)
        assertTrue(data.playableRows(songs, songs.size).songs.isEmpty())
        val available = listOf(linked, other, linked)
        assertSame(available, data.playableRows(available, 2).songs)
    }

    @Test fun anOlderSelectionUsesTheNewCatalogLinkWithoutReadingTheFileOnTheUiThread() {
        val pending = Song("local", "stored", "已重新扫描")
        val scanned = pending.copy(path = "C:/Music/test.wav")
        val entry = coda.library.Entry(scanned, "digest", 100, 20, missing = false)
        val rows = listOf(pending)
        val data = Catalog(CollectionState(), entries = listOf(entry))
        assertSame(rows, data.playableRows(rows).songs)
        assertTrue(data.copy(entries = listOf(entry.copy(missing = true))).playableRows(rows).songs.isEmpty())
    }

    @Test fun desktopCanLoadSearchAndBrowsePages() {
        // Compose inlining can leave a non-local return marker in the output
        // even when Kotlin compilation succeeds. Verify the actual JVM classes.
        for (page in listOf("Explore", "Home", "App", "CoverFlow", "Player", "Details")) {
            Class.forName("coda.ui.${page}Kt", false, javaClass.classLoader)
        }
    }

    @Test fun directArtistAndAlbumRoutesKeepCatalogOwner() {
        val src = Source("s", "测试", "p", setOf("getAlbumDetail", "getArtistTracks"), "a", installation = "v")
        val song = Song("s", "t", "曲目", accountId = "a", installation = "v",
            raw = """{"album":{"id":"ab","name":"合辑"},"artists":[{"id":1},{"id":2},{"id":1}]}""")
        val links = song.relations(src)
        assertEquals(listOf("ab", "1", "2"), links.map { it.id })
        assertTrue(links.all { it.accountId == "a" && it.installation == "v" })
        assertTrue(song.relations(src.copy(account = "b")).isEmpty())
        assertTrue(song.relations(src.copy(installation = "next")).isEmpty())
        assertTrue(song.relations(src.copy(members = emptySet())).isEmpty())
    }

    @Test fun placeholderIdsDoNotStealThePlayAction() {
        val source = Source("s", "测试", "p", setOf("getAlbumDetail", "getArtistTracks"), installation = "v")
        val song = Song("s", "track", "曲目", installation = "v",
            raw = """{"album":{"id":0,"name":"未知专辑"},"artists":[{"id":" 0 "},{"id":" "},{"id":"12","name":"歌手"}]}""")
        assertEquals(listOf("12"), song.relations(source).map { it.id })
    }

    @Test fun featuredSlotsKeepTheirPositionsAcrossPlatforms() {
        val a = listOf("daily-a", null, "radio-a")
        val b = listOf(null, "list-b")
        assertEquals(listOf("daily-a", null, null, "list-b", "radio-a"), interleave(listOf(a, b)))
        assertTrue(interleave(emptyList<List<String>>()).isEmpty())
    }

    @Test fun exploreAlternatesSourcesWithoutMovingEarlierRounds() {
        fun e(source: String, id: Int) = Entry(source, Category.PLAYLIST, id.toString(), "歌单")
        val first = listOf(listOf(e("a", 1), e("a", 2)), listOf(e("a", 3)))
        val second = listOf(listOf(e("b", 1)), listOf(e("b", 1), e("b", 2)))
        assertEquals(listOf(e("a", 1), e("b", 1), e("a", 2), e("a", 3), e("b", 2)),
            mixedShelves(listOf(first, second)))
    }

    @Test fun shortcutsKeepExtrasInMenuAtIntermediateWidths() {
        assertEquals(ShortcutLayout.Full, shortcutLayout(680f, 316f, 680f))
        assertEquals(ShortcutLayout.Main, shortcutLayout(316f, 316f, 680f))
        assertEquals(ShortcutLayout.Icons, shortcutLayout(215f, 316f, 680f))
        assertEquals(ShortcutLayout.Menu, shortcutLayout(167f, 316f, 680f))
    }

    @Test fun coverPerspectiveMatchesTheOriginalProjectionAtEveryDensity() {
        for (dpi in listOf(1f, 1.25f, 1.5f, 2f)) {
            val scene = CoverFlowGeometry(1200 * dpi, 720 * dpi, dpi)
            val right = scene.pose(1f)
            assertEquals(.24f, scene.side / (right.cameraDistance * 72f), .001f)
            assertEquals(-66f, right.rotationY)
            assertEquals(-right.rotationY, scene.pose(-1f).rotationY)
        }
    }

    @Test fun coverFlowCapsTheCenterInLogicalPixels() {
        assertEquals(400f, CoverFlowGeometry(1800f, 1100f).side)
        assertEquals(800f, CoverFlowGeometry(3600f, 2200f, 2f).side)
        assertEquals(138f, CoverFlowGeometry(300f, 440f).side)
    }

    @Test fun downloadedTierNeverUsesPlaybackPinsOrOtherPlatforms() {
        val song = Song("native", "track", "曲目")
        val a = Tier(Selection("standard", "native"), "标准")
        val b = Tier(Selection("lossless", "other"), "无损")
        val c = Tier(Selection("lossless", "native", "playback"), "无损")
        assertEquals(listOf(a), downloadChoices(song, listOf(a, b, c, a)))
        val restricted = a.copy(restriction = "未授权")
        assertNull(defaultDownloadChoice(listOf(restricted), "standard"))
        assertEquals(a, defaultDownloadChoice(listOf(restricted, a), "standard"))
    }

    @Test fun libraryShowsLikesThenOwnedThenSavedPlaylists() {
        val saved = Entry("p", Category.PLAYLIST, "1", "收藏", accountId = "user")
        val own = saved.copy(id = "2", raw = """{"ownerId":"user"}""")
        val liked = saved.copy(id = "3", raw = """{"isLiked":true}""")
        assertEquals(listOf(liked, own, saved), libraryOrder(listOf(saved, own, liked)))
    }

    @Test fun clearingSelectionResetsShiftClick() {
        val page = Route(Page.Library)
        val songs = (0..5).map { Song("local", "$it", "歌曲") }
        page.pick(songs, 0, false)
        page.selected.clear()
        page.pick(songs, 4, true)
        assertEquals(setOf(songs[4].key), page.selected.keys.toSet())
    }

    @Test fun exploreCategoryPreservesTheSourceAndReturnsToTheShelf() {
        val nav = Navigation()
        nav.select(Page.Search)
        val parent = nav.route
        parent.platform = "source"
        parent.tab = "华语"
        nav.push(parent.exploreCategory("华语"))
        assertTrue(nav.canPop)
        assertEquals("source", nav.route.platform)
        assertEquals("华语", nav.route.filter)
        assertNotSame(parent.scroll, nav.route.scroll)
        assertTrue(nav.pop())
        assertSame(parent, nav.route)
        nav.push(parent.exploreCategory("华语"))
        nav.select(Page.Search, reset = true)
        assertSame(parent, nav.route)
        assertFalse(nav.canPop)
    }

    @Test fun artistSectionSharesLoadedPagesButNotSelectionOrScroll() {
        val nav = Navigation()
        val entry = Entry("provider", Category.ARTIST, "1", "歌手", accountId = "me", installation = "v")
        val artist = Route(Page.Detail, entry.sourceId, entry = entry)
        val loaded = Request()
        artist.cached["albums"] = loaded
        artist.query = "词"
        artist.pick(listOf(Song("provider", "2", "歌词")), 0, false)
        nav.push(artist)
        nav.push(artist.artistSection("getArtistAlbums"))
        assertSame(entry, nav.route.entry)
        assertSame(loaded, nav.route.cached["albums"])
        assertEquals("getArtistAlbums", nav.route.tab)
        assertNotSame(artist.scroll, nav.route.scroll)
        assertTrue(nav.route.selected.isEmpty())
        assertEquals("", nav.route.query)
        assertTrue(nav.pop())
        assertSame(artist, nav.route)
        assertEquals(1, nav.route.selected.size)
        assertEquals("词", artist.artistSection("getArtistTracks").query)
    }

    @Test fun aRepeatedBatchStopsAutoPagingWithoutChangingPlaylistRows() {
        val first = Song("a", "1", "歌曲")
        val page = coda.core.Page(songs = listOf(first, first), more = true)
        assertFalse(page.advancesShelf(page.copy(songs = listOf(first.copy(title = "新标题")))))
        assertTrue(page.advancesShelf(page.copy(songs = listOf(first, first.copy(id = "2")))))
        assertFalse(page.advancesShelf(page.copy(songs = listOf(first.copy(id = "2")), more = false)))
        assertEquals(2, page.songs.size)
    }

    @Test fun pagingChecksCategoryAndStopsScanningOnceAllIncomingKeysWereSeen() {
        val first = Song("a", "1", "歌曲")
        val album = Entry("a", Category.ALBUM, "1", "专辑")
        val previous = object : AbstractList<Song>() {
            override val size = 20_000
            override fun get(index: Int) = if (index == 0) first else error("already found all incoming keys")
        }
        val page = coda.core.Page(songs = previous, entries = listOf(album))
        val repeated = coda.core.Page(songs = listOf(first, first), entries = listOf(album), more = true)
        assertFalse(page.advancesShelf(repeated))
        assertTrue(page.advancesShelf(repeated.copy(entries = listOf(album, album.copy(category = Category.ARTIST)))))
    }
}

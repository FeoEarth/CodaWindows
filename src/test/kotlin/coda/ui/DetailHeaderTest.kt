// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.unit.dp
import coda.core.Category
import coda.core.Entry
import coda.core.Song
import kotlin.test.*
import coda.online.resolvedHeader
import org.json.JSONObject

class DetailHeaderTest {
    @Test fun coverAndPrimaryActionsFitTheTwoTimesDpiClient() {
        assertEquals(112f, detailArtworkSize(320f))
        assertEquals(240f, detailArtworkSize(1050f))
        assertEquals(210f, detailArtworkSize(700f), .01f)
        for (width in 480..1440) {
            val side = detailArtworkSize(width.toFloat())
            assertTrue(side + (if (width < 700) 16 else 24) + 328 <= width)
        }
    }

    @Test fun headerUsesPluginFieldsWithoutChangingAccountOrPluginRouting() {
        val album = Entry("store", Category.ALBUM, "42", "A", raw = """{"data":{"route":7}}""", accountId = "me")
        val result = JSONObject("""{"album":{"id":"42","artist":{"name":"Duo"},"releaseDate":1717200000000,
            "trackCount":7,"accountId":"other","data":{},"coverUrl":"https://example.org/art"}}""")
        val read = album.resolvedHeader(result)
        assertEquals("Duo", read.subtitle)
        assertEquals("me", read.accountId)
        assertEquals(7, JSONObject(read.raw).getJSONObject("data").getInt("route"))
        assertTrue(detailMetadata(read, emptyList(), false).startsWith("7 首歌曲 · 2024-"))
        assertFailsWith<IllegalArgumentException> { album.copy(id = "43").resolvedHeader(result) }
        val artist = album.copy(category = Category.ARTIST).resolvedHeader(
            JSONObject("""{"artist":{"id":42,"songCount":11,"albumCount":2}}"""))
        assertEquals("11 首歌曲 · 2 张专辑", detailMetadata(artist, emptyList(), false))
    }

    @Test fun totalsAreNotInferredFromPartialResults() {
        val tracks = listOf(Song("local", "1", "A", durationMs = 240000))
        val album = Entry("source", Category.ALBUM, "2", "B")
        assertEquals("1 首歌曲 · 4 分钟", detailMetadata(album, tracks, false))
        assertEquals("已载入 1 首歌曲", detailMetadata(album, tracks, true))
        assertEquals("12 首歌曲", detailMetadata(album.copy(raw = """{"trackCount":12}"""), tracks, true))
        assertEquals("1 首歌曲", detailMetadata(album, tracks.map { it.copy(durationMs = 0) }, false))
        assertEquals("0 首歌曲", detailMetadata(null, emptyList(), false))
    }

    @Test fun playlistShowsActualLoadedCountWhenAnOlderSummaryListsMoreTracks() {
        val playlist = Entry("source", Category.PLAYLIST, "42", "喜欢",
            raw = """{"isLiked":true,"trackCount":856,"playCount":6672}""")
        val tracks = List(852) { Song("source", it.toString(), "曲目") }
        assertEquals("已载入 852 首歌曲 · 6672 次播放", detailMetadata(playlist, tracks, false))
        assertEquals("856 首歌曲 · 6672 次播放", detailMetadata(playlist, tracks, true))
    }

    @Test fun artistStatsRequireActualProviderFields() {
        val entry = Entry("source", Category.ARTIST, "3", "Artist", raw = """{"musicSize":262,"albumSize":75}""")
        assertEquals("262 首歌曲 · 75 张专辑", detailMetadata(entry, emptyList(), false))
        assertEquals("", detailMetadata(entry.copy(raw = "{}"), emptyList(), false))
    }

    @Test fun fixedPaneUsesRightColumnWidthForGridBreakpoint() {
        assertEquals(0f, CollectionLayout(760f, true, true).sidebar)
        assertEquals(0f, CollectionLayout(1100f, false, false).sidebar)
        assertEquals(312f, CollectionLayout(900f, true, false).sidebar)
        assertEquals(352f, CollectionLayout(1100f, true, false).sidebar)
        assertEquals(384f, CollectionLayout(1440f, true, false).sidebar)
        assertEquals(1, CollectionLayout(1000f, true, false).columns)
        assertEquals(2, CollectionLayout(1100f, true, false).columns)
        for (width in 744..1920) {
            val layout = CollectionLayout(width.toFloat(), true, false)
            assertTrue(layout.sidebar in 312f..384f)
            assertEquals(if (width - layout.sidebar < 700) 1 else 2, layout.columns)
        }
    }

    @Test fun paneArtworkReservesMetadataSearchAndControls() {
        assertEquals(112f, paneArtworkSize(272f, 220f, true))
        assertEquals(208f, paneArtworkSize(272f, 512f, true))
        assertEquals(234f, paneArtworkSize(272f, 512f, false))
        assertEquals(280f, paneArtworkSize(344f, 820f, true))
    }

    @Test fun tallPanesKeepTheArtworkAndActionsNearTheSearchField() {
        for (search in listOf(false, true)) {
            val header = paneHeaderHeight(800.dp, 280.dp, search)
            assertEquals(header, paneHeaderHeight(2160.dp, 280.dp, search))
            assertTrue(header in 460.dp..540.dp)
            assertEquals(0.dp, paneHeaderHeight(16.dp, 112.dp, search))
        }
        assertEquals(404.dp, paneHeaderHeight(480.dp, 176.dp, true))
        assertEquals(448.dp, paneHeaderHeight(480.dp, 228.dp, false))
    }

    @Test fun malformedRawMetadataDoesNotCrashUiHelpers() {
        val broken = Entry("source", Category.PLAYLIST, "9", "Broken", raw = "{not-json", accountId = "acc")
        val second = Entry("source", Category.PLAYLIST, "10", "Ok", raw = """{"isLiked":true}""", accountId = "acc")
        assertNull(broken.raw.jsonObjectOrNull())
        assertEquals(listOf(second, broken), libraryOrder(listOf(broken, second)))
        assertEquals("", detailMetadata(broken, emptyList(), false))
        assertTrue(playlistChanges(broken, coda.core.Source("source", "Source", "source", emptySet(), account = "acc")).isEmpty())
    }
}

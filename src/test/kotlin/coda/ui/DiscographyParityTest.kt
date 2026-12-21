// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.*
import coda.online.resolvedHeader
import org.json.JSONObject
import kotlin.test.*

class DiscographyParityTest {
    private val source = Source("catalog", "平台", "plugin", setOf("getArtistAlbums"), "me", installation = "v1")
    private val album = Entry(source.id, Category.ALBUM, "record", "专辑", accountId = "me", installation = "v1")
    private val track = Song(source.id, "a", "曲目", artist = "小山", accountId = "me", installation = "v1",
        raw = """{"artists":[{"id":34,"name":"小山"}]}""")

    @Test fun releaseTypeWinsOverInferredTrackCount() {
        assertTrue(album.copy(raw = """{"releaseType":"EP","trackCount":4}""").isSingleRelease())
        assertTrue(album.copy(raw = """{"subType":"单曲"}""").isSingleRelease())
        assertFalse(album.copy(raw = """{"releaseType":"Album","trackCount":1}""").isSingleRelease())
        assertTrue(album.copy(raw = """{"trackCount":1}""").isSingleRelease())
        assertFalse(album.isSingleRelease())
        assertEquals(albumsTab, singlesTab.catalogMember())
        assertEquals(albumsTab, albumsTab.catalogMember())
        assertEquals("getArtistTracks", "getArtistTracks".catalogMember())
    }

    @Test fun albumCreditPreservesHostIdentityAndRejectsStaleAccounts() {
        val credited = album.copy(raw = """{"artists":[{"id":"real","name":"乐组","accountId":"other","sourceId":"foreign"}]}""")
        val target = assertNotNull(credited.creditedArtist(source, listOf(track), false))
        assertEquals("real", target.id)
        assertEquals("me", target.accountId)
        assertEquals("catalog", target.sourceId)
        assertEquals("v1", target.installation)
        assertNull(credited.creditedArtist(source.copy(account = "other"), emptyList(), true))
        assertNull(credited.creditedArtist(source.copy(installation = "v2"), emptyList(), true))
        assertNull(credited.creditedArtist(source.copy(members = emptySet()), emptyList(), true))
    }

    @Test fun verifiedAlbumDetailsReplaceMissingOrStaleSummaryArtistIds() {
        val stale = album.copy(raw = """{"artists":[{"id":"old","name":"旧人"}],"data":{"route":1}}""")
        val detail = JSONObject("""{"album":{"id":"record","artist":{"id":"new","name":"乐组",
            "accountId":"other","sourceId":"foreign","data":{"route":3}},"data":{"route":2}}}""")
        for (summary in listOf(album, stale)) {
            val resolved = summary.resolvedHeader(detail)
            val artist = assertNotNull(resolved.creditedArtist(source, listOf(track), true))
            assertEquals("new", artist.id)
            assertEquals("乐组", artist.title)
            assertEquals("catalog", artist.sourceId)
            assertEquals("me", artist.accountId)
            assertEquals("v1", artist.installation)
            assertEquals(3, JSONObject(artist.raw).getJSONObject("data").getInt("route"))
            if (summary == stale) assertEquals(1, JSONObject(resolved.raw).getJSONObject("data").getInt("route"))
        }
        val changed = stale.resolvedHeader(JSONObject("""{"album":{"artists":[{"name":"新人"}]}}"""))
        assertNull(changed.creditedArtist(source, listOf(track), true))
        val reversed = album.copy(raw = """{"artist":{"id":"old","name":"旧人"}}""")
            .resolvedHeader(JSONObject("""{"album":{"artists":[{"id":"new","name":"乐组"}]}}"""))
        assertEquals("new", reversed.creditedArtist(source, listOf(track), true)?.id)
    }

    @Test fun invalidArtistIdentifiersNeverCreateDestinations() {
        for (credit in listOf("""{"id":0,"name":"小山"}""", """{"id":" ","name":"小山"}""", """{"id":"5","name":" "}""")) {
            val item = album.copy(raw = """{"artist":$credit}""")
            assertNull(item.creditedArtist(source, emptyList(), false))
            val song = track.copy(raw = """{"artists":[$credit]}""")
            assertNull(item.creditedArtist(source, listOf(song), true))
        }
    }

    @Test fun currentAlbumCannotBeReopenedFromItsOwnTracks() {
        val route = Route(Page.Detail, source.id, entry = album)
        route.resolvedEntry = album.copy(title = "完整专辑名")
        assertTrue(route.isCurrentEntry(album.copy(cover = "new")))
        assertFalse(route.isCurrentEntry(album.copy(category = Category.ARTIST)))
        assertFalse(route.isCurrentEntry(album.copy(id = "other")))
        assertFalse(route.isCurrentEntry(album.copy(installation = "v2")))
        assertFalse(route.isCurrentEntry(album.copy(accountId = "other")))
    }

    @Test fun neverTreatTheFirstTrackOfACompilationAsTheAlbumArtist() {
        val songs = listOf(track, track.copy(id = "b", artist = "其他歌手"))
        assertNull(album.creditedArtist(source, songs, true))
        assertNull(album.creditedArtist(source, listOf(track), false))
        assertNull(album.copy(raw = """{"trackCount":3}""").creditedArtist(source, listOf(track), true))
        assertEquals("34", album.copy(subtitle = "小山").creditedArtist(source, songs, true)?.id)
        assertEquals("34", album.creditedArtist(source, listOf(track), true)?.id)
    }

    @Test fun playlistOrderReversesLoadedRowsWithoutSortingBySongId() {
        val songs = listOf(track, track.copy(id = "z", title = "另一首"), track.copy(id = "m"))
        assertEquals(listOf("m", "a"), songs.filtered("曲目", 5).map { it.id })
        assertEquals(listOf("a", "z", "m"), songs.filtered("", 0).map { it.id })
        assertEquals("3 首歌曲 · 92 次播放", detailMetadata(album.copy(category = Category.PLAYLIST,
            raw = """{"trackCount":3,"playCount":92}"""), songs, false))
        assertEquals("1 首歌曲 · 1 小时 5 分钟", detailMetadata(album, listOf(track.copy(durationMs = 3900000)), false))
    }
}

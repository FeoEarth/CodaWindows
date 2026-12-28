// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Category
import coda.core.Entry
import coda.core.Page as Results
import coda.core.Song
import coda.core.Source
import coda.online.CatalogCursors
import coda.online.homeFeedPage
import java.util.prefs.Preferences
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class HomeAndPlaylistTest {
    private fun list(id: String, provider: String = "p", user: String = "me") =
        Entry(provider, Category.PLAYLIST, id, "歌单", accountId = user)

    @Test fun emptyHomeUsesOnlyCapabilitiesTheCurrentGuestCanReach() {
        val search = Source("s", "示例", "p", setOf("searchSongs"))
        val feed = search.copy(members = setOf("getHomeFeed"))
        val private = search.copy(members = setOf("getPersonalFm"))
        assertEquals(HomeAction.Plugins, homeAction(listOf(search.copy(matchOnly = true)), emptyList()))
        assertEquals(HomeAction.Search, homeAction(listOf(search), emptyList()))
        assertEquals(HomeAction.None, homeAction(listOf(private), emptyList()))
        assertEquals(HomeAction.Participate, homeAction(listOf(feed, search), emptyList()))
        assertEquals(HomeAction.None, homeAction(listOf(feed), listOf(feed)))
    }

    @Test fun declaredHomeSlotsPreserveLayoutVisibilityAndGoodSiblings() {
        val schema = listOf(
            JSONObject("""{"slot":"private","layout":"songs","requiresLogin":true}"""),
            JSONObject("""{"slot":"mix","title":"本周歌单","layout":"playlists"}"""),
            JSONObject("""{"slot":"bad","title":"加载失败","layout":"songs"}"""),
            JSONObject("""{"slot":"tracks","title":"歌单推荐","layout":"songs"}"""),
            JSONObject("""{"slot":"optional","optional":true}"""))
        val feed = JSONObject("""{"private":[{"id":7}],"mix":{"items":[{"id":8}]},"bad":false,"tracks":[{"id":9,"trackCount":3}]}""")
        val guest = homeFeedPage("p", "", schema, feed)
        assertEquals(listOf("本周歌单","歌单推荐"), guest.homeBlocks.map { it.title })
        assertEquals("8", guest.entries.single().id)
        assertEquals("9", guest.songs.single().id)
        assertTrue(guest.description.contains("加载失败"))
        val signed = homeFeedPage("p", "me", schema, feed, "private")
        assertEquals("me", signed.songs.single().accountId)
        assertEquals("7", signed.songs.single().id)
    }

    @Test fun independentShelvesAdvanceOnlyOnAcceptedPages() = runBlocking {
        val home = Request()
        val explore = Request()
        suspend fun Request.fetch(expected: String?, next: String, id: String, cancelRead: Boolean = false) {
            loadPage { offset ->
                val cursors = requireNotNull(currentCoroutineContext()[CatalogCursors]).values
                assertEquals(expected, cursors.put("sameProviderAndCategory", next))
                assertEquals(if (expected == null) 0 else 1, offset)
                if (cancelRead) currentCoroutineContext().cancel()
                Results(entries = listOf(list(id)), more = true)
            }
        }
        home.fetch(null, "100", "a")
        explore.fetch(null, "200", "b")
        assertFailsWith<IllegalStateException> { home.fetch("100", "300", "a") }
        launch { explore.fetch("200", "400", "c", cancelRead = true) }.join()
        home.fetch("100", "500", "d")
        explore.fetch("200", "600", "e")
        assertEquals(listOf("a", "d"), home.page.entries.map { it.id })
        assertEquals(listOf("b", "e"), explore.page.entries.map { it.id })
    }

    @Test fun cyclingPlaylistPagesDoNotAppendAgainOrAdvanceOffset() = runBlocking {
        val request = Request()
        val first = Results(entries = listOf(list("a")), more = true)
        request.loadPage { first }
        request.loadPage { Results(entries = listOf(list("b")), more = true) }
        assertFailsWith<IllegalStateException> { request.loadPage { first } }
        request.loadPage { offset ->
            assertEquals(2, offset)
            Results(entries = listOf(list("c")))
        }
        assertEquals(listOf("a", "b", "c"), request.page.entries.map { it.id })
    }

    @Test fun directPlaylistPlaybackPreservesRepeatedSlotsInTheReturnedOrder() = runBlocking {
        val pages = EntryPages(list("a"))
        val first = Song("p","37","第三十七首",accountId = "me")
        val songs = listOf(first, first.copy(id = "9"), first)
        assertEquals(songs, pages.next { Results(songs = songs) })
        assertEquals(3, pages.offset)
        assertFalse(pages.more)
    }

    @Test fun playbackConsumesRawOffsetsAndStopsOnRepeatedOrForeignPages() = runBlocking {
        val pages = EntryPages(list("a"))
        fun song(id: String) = Song("p",id,"曲目",accountId = "me")
        pages.next { Results(songs = listOf(song("1"),song("2")), more = true) }
        assertEquals(listOf(song("3")), pages.next {
            assertEquals(2, it)
            Results(songs = listOf(song("2"),song("3")), more = true)
        })
        assertEquals(4, pages.offset)
        assertFails { pages.next { Results(songs = listOf(song("2")), more = true) } }
        assertFails { pages.next { Results(songs = listOf(song("4").copy(accountId = "other"))) } }
        Unit
    }

    @Test fun playlistOrderSeparatesProvidersAccountsAndUnplacedLists() {
        val one = list("same")
        val two = list("same", "other")
        val three = list("same", user = "other")
        assertEquals(listOf(three, two, one), applyPlaylistOrder(
            listOf(one, two, three, one), listOf(two.orderKey, one.orderKey)))
    }

    @Test fun playlistOrderRoundTripsMoreThanOnePreferenceValue() {
        val prefs = Preferences.userRoot().node("coda-test-" + UUID.randomUUID())
        try {
            val keys = (1..650).map { list("playlist:\n$it").orderKey }
            savePlaylistOrder(prefs, keys)
            assertEquals(keys, readPlaylistOrder(prefs))
            savePlaylistOrder(prefs, emptyList())
            assertTrue(readPlaylistOrder(prefs).isEmpty())
        } finally { prefs.removeNode() }
    }

    @Test fun libraryOrderFastPathSeparatesLikedEditableAndOtherEntries() {
        val other = Entry("p", Category.PLAYLIST, "rest", "普通", accountId = "me", raw = "{not-json-without-key}")
        val mine = Entry("p", Category.PLAYLIST, "mine", "我的", accountId = "me", raw = """{"isOwned":true}""")
        val liked = Entry("p", Category.PLAYLIST, "liked", "喜欢", accountId = "me", raw = """{"isLiked":true}""")
        val ordered = libraryOrder(listOf(other, mine, liked))
        assertEquals(listOf("liked", "mine", "rest"), ordered.map { it.id })
    }
}

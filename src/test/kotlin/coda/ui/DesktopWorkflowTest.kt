// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.*
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

class DesktopWorkflowTest {
    private val prefs = Preferences.userRoot().node("/coda-test/" + UUID.randomUUID())
    @AfterTest fun clean() { prefs.removeNode() }
    private val source = Source("site","音乐","owner",setOf("searchSongs"))

    @Test fun lyricsOpenOnTheDesktopByDefaultAndRestoreTheLegacyWindowFlag() {
        val display = LyricDisplay(prefs)
        assertNull(display.active)
        assertEquals(Command.Overlay,display.mode.command)
        display.set(display.mode,true)
        assertEquals(LyricMode.Desktop,display.active)
        assertTrue(prefs.getBoolean("ui.overlay",false))
        assertEquals(LyricMode.Desktop,LyricDisplay(prefs).active)
        display.set(LyricMode.Desktop,false)
        assertNull(LyricDisplay(prefs).active)
        assertEquals(LyricMode.Desktop,display.mode)
    }

    @Test fun lyricsRememberTheSidebarWithoutOpeningItOverTheNextSession() {
        prefs.putBoolean("ui.overlay",true)
        val display = LyricDisplay(prefs)
        display.set(LyricMode.Sidebar,true)
        assertEquals(LyricMode.Sidebar,display.active)
        assertFalse(prefs.getBoolean("ui.overlay",true))
        val restarted = LyricDisplay(prefs)
        assertNull(restarted.active)
        assertEquals(Command.Lyrics,restarted.mode.command)
        restarted.set(restarted.mode,true)
        assertEquals(LyricMode.Sidebar,restarted.active)
        restarted.set(restarted.mode,false)
        assertNull(restarted.active)
        assertEquals(LyricMode.Sidebar,LyricDisplay(prefs).mode)
    }

    @Test fun switchingLyricsIgnoresLateCloseEventsForTheOtherView() {
        var changes = 0
        val display = LyricDisplay(prefs) { changes++ }
        for (target in listOf(LyricMode.Sidebar,LyricMode.Desktop,LyricMode.Sidebar)) {
            val previous = display.mode
            display.set(target,true)
            display.set(previous,false)
            display.set(target,true)
            assertEquals(target,display.active)
            assertEquals(target == LyricMode.Desktop,prefs.getBoolean("ui.overlay",false))
            display.set(target,false)
            display.set(previous,false)
            assertNull(display.active)
            assertEquals(target,display.mode)
        }
        assertEquals(6,changes)
    }

    @Test fun aDesktopWindowReenabledByAnOlderAppWinsOverTheLastSidebarPreference() {
        LyricDisplay(prefs).set(LyricMode.Sidebar,true)
        prefs.putBoolean("ui.overlay",true)
        val restored = LyricDisplay(prefs)
        assertEquals(LyricMode.Desktop,restored.active)
        restored.set(LyricMode.Desktop,false)
        assertEquals(LyricMode.Desktop,LyricDisplay(prefs).mode)
    }

    @Test fun popoversFollowTheTriggerAndStayInTheWindow() {
        val panel = PopoverPosition(edge = 6, above = true)
        val available = IntSize(488, 340)
        fun location(x: Int, y: Int, size: IntSize) = panel.calculatePosition(
            IntRect(x, y, x + 32, y + 32), available, LayoutDirection.Ltr, size)
        assertEquals(IntOffset(379, 160), location(384, 300, IntSize(42, 134)))
        assertEquals(IntOffset(6, 52), location(12, 14, IntSize(290, 160)))
        assertEquals(IntOffset(192, 6), location(445, 130, IntSize(290, 313)))
        assertEquals(IntOffset(6, 21), location(12, 14, IntSize(290, 313)))
        assertEquals(IntOffset.Zero, location(0, 0, available))
    }

    @Test fun guestAccountAndMatchingHaveDifferentDefaults() {
        val selection = AggregatePreferences(prefs)
        val member = source.copy(account = "one")
        assertTrue(selection.includes(member))
        assertFalse(selection.includes(source))
        assertTrue(selection.enabled(source))
        selection.set(source.id,guest = true,enabled = true)
        assertTrue(AggregatePreferences(prefs).includes(source))
        selection.set(source.id,guest = false,enabled = false)
        assertFalse(AggregatePreferences(prefs).includes(member))
        assertFalse(selection.enabled(member))
        selection.set(source.id,guest = false,enabled = true)
        assertFalse(selection.includes(member.copy(matchOnly = true)))
        val accounts = listOf(Account(source.id,"one","听众",null),Account(source.id,"two","另一个人",null))
        assertEquals(listOf(true,false), cards(listOf(member),accounts).map { it.current })
        assertTrue(cards(listOf(source),accounts).single { it.current }.account == null)
    }

    @Test fun replacementEvenOfAGuestSourceExpiresOldRequests() {
        val original = PlatformState(listOf(source.copy(installation = "one")))
        val session = AccountSelection(original)
        assertTrue(session.accepts(PlatformState()))
        assertFalse(session.accepts(PlatformState(listOf(source.copy(installation = "two")))))
        val signed = source.copy(account = "same")
        assertFalse(AccountSelection(PlatformState(listOf(signed)))
            .accepts(PlatformState(listOf(signed.copy(pluginId = "replacement")))))
    }

    @Test fun loginChangesParticipationOnlyForTheNewIdentity() {
        val prior = PlatformState(listOf(source,source.copy(id = "b",account = "old")))
        val session = AccountSelection(prior)
        val changed = PlatformState(listOf(source.copy(account = "new")))
        assertFalse(session.accepts(changed))
        assertEquals(setOf(source.id),session.activated(changed))
    }

    @Test fun accountChangeKeepsSafeStackAndQueryButDiscardsRemoteContent() {
        val nav = Navigation()
        nav.select(Page.Search)
        val search = nav.route
        search.query = "月光"
        search.selected["one"] = Song("site","1","曲目")
        nav.push(Route(Page.Detail,"album"))
        nav.select(Page.Library)
        nav.push(Route(Page.Settings))
        nav.push(Route(Page.Account))
        nav.renewAccounts()
        assertEquals(Page.Account,nav.route.page)
        assertTrue(nav.pop())
        assertEquals(Page.Settings,nav.route.page)
        nav.select(Page.Search)
        assertSame(search,nav.route)
        assertEquals("月光",nav.route.query)
        assertTrue(nav.route.selected.isEmpty())
    }

    @Test fun sheetSurvivesProgressButNotAnotherQueueSlotOrAccount() {
        val song = Song("site","1","曲目",accountId = "a")
        val slot = QueueItem(song)
        val next = QueueItem(song)
        val state = Playback(queue = listOf(slot,next),currentId = slot.id)
        val sheet = PlayerSheet(PlayerTool.Quality,slot.id,song.key)
        assertTrue(sheet.owns(state.copy(positionMs = 1100,playing = true)))
        assertFalse(sheet.owns(state.copy(currentId = next.id)))
        assertFalse(sheet.owns(state.copy(queue = listOf(slot.copy(song = song.copy(accountId = "b"))))))
        assertFalse(sheet.owns(Playback()))
        assertFalse(sheet.copy(tool = PlayerTool.LyricSearch).owns(state.copy(currentId = next.id)))
        for (tool in listOf(PlayerTool.Devices, PlayerTool.Graphics)) {
            val global = sheet.copy(tool = tool)
            assertTrue(global.owns(state.copy(currentId = next.id)))
            assertFalse(global.owns(Playback()))
        }
    }

    @Test fun historyCanBeClearedIsBoundedAndDoesNotBreakOnBadData() {
        prefs.put("ui.searchHistory","[")
        assertTrue(storedSearches(prefs).isEmpty())
        saveSearches(prefs,listOf("夏,夜","夏,夜","x".repeat(9999)) + List(20) { "词$it" })
        assertEquals("夏,夜",storedSearches(prefs).first())
        assertEquals(12,storedSearches(prefs).size)
        saveSearches(prefs, emptyList())
        assertTrue(storedSearches(prefs).isEmpty())
    }

    @Test fun detachedRouteKeepsThePositionWithoutKeepingTheMeasuredLists() {
        val route = Route(Page.Playlist)
        val previous = route.scroll
        previous.requestScrollToItem(115, 27)
        val nested = androidx.compose.foundation.lazy.LazyListState(5, 18)
        route.scrolls["other"] = nested
        val songs = List(4) { Song("test", it.toString(), "Song $it") }
        route.pick(songs, 0, false, nested)
        route.detachLists()
        assertNotSame(previous, route.scroll)
        assertEquals(115, route.scroll.firstVisibleItemIndex)
        assertEquals(27, route.scroll.firstVisibleItemScrollOffset)
        val restored = route.scrolls.getValue("other")
        assertNotSame(nested, restored)
        assertEquals(5, restored.firstVisibleItemIndex)
        assertEquals(18, restored.firstVisibleItemScrollOffset)
        route.pick(songs, 3, true, restored)
        assertEquals(4, route.selected.size)
    }

    @Test fun filteredPluginUpdatesKeepOtherChecksAndNeverReplaceAnUnlinkedSource() {
        val offers = listOf(Offer("new", "新平台", "1.0.0"), Offer("other", "另一个", "1.0.0"),
            Offer("test-one", "平台 A", "2.0.0"), Offer("test-two", "平台 B", "2.0.0"),
            Offer("test-three", "平台 C", "2.0.0"))
        val request = coda.plugins.PluginIndexReview("index", "link", offers,
            mapOf("test-one" to "1.0.0", "test-two" to "1.0.0"), setOf("test-two"), 2)
        assertSame(offers, request.matchingOffers(" "))
        assertEquals(4, request.matchingOffers("平台").size)
        val visible = request.matchingOffers("TEST-")
        assertEquals(3, visible.size)
        assertEquals(setOf("other", "test-two"), request.addUpdates(visible, setOf("other")))
        assertEquals(setOf("test-two", "test-three"), request.addUpdates(visible, emptySet()))
    }
}

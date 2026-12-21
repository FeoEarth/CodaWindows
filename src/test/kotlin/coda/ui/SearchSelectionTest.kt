// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.lazy.LazyListState
import coda.core.Song
import coda.core.Source
import coda.online.groupRecordings
import coda.plugins.PluginFailure
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class SearchSelectionTest {
    private val a = Song("a", "1", "离岸", "甲 / 乙", "海", 120000, raw = """{"isrc":"US-A12-26-12345"}""")
    private val b = a.copy(sourceId = "b", id = "2")
    private val playable = setOf("a", "b")

    @Test fun versionActionsRequireTheOriginalSourceAccountAndInstallation() {
        val source = Source("a", "平台", "plugin", setOf("searchSongs"), "user", installation = "install")
        val hit = a.copy(accountId = "user", installation = "install")
        assertTrue(hit.availableSearchVersion(source))
        assertFalse(hit.availableSearchVersion(null))
        assertFalse(hit.availableSearchVersion(source.copy(id = "other")))
        assertFalse(hit.availableSearchVersion(source.copy(installation = "old")))
        assertFalse(hit.availableSearchVersion(source.copy(account = null)))
        assertFalse(hit.availableSearchVersion(source.copy(problem = "unavailable")))
        assertFalse(hit.availableSearchVersion(source.copy(matchOnly = true)))
    }

    @Test fun playingAnotherVersionHighlightsTheGroupButOnlyOneExplicitlySelectedRow() {
        val other = b.copy(installation = "current")
        val versions = listOf(a, other)
        assertTrue(a.showsCurrentTrack(other, versions, emptyMap()))
        assertFalse(a.showsCurrentTrack(other.copy(accountId = "someone"), versions, emptyMap()))
        assertFalse(a.showsCurrentTrack(other.copy(installation = "old"), versions, emptyMap()))
        assertFalse(a.showsCurrentTrack(null, versions, emptyMap()))
        val selected = versions.associateBy { it.key }
        assertFalse(a.showsCurrentTrack(other, versions, selected))
        assertTrue(other.showsCurrentTrack(other, versions, selected))
        assertFalse(a.showsCurrentTrack(other, emptyList(), emptyMap()))
    }

    @Test fun largeSelectionEditsPreserveEarlierSnapshotsAndTheOrderOfReselectedSongs() {
        val rows = List(1024) { a.copy(id = "song-$it") }
        val route = Route(Page.Library)
        val selection = route.selected
        selection.replace(rows)
        val original = selection.toMap()
        val expected = rows.associateBy { it.key }.toMutableMap()
        val random = kotlin.random.Random(31)
        repeat(525) { turn ->
            val index = random.nextInt(rows.size)
            val song = rows[index]
            route.pick(rows, index, false)
            if (expected.remove(song.key) == null) expected[song.key] = song
            assertEquals(expected.size, selection.size)
            assertEquals(expected[song.key], selection[song.key])
            if (turn % 31 == 0) {
                assertEquals(expected.keys.toList(), selection.keys.toList())
                assertEquals(expected.values.toList(), selection.ordered(null))
                assertEquals(rows.filter { it.key in expected }, selection.ordered(rows))
            }
        }
        selection.complete(original)
        assertEquals(expected, selection.toMap())
        assertEquals(rows, original.values.toList())
        selection.include(rows)
        assertEquals(rows, selection.ordered(rows))
        selection.remove(rows.first().key)
        assertFalse(rows.first().key in selection)
    }

    @Test fun bulkActionsFollowDisplayOrderAcrossSortingAndLateResults() {
        val rows = List(36) { Song("local", "song-$it", "第 $it 首") }
        val route = Route(Page.Library)
        route.selectLoadedSongs(rows)
        assertEquals(rows, route.selected.values.toList())
        assertEquals(rows.reversed(), route.selected.ordered(rows.reversed()))

        route.selected.clear()
        route.pick(rows, 22, false)
        route.pick(rows, 4, true)
        route.pick(rows, 1, false)
        assertEquals(listOf(rows[1]) + rows.subList(4, 23), route.selected.ordered(rows))
        val mixed = listOf(rows[5], rows[1], rows[1]) + rows.reversed()
        assertEquals(listOf(rows[5], rows[1]) + rows.subList(4, 23).reversed().filter { it != rows[5] },
            route.selected.ordered(mixed))
        assertEquals(20, route.selected.size)
    }

    @Test fun selectingAnotherRailAddsToTheBatchAndALateCompletionCannotClearANewSelection() {
        val selection = SongSelection()
        selection.include(listOf(b, a))
        val original = selection.toMap()
        selection.include(listOf(a, c, c))
        assertEquals(listOf(b, a, c), selection.ordered(null))
        selection.complete(original, setOf(b.key))
        assertEquals(listOf(b, a, c), selection.values.toList())
        selection.complete(selection.toMap(), setOf(a.key, c.key))
        assertEquals(listOf(b), selection.values.toList())
        assertEquals(listOf(b, a), original.values.toList())
    }

    @Test fun latePreferredSourceKeepsTheChosenVersionUntilDeselected() = runBlocking {
        val route = Route(Page.Search)
        val early = groupRecordings(listOf(emptyList(), listOf(b)), playable)
        route.pick(early.map { it.primary }, 0, false)
        val ranked = groupRecordings(listOf(listOf(a), listOf(b)), playable)
        assertEquals(a, ranked.single().primary)
        val visible = ranked.withSelectedVersions(route.selected)
        assertEquals(listOf(b, a), visible.single().versions)
        val rows = visible.map { it.primary }
        assertEquals(listOf(b), rows)
        assertEquals(rows, route.selected.values.toList())
        route.pick(rows, 0, false)
        assertTrue(route.selected.isEmpty())
        assertEquals(a, ranked.withSelectedVersions(route.selected).single().primary)
    }

    @Test fun defaultChoicesReuseTheRankedListAndAnOldInstallCannotSupplyAVersion() = runBlocking {
        val live = b.copy(installation = "current")
        val ranked = groupRecordings(listOf(listOf(a), listOf(live)), playable)
        assertSame(ranked, ranked.withSelectedVersions(mapOf(a.key to a)))
        val other = b.copy(installation = "old", raw = """{"isrc":"old"}""")
        assertSame(ranked, ranked.withSelectedVersions(mapOf(b.key to other)))
        assertSame(live, ranked.withSelectedVersions(mapOf(live.key to live)).single().primary)
        val selection = SongSelection()
        selection["alias"] = a
        val before = selection.toMap()
        selection.complete(before, setOf("missing"))
        assertSame(before, selection.toMap())
        selection.remove("alias")
        assertTrue(selection.isEmpty())
    }

    @Test fun selectAllUsesVisibleChoicesAndPreservesLocalRows() = runBlocking {
        val local = b.copy(sourceId = "local")
        val other = a.copy(id = "3", title = "另一首", raw = "{}")
        val route = Route(Page.Search)
        route.selectLoadedSongs(listOf(local, b))
        val ranked = groupRecordings(listOf(listOf(a, other), listOf(b)), playable)
        val rows = ranked.withSelectedVersions(route.selected).map { it.primary }
        route.selectLoadedSongs(listOf(local) + rows)
        assertEquals(setOf(local, other, b), route.selected.values.toSet())
        route.selectLoadedSongs(listOf(a, b))
        assertEquals(setOf(a, b, other), ranked.withSelectedVersions(route.selected).map { it.primary }.toSet())
    }

    private val c = a.copy(id = "3", title = "尾曲")
    private val x = a.copy(id = "4", title = "插曲")

    @Test fun shiftSelectionUsesTheLatestAggregatedOrder() = runBlocking {
        val route = Route(Page.Search)
        val first = listOf("A", "B", "C").map { Song("a", it, it) }
        val late = Song("b", "X", "X")
        suspend fun visible(other: List<Song>) = groupRecordings(listOf(first, other), playable)
            .withSelectedVersions(route.selected).map { it.primary }
        route.pick(visible(emptyList()), 1, false)
        val rows = visible(listOf(late))
        assertEquals(listOf("A", "X", "B", "C"), rows.map { it.id })
        route.pick(rows, 3, true)
        assertEquals(first.drop(1).toSet(), route.selected.values.toSet())
    }

    @Test fun shiftFollowsThePickedKeyAfterLateResultsMoveRows() {
        val route = Route(Page.Search)
        route.pick(listOf(a, b, c), 1, false)
        route.pick(listOf(a, x, b, c), 3, true)
        assertEquals(setOf(b, c), route.selected.values.toSet())
        route.pick(listOf(c, x, a, b), 1, true)
        assertEquals(setOf(b, c, x, a), route.selected.values.toSet())
    }

    @Test fun missingAnchorFallsBackToOneClickAndBecomesTheNewAnchor() {
        val route = Route(Page.Search)
        route.pick(listOf(a, b, c), 1, false)
        val rows = listOf(a, x, c)
        route.pick(rows, 2, true)
        assertEquals(setOf(b, c), route.selected.values.toSet())
        assertEquals(c.key, route.selected.anchorKey)
        route.pick(rows, 0, true)
        assertEquals(setOf(b, c, a, x), route.selected.values.toSet())
    }

    @Test fun sharedSongsDoNotJoinRangesAcrossRailsOrSearchScopes() {
        val rows = listOf(a, b, c)
        val home = Route(Page.Home)
        home.pick(rows, 0, false, LazyListState())
        home.pick(rows, 2, true, LazyListState())
        assertEquals(setOf(a, c), home.selected.values.toSet())

        val search = Route(Page.Search)
        search.pick(rows, 0, false)
        search.platform = "a"
        search.pick(rows, 2, true)
        assertEquals(setOf(a, c), search.selected.values.toSet())
        search.resetSearchResults()
        assertNull(search.selected.anchorKey)
        assertTrue(search.selected.isEmpty())
    }

    @Test fun repeatedTrackInAPlaylistKeepsTheClickedOccurrence() {
        val route = Route(Page.Playlist)
        val rows = listOf(a, b, a, c)
        route.pick(rows, 2, false)
        route.pick(rows, 3, true)
        assertEquals(setOf(a, c), route.selected.values.toSet())
    }

    @Test fun accountRenewalClearsTheAnchorEvenOnABackgroundSearch() {
        val nav = Navigation()
        nav.select(Page.Search)
        val search = nav.route
        search.pick(listOf(a, b, c), 0, false)
        nav.select(Page.Library)
        nav.renewAccounts()
        nav.select(Page.Search)
        assertSame(search, nav.route)
        assertTrue(search.selected.isEmpty())
        assertNull(search.selected.anchorKey)
        val rows = listOf(a, b, c).map { it.copy(accountId = "new") }
        search.pick(rows, 2, true)
        assertEquals(listOf(rows.last()), search.selected.values.toList())
    }

    @Test fun pluginFailuresUseSafeChineseMessagesEvenWithSensitiveDetails() {
        val message = "账号资料 private"
        for ((code, expected) in listOf("auth-required" to "登录", "rate-limited" to "频繁", "unknown" to "插件")) {
            val text = safeError(PluginFailure(code, message, "https://private.example/?token=secret"))
            assertContains(text, expected)
            assertFalse(text.contains("private"))
            assertFalse(text.contains("secret"))
        }
    }
}

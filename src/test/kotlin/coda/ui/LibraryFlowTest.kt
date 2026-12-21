// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Category
import coda.core.CollectionState
import coda.core.Entry
import coda.core.Song
import coda.core.Playback
import coda.core.QueueItem
import coda.core.Source
import coda.core.Download
import coda.core.DownloadStatus
import coda.core.downloadChoice
import kotlin.test.*

class LibraryFlowTest {
    private val list = Entry("a", Category.PLAYLIST, "id", "列表", accountId = "account", installation = "revision")
    private val album = list.copy(category = Category.ALBUM, title = "专辑")
    private val song = Song("a", "song", "曲目", accountId = "account", installation = "revision")
    private fun rows(entries: List<Entry>, songs: List<Song> = emptyList(), order: List<String> = emptyList()) =
        libraryFlowRows(Page.Library, CollectionState(), "", 0, mapOf("a" to "平台"), entries, songs, order)

    @Test fun onlineLibraryNeedsNoLocalSongs() {
        val rows = rows(listOf(list))
        val card = rows.getValue(preferredFlowKind(Page.Library, 0, rows.keys)).single()
        assertEquals(list, card.entry)
        assertEquals("平台", card.subtitle)
        assertEquals("revision", card.cover?.installation)
        assertEquals("account", card.cover?.accountId)
    }

    @Test fun manualSelectionSurvivesLaterResults() {
        val albums = rows(listOf(album))
        val selected = preferredFlowKind(Page.Library, 0, albums.keys)
        val all = rows(listOf(list, album), listOf(song))
        assertEquals(album, all.getValue(preferredFlowKind(Page.Library, selected, all.keys)).single().entry)
        assertEquals(list, all.getValue(preferredFlowKind(Page.Library, 0, all.keys)).single().entry)
        assertEquals(album, all.getValue(preferredFlowKind(Page.Collections, 0, all.keys)).single().entry)
    }

    @Test fun musicLibraryRespectsOrderWithoutMergingPlatformIds() {
        val other = list.copy(sourceId = "b")
        val cards = rows(listOf(list, other), order = listOf(other.orderKey, list.orderKey)).values.single()
        assertEquals(listOf(other, list), cards.map { it.entry })
    }

    @Test fun songOnlyProviderGetsPlayableCardsAndEmptyCatalogHasNoFakeCards() {
        val cards = rows(emptyList(), listOf(song, song)).values.single()
        assertEquals(song, cards.single().tracks.single())
        assertEquals(0, preferredFlowKind(Page.Library, 0, rows(emptyList()).keys))
    }

    @Test fun flowIsOnlyAvailableForMusicRowsAndTheAlbumTab() {
        assertTrue(Route(Page.Detail, entry = album).canFlow())
        assertTrue(Route(Page.Detail, entry = list).canFlow())
        assertTrue(Route(Page.Detail, member = "getDailySongs").canFlow())
        assertFalse(Route(Page.Detail, entry = list.copy(category = Category.ARTIST)).canFlow())
        assertFalse(Route(Page.Detail, member = "getRecommendedCollections").canFlow())
        assertFalse(Route(Page.Detail, member = "getProfileStatistics").canFlow())
        val saved = Route(Page.Collections)
        assertTrue(saved.canFlow())
        saved.flowKind = collectionKinds.getValue("getFollowedArtists")
        assertFalse(saved.canFlow())
        saved.flowKind = collectionKinds.getValue("getUserAlbums")
        assertTrue(saved.canFlow())
    }

    @Test fun duplicateSlotsKeepFocusAfterInsertionAndUseArtworkWithoutChangingPlayback() {
        val cards = sleeves(listOf(song, song), "album.jpg")
        assertNotEquals(cards[0].identity, cards[1].identity)
        assertEquals("album.jpg", cards[1].cover?.cover)
        assertSame(song, cards[1].tracks[1])
        val playback = Playback(listOf(QueueItem(song, "first"), QueueItem(song, "last")), "last")
        assertEquals(cards[1].identity, playingSleeve(cards, playback))
        assertNull(playingSleeve(cards, playback.copy(queue = playback.queue.reversed().map {
            it.copy(song = song.copy(installation = "other"))
        })))
        val inserted = sleeves(listOf(song.copy(id = "new"), song, song))
        assertEquals(2, sleeveIndex(inserted, 1, cards[1].identity))
        assertEquals(1, sleeveIndex(cards, 8, "missing"))
    }

    @Test fun playlistMenuRequiresExplicitRightsAndCurrentInstallation() {
        val source = Source("a", "平台", "plugin", setOf("renamePlaylist", "deletePlaylist", "subscribePlaylist"),
            account = "account", installation = "revision")
        val owned = list.copy(raw = """{"isOwned":true}""")
        assertEquals(setOf("renamePlaylist", "deletePlaylist"), playlistChanges(owned, source))
        assertEquals(setOf("renamePlaylist"), playlistChanges(owned, source.copy(members = setOf("renamePlaylist"))))
        assertEquals(setOf("subscribePlaylist"), playlistChanges(list.copy(raw = """{"isSubscribed":true}"""), source))
        assertTrue(playlistChanges(list, source).isEmpty())
        assertTrue(playlistChanges(owned, source.copy(account = "other")).isEmpty())
        assertTrue(playlistChanges(owned, source.copy(installation = "other")).isEmpty())
        assertTrue(playlistChanges(list.copy(raw = """{"isLiked":true,"isOwned":true}"""), source).isEmpty())
        assertTrue(playlistChanges(list.copy(raw = """{"ownerId":"other","isOwned":true}"""), source).isEmpty())
    }

    @Test fun downloadsKeepFileIdentityAndSortOrder() {
        val first = Download("a", song.copy(title = "B"), DownloadStatus.COMPLETE)
        val second = Download("b", song.copy(title = "A"), DownloadStatus.COMPLETE)
        assertEquals(listOf(second, first), filteredDownloads(listOf(first, second), "", 1))
        assertEquals(listOf(first), filteredDownloads(listOf(first, second), " b ", 0))
    }

    @Test fun downloadFocusUsesFilePinAcrossPartialQueuesAndQualityChanges() {
        val mp3 = Download("first", song, DownloadStatus.COMPLETE, quality = "320k")
        val lossless = mp3.copy(id = "second", quality = "lossless")
        val files = listOf(mp3, lossless)
        val cards = sleeves(files.map { it.song }).mapIndexed { i, card -> card.copy(download = files[i]) }
        val queue = listOf(QueueItem(song, "second-slot"))
        val preparing = Playback(queue, "second-slot", loading = true, selection = downloadChoice(lossless.id))
        assertFalse(mp3.isPlayingFile(preparing))
        assertTrue(lossless.isPlayingFile(preparing))
        assertEquals(cards[1].identity, playingSleeve(cards, preparing))

        val changed = preparing.copy(resolvedPin = downloadChoice(mp3.id).pin)
        assertTrue(mp3.isPlayingFile(changed))
        assertFalse(lossless.isPlayingFile(changed))
        assertEquals(cards[0].identity, playingSleeve(cards, changed))
        val online = preparing.copy(loading = false)
        assertFalse(lossless.isPlayingFile(online))
        assertNull(playingSleeve(cards, online.copy(queue = listOf(QueueItem(song), queue.single()))))
        assertFalse(lossless.isPlayingFile(preparing.copy(queue = listOf(
            queue.single().copy(song = song.copy(installation = "other"))
        ))))
    }

    @Test fun fullFlowCacheRetainsLoadingEntriesWhenStoringPlayback() {
        val route = Route(Page.Library)
        val pending = listOf("flow", list, 10)
        val request = Request().apply { loading = true }
        route.cached[pending] = request
        repeat(64) { i -> route.cacheFlowPlayback(list.copy(id = "album-$i"), 10, listOf(song)) }
        assertEquals(64, route.cached.size)
        assertSame(request, route.cached[pending])
        assertTrue(listOf("flow", list.copy(id = "album-63"), 10) in route.cached)
    }

    @Test fun remotePlaybackUsesTheOriginalQueueOnlyAndRejectsAmbiguity() {
        val route = Route(Page.Library)
        val other = song.copy(id = "other")
        val tracks = listOf(song, other)
        val playback = Playback(listOf(QueueItem(other, "slot"), QueueItem(song)), "slot")
        route.cacheFlowPlayback(list, 10, tracks)
        assertTrue(route.playingFlowEntry(list, 10, playback))
        assertFalse(route.playingFlowEntry(list, 11, playback))
        assertFalse(route.playingFlowEntry(list.copy(installation = "other"), 10, playback))
        assertFalse(route.playingFlowEntry(list, 10, playback.copy(queue = listOf(
            QueueItem(other, "slot"), QueueItem(song.copy())
        ))))
        route.cacheFlowPlayback(list.copy(id = "duplicate"), 10, tracks)
        assertFalse(route.playingFlowEntry(list, 10, playback))
    }

    @Test fun collectionFallbackUsesSourceCapabilitiesBeforeLoading() {
        val source = Source("a", "平台", "plugin", setOf("getFollowedArtists", "getLikedSongs"), account = "a")
        val categories = collectionFlowCategories(listOf(source))
        assertEquals(listOf(4, 3), categories.keys.toList())
        assertEquals(4, preferredFlowKind(Page.Collections, 1, categories.keys))
        val withAlbums = collectionFlowCategories(listOf(source.copy(members = source.members + "getUserAlbums")))
        assertEquals(1, preferredFlowKind(Page.Collections, 0, withAlbums.keys))
        assertEquals("getFollowedArtists", selectedCollectionMember(Page.Collections, 1, listOf(source)))
        assertEquals("getLikedSongs", selectedCollectionMember(Page.Collections, 3, listOf(source)))
        assertEquals("getCloudTracks", selectedCollectionMember(Page.Cloud, 1, listOf(source)))
        assertNull(selectedCollectionMember(Page.Collections, 0, emptyList()))
    }

    @Test fun collectionGridAndCoverFlowKeepAllOwnersOfAMergedAlbum() {
        val first = album.copy(subtitle = "Artist")
        val second = first.copy(sourceId = "b", id = "other", installation = "second", accountId = "listener")
        val live = second.copy(id = "live", title = "专辑 Live")
        val sources = listOf(first, second).associate { row ->
            row.sourceId to Source(row.sourceId, "平台" + row.sourceId, "plugin", setOf("getAlbumDetail"),
                row.accountId, installation = row.installation)
        }
        val wall = searchCatalog(listOf(listOf(listOf(first)), listOf(listOf(second, live))), sources)
        val flow = libraryFlowRows(Page.Collections, CollectionState(), "", 0, sources.mapValues { it.value.name },
            wall.cards, emptyList(), emptyList(), versions = wall.versions).getValue(1)
        assertEquals(wall.cards, flow.map { it.entry })
        assertEquals(2, flow.size)
        assertEquals(listOf(first, second), flow.first().versions)
        assertEquals("平台a · 平台b · Artist", flow.first().subtitle)
        assertTrue(flow.last().versions.isEmpty())
        assertEquals(listOf(second, live), searchCatalog(listOf(listOf(listOf(second, live))), sources).cards)
    }

    @Test fun refreshingARowPreservesTheBrowsedCardEvenWhileAnotherSongPlays() {
        val route = Route(Page.Likes)
        val row = 0 to ""
        val visit = CoverFlowVisit()
        val tracks = listOf(song, song.copy(id = "other"))
        val cards = sleeves(tracks)
        val playback = Playback(tracks.mapIndexed { i, s -> QueueItem(s, "slot$i") }, "slot0")
        route.flowFocus[row] = cards[1].identity
        assertEquals(cards[0].identity, visit.focus(route, row, cards, playback))
        visit.row = row
        assertEquals(cards[1].identity, visit.focus(route, row, sleeves(tracks), playback))
        route.flowBack = true
        assertEquals(cards[1].identity, CoverFlowVisit().focus(route, row, cards, playback))
        route.flowBack = false
        assertEquals(cards[0].identity, visit.focus(route, 3 to "alternate", cards, playback))
    }

    @Test fun cancelledPlaylistWorkStopsBeforeParsingAndOrdering() {
        val cancelled = kotlinx.coroutines.Job().apply { cancel() }
        assertFailsWith<kotlinx.coroutines.CancellationException> { libraryOrder(listOf(list, album), cancelled) }
        assertFailsWith<kotlinx.coroutines.CancellationException> { applyPlaylistOrder(listOf(list), emptyList(), cancelled) }
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            libraryFlowRows(Page.Library, CollectionState(), "", 0, emptyMap(), listOf(list), emptyList(), emptyList(), cancelled)
        }
    }

    @Test fun reversedLibrarySongsAreNotReversedTwiceWhileMerging() {
        val local = listOf(song, song.copy(id = "second"))
        val other = song.copy(id = "favorite")
        fun flow(favorites: List<Song>, order: Int): List<Song?> {
            val data = CollectionState(local = local, favorites = favorites)
            return libraryFlowRows(Page.Library, data, "", order, emptyMap(), emptyList(), emptyList(), emptyList())
                .values.single { it.first().index >= 0 }.map { it.cover }
        }
        assertEquals(local.reversed(), flow(emptyList(), 5))
        assertEquals(local.reversed(), flow(listOf(song), 5))
        val merged = listOf(song, other)
        assertEquals(local + other, flow(merged, 0))
        assertEquals((local + other).reversed(), flow(merged, 5))
    }
}

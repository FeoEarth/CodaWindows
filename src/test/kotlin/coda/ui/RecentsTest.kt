// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Page as ResultPage
import coda.core.Account
import coda.core.Song
import coda.core.Source
import coda.library.ListeningEvent
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class RecentsTest {
    private val song = Song("store", "1", "歌", accountId = "A")
    private val platform = Source("store", "音乐", "pkg", setOf("getRecentSongs"), "A", installation = "current")

    @Test fun localHistoryDoesNotSilentlyIncludeOtherDevicesOrAnotherAccount() {
        val options = recentSources(listOf(platform, platform.copy(account = null), platform.copy(matchOnly = true),
            platform.copy(problem = "不可用"), platform.copy(members = setOf("recentPlay"))), mapOf("phone" to "手机"))
        assertEquals(listOf("本机", "全部设备", "手机", "音乐"), options.map { it.label })
        assertFalse(RecentSource.Platform(platform.copy(account = "B")) in options)
        assertFalse(RecentSource.Platform(platform.copy(installation = "new")) in options)
        val another = song.copy(accountId = "B")
        val local = listOf(song)
        val remote = listOf(
            ListeningEvent("1", another, 24, 15000, 150000, "phone"),
            ListeningEvent("2", another, 23, 15000, 150000, "phone"),
            ListeningEvent("3", song, 22, 15000, 150000, "tablet"),
            ListeningEvent("4", song.copy(id = "old"), 20, 15000, 150000, "phone"),
        )
        assertSame(local, recentTracks(options.first(), local, remote, 20))
        assertEquals(listOf(song, another), recentTracks(RecentSource.Combined, local, remote, 20))
        assertEquals(listOf(another), recentTracks(options[2], local, remote, 20))
        assertEquals(setOf("phone", "tablet"), recentDevices(remote, 20).keys)
        assertEquals(setOf("phone"), recentDevices(remote, 22).keys)
        assertTrue(recentDevices(remote, 24).isEmpty())
    }

    @Test fun accountChangeDropsThePlatformAndCachedRowsButKeepsSearchAndSort() {
        val navigation = Navigation()
        navigation.push(Route(Page.History))
        val page = navigation.route
        page.filter = "歌"
        page.sort = 2
        page.selectRecents(RecentSource.Platform(platform))
        page.selected[song.key] = song
        page.flowIndex = 12
        page.flowFocus[0 to ""] = song.key
        page.cached["test"] = Request()
        navigation.renewAccounts()
        assertEquals(RecentSource.Local, page.recentSource)
        assertTrue(page.selected.isEmpty())
        assertEquals(0, page.flowIndex)
        assertTrue(page.flowFocus.isEmpty())
        assertTrue(page.cached.isEmpty())
        assertEquals("歌", page.filter)
        assertEquals(2, page.sort)
    }

    @Test fun reportsKeepDeviceIdentityWithoutShowingIdFragments() {
        val devices = linkedMapOf("uuid1" to "手机", "uuid2" to "手机", "uuid3" to "本机", "uuid4" to "")
        val names = reportDeviceLabels(devices)
        assertEquals(devices.keys, names.keys)
        assertEquals(listOf("手机", "手机 (2)", "本机 (2)", "其他设备"), names.values.toList())
    }

    @Test fun duplicateNamesAreDistinctWithoutExposingDeviceIdsOrExpiredPlatforms() {
        val expired = Account("store", "A", "name", null, expired = true)
        val labels = recentLabels(recentSources(listOf(platform), mapOf(
            "private-1" to "手机", "private-2" to "手机", "private-3" to "本机"), listOf(expired)))
        assertEquals(listOf("本机", "全部设备", "手机", "手机 (2)", "本机 (2)"), labels.values.toList())
        assertTrue(labels.keys.none { it is RecentSource.Platform })
        assertTrue(labels.values.none { "private" in it })
    }

    @Test fun cachedPlatformHistoryRefreshesFromZeroAndRetainsTheLastGoodResultOnFailure() = runBlocking {
        val request = Request()
        request.loadPage { ResultPage(songs = listOf(song)) }
        request.loading = false
        assertFalse(request.olderThan(60_000))
        assertTrue(request.olderThan(60_000, System.nanoTime() + 61_000_000_000L))
        request.reload(keepContent = true)
        assertEquals(listOf(song), request.page.songs)
        assertFailsWith<IllegalStateException> {
            request.loadPage { offset -> assertEquals(0, offset); error("offline") }
        }
        assertEquals(listOf(song), request.page.songs)
        request.loading = false
        request.reload(keepContent = true)
        request.loadPage { offset ->
            assertEquals(0, offset)
            ResultPage(songs = listOf(song.copy(id = "latest")))
        }
        assertEquals("latest", request.page.songs.single().id)
    }

    @Test fun refreshingPlatformReplacesThePreviousPageEvenAfterAnError() = runBlocking {
        val request = Request()
        request.loadPage { ResultPage(songs = listOf(song)) }
        request.loading = false
        request.recovery = RequestRecovery.Login
        request.error = "登录已失效"
        request.reload()
        assertTrue(request.loading)
        assertNull(request.recovery)
        assertNull(request.error)
        assertTrue(request.page.songs.isEmpty())
        request.loadPage { offset ->
            assertEquals(0, offset)
            ResultPage(songs = listOf(song.copy(id = "2")))
        }
        assertEquals("2", request.page.songs.single().id)
    }
}

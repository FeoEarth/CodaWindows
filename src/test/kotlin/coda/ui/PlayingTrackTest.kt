// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.*
import kotlin.test.*

class PlayingTrackTest {
    private val song = Song("catalog", "123", "Morning Star", "测试歌手", installation = "current")
    private val other = song.copy(sourceId = "other", id = "456", title = "ＭＯＲＮＩＮＧ　star")
    private val queue = listOf(QueueItem(song), QueueItem(song))
    private val playing = Playback(queue, queue.last().id)

    @Test fun exactOccurrenceWinsAndMetadataMatchRequiresBothCredits() {
        assertEquals(1, playingTrackIndex(listOf(song, song), playing))
        assertEquals(1, playingTrackIndex(listOf(other, song, other), playing))
        assertEquals(0, playingTrackIndex(listOf(other), playing))
        assertEquals(-1, playingTrackIndex(listOf(other.copy(artist = "别人")), playing))
        assertEquals(-1, playingTrackIndex(listOf(other.copy(title = "另一首")), playing))
        assertEquals(-1, playingTrackIndex(listOf(song.copy(installation = "reinstalled")), playing))
        assertEquals(-1, playingTrackIndex(listOf(other), Playback()))
    }

    @Test fun coverFollowsNewSlotsAndWaitsForMissingPagesWithoutInterruptingBrowsing() {
        val visit = CoverFlowVisit()
        val songs = listOf(song, song)
        assertEquals(1, visit.follow(songs, playing))
        assertEquals(-1, visit.follow(songs, playing.copy(playing = true, positionMs = 5000)))
        assertEquals(-1, visit.follow(listOf(song), playing))
        val next = playing.copy(currentId = queue.first().id)
        assertEquals(-1, visit.follow(listOf(song.copy(id = "new")), next))
        assertEquals(0, visit.follow(songs, next))
        assertEquals(-1, visit.follow(songs, Playback()))
        assertEquals(0, visit.follow(songs, next))
    }

    @Test fun rowIncludesInlineHeaderAndExtraActionsOnlyWhenPresent() {
        assertEquals(502, CollectionLayout(480f, true, true).trackRow(501, 0))
        assertEquals(251, CollectionLayout(1400f, true, false).trackRow(501, 1))
    }
}

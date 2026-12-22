// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.QueueItem
import coda.core.Repeat
import coda.core.Selection
import coda.core.Song
import coda.core.samePlaybackLayout
import coda.sameMediaTimeline
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackUpdatesTest {
    private val song = Song("local", "same", "同一首歌")
    private val queue = listOf(QueueItem(song, "a"), QueueItem(song, "b"))
    private val original = Playback(queue, "a", playing = true, durationMs = 50_000)

    @Test fun layoutEqualityTracksEveryPlaybackFieldExceptPosition() {
        val p = Playback()
        val changes = listOf(
            p.copy(queue = queue), p.copy(currentId = "b"), p.copy(playing = true), p.copy(loading = true),
            p.copy(durationMs = 4), p.copy(volume = .1f), p.copy(repeat = Repeat.ONE), p.copy(shuffle = true),
            p.copy(autoMix = true), p.copy(selection = Selection("high")), p.copy(format = "FLAC"),
            p.copy(mixPercent = 0), p.copy(mixTarget = "b"), p.copy(mixStatus = "ready"), p.copy(normalized = true),
            p.copy(sleepUntilMs = 1234), p.copy(error = "e"), p.copy(radioSource = "r"), p.copy(sleepAtEnd = true),
            p.copy(resolvedProvider = "p"), p.copy(resolvedQuality = "q"), p.copy(decodedDurationMs = 4500),
            p.copy(switching = true), p.copy(resolvedPin = "version"), p.copy(preview = true),
            p.copy(accessHelp = coda.core.AccessHelp(coda.core.AccessIssue.Plugin, "platform")),
        )
        // A new constructor property needs a case here and a decision in the comparator.
        assertEquals(Playback::class.java.declaredFields.count { !Modifier.isStatic(it.modifiers) }, changes.size + 1)
        for (change in changes) {
            val tick = change.copy(positionMs = 1024)
            assertFalse(samePlaybackLayout(p, tick), change.toString())
            assertFalse(samePlaybackLayout(tick, p))
            assertTrue(samePlaybackLayout(change, tick))
        }
        assertFalse(samePlaybackLayout(p.copy(volume = -0f), p.copy(volume = 0f)))
        assertTrue(samePlaybackLayout(p.copy(volume = Float.NaN), p.copy(volume = Float.fromBits(0x7fc00001))))
        assertTrue(samePlaybackLayout(original, original.copy(queue = queue.toMutableList(), positionMs = 20)))
    }

    @Test fun positionChangesDoNotWakeQueueArtworkOrLyricLookups() {
        val updates = PlaybackUpdates(original)
        for (tick in 1..180) {
            val next = original.copy(positionMs = tick * 33L)
            updates.publish(next)
            assertSame(next, updates.state.value)
            assertSame(original, updates.contentChanges.value)
        }
        for (next in listOf(
            original.copy(loading = true), original.copy(playing = false),
            original.copy(currentId = "b"), original.copy(queue = queue.reversed()),
            original.copy(format = "FLAC"), original.copy(durationMs = 51_000),
            original.copy(error = "失败"), original.copy(mixPercent = 10),
        )) {
            updates.publish(next)
            assertSame(next, updates.contentChanges.value)
            assertSame(next, updates.state.value)
        }
    }

    @Test fun systemTimelineKeepsSecondBoundariesTrackChangesAndCorrections() {
        val progress = original.copy(positionMs = 623)
        assertTrue(sameMediaTimeline(progress, original.copy(positionMs = 999)))
        for (next in listOf(
            progress.copy(positionMs = 1000), progress.copy(currentId = "b"),
            progress.copy(playing = false), progress.copy(loading = true),
            progress.copy(durationMs = 52_000),
            progress.copy(queue = listOf(QueueItem(song.copy(title = "修正"), "a"))),
        )) assertFalse(sameMediaTimeline(progress, next))
    }
}

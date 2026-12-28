// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.dp
import coda.core.Playback
import coda.core.samePlaybackLayout
import coda.core.QueueItem
import coda.core.Song
import org.junit.Assert.*
import org.junit.Test

class PlayerInteractionTest {
    private val song = Song("local", "track", "同一首歌")
    private val slots = List(5) { QueueItem(song, "slot-$it") }
    private val p = Playback(slots, slots[1].id, positionMs = 61_000, durationMs = 180_000)

    @Test fun qualityMarkReflectsTheServedTierAndGivesWayToSwitchingOrMixing() {
        val requested = p.copy(selection = coda.core.Selection("hires"))
        for (quality in listOf("", "unknown", "standard", "higher", "320k")) {
            assertFalse(requested.copy(resolvedQuality = quality).qualityWave())
        }
        for (quality in listOf("lossless", "hires", "jyeffect", "sky", "jymaster", "flac24bit")) {
            val current = p.copy(resolvedQuality = quality)
            assertTrue(current.qualityWave())
            assertFalse(current.copy(switching = true).qualityWave())
            assertFalse(current.copy(mixPercent = 0).qualityWave())
        }
        assertEquals("混音中 64%", p.copy(mixPercent = 64, switching = true).qualityLockLabel())
        assertEquals("切换音源中…", p.copy(switching = true).qualityLockLabel())
        assertNull(p.qualityLockLabel())
    }

    @Test fun grabberFollowsDownwardMotionAndDampsUpToEightPercentOnUpwardPull() {
        assertEquals(155f, playerPull(155f, 600f), 0f)
        assertEquals(0f, playerPull(-20f, 0f), 0f)
        val small = playerPull(-20f, 600f)
        val large = playerPull(-5000f, 600f)
        assertTrue(small in -19f..-1f)
        assertTrue(large in -48f..-47f && large < small)
    }

    @Test fun currentSlotSurvivesMovesReplacementsAndRepeatedSongs() {
        assertSame(slots[1], p.current)
        val moved = p.copy(queue = slots.reversed())
        assertSame(slots[1], moved.current)
        val changed = slots[1].copy(song = song.copy(title = "已更新"))
        assertSame(changed, moved.copy(queue = listOf(changed)).current)
        assertNull(moved.copy(queue = slots.drop(2)).current)
        assertNull(moved.copy(currentId = null).current)
        assertSame(slots[4], p.copy(currentId = slots[4].id).current)
    }

    @Test fun layoutIgnoresOnlyClockTicks() {
        for (tick in 1..120) assertTrue(samePlaybackLayout(p, p.copy(positionMs = p.positionMs + tick * 33L)))
        for (change in listOf(
            p.copy(currentId = slots[2].id), p.copy(durationMs = 190_000), p.copy(playing = true),
            p.copy(queue = slots.reversed()), p.copy(volume = .4f), p.copy(error = "offline"),
            p.copy(mixPercent = 2), p.copy(loading = true), p.copy(resolvedQuality = "lossless")
        )) assertFalse(samePlaybackLayout(p, change.copy(positionMs = 0)))
    }

    @Test fun scrubKeepsOriginalDurationAndRejectsAnotherOccurrence() {
        val seek = SeekPreview(p.currentId)
        assertEquals(61_000L, seek.elapsed(p))
        seek.update(.5f, p)
        val corrected = p.copy(durationMs = 200_000)
        seek.update(.75f, corrected)
        assertEquals(180_000L, seek.duration(corrected))
        assertEquals(135_000L, seek.elapsed(corrected))
        assertEquals(135_000L, seek.target(.75f, corrected))
        assertNull(seek.target(.75f, corrected.copy(currentId = slots[2].id)))
        assertNull(seek.target(.75f, corrected.copy(durationMs = 0)))
        assertEquals(100_000L, seek.target(.75f, corrected.copy(durationMs = 100_000)))
        seek.update(null, corrected)
        assertFalse(seek.tracking)
        assertEquals(200_000L, seek.duration(corrected))
        assertEquals(61_000L, seek.elapsed(corrected))
        assertEquals(150_000L, seek.target(.75f, corrected))
    }

    @Test fun moveRequiresUnchangedQueueSlotsAndSection() {
        val upcoming = QueueSections(p.queue, p.currentId).upcoming
        assertTrue(p.queueMoveValid(p.copy(positionMs = 62_000), 2, 4, upcoming))
        assertTrue(p.queueMoveValid(p.copy(queue = slots.map { it.copy() }), 4, 2, upcoming))
        assertFalse(p.queueMoveValid(p, 2, 1, upcoming))
        assertFalse(p.queueMoveValid(p, 2, 0, upcoming))
        assertFalse(p.queueMoveValid(p.copy(currentId = slots[2].id), 2, 4, upcoming))
        assertFalse(p.queueMoveValid(p.copy(queue = slots.dropLast(1)), 2, 4, upcoming))
        val shuffled = slots.take(2) + slots.drop(2).reversed()
        assertFalse(p.queueMoveValid(p.copy(queue = shuffled), 2, 4, upcoming))
        assertFalse(p.queueMoveValid(p.copy(radioSource = "radio"), 2, 4, upcoming))
    }

    @Test fun compactDesktopAlwaysHasAnOverflowRouteToHiddenControls() {
        for (width in listOf(320, 360, 420, 484, 744, 760, 776, 950, 1180)) {
            for (height in listOf(320, 500, 510, 700)) {
                val chrome = WindowChrome(width.dp, height.dp, width < 760)
                val plan = CapsulePlan(chrome.playerWidth.value)
                assertTrue("window=$width x $height", plan.more)
            }
        }
    }

    @Test fun queueIgnoresVolumeMixAndClockButKeepsMeterAndMetadataUpdates() {
        assertTrue(sameQueueLayout(p, p.copy(positionMs = 61_300, mixPercent = 50, volume = .25f)))
        for (change in listOf(
            p.copy(currentId = slots[2].id), p.copy(queue = slots.reversed()),
            p.copy(queue = slots.map { it.copy(song = song.copy(title = "新标题")) }),
            p.copy(playing = true), p.copy(loading = true), p.copy(radioSource = "radio")
        )) assertFalse(sameQueueLayout(p, change))
    }

    @Test fun edgeScrollingUsesActualTravelAndStopsAtSectionBoundaries() {
        val drag = QueueDrag()
        drag.start(6, 3..30, 50, 125f, 100)
        assertEquals(0f, drag.scrollSpeed(300))
        drag.move(290f)
        assertTrue(drag.scrollSpeed(300) > 0)
        drag.scroll(500f)
        assertEquals(19, drag.destination)
        assertEquals(265f, drag.top)
        drag.scroll(600f)
        assertEquals(30, drag.destination)
        assertEquals(0f, drag.scrollSpeed(300))
        drag.move(10f)
        assertTrue(drag.scrollSpeed(300) < 0)
        drag.scroll(-1150f)
        assertEquals(3, drag.destination)
        assertEquals(0f, drag.scrollSpeed(300))
        drag.clear()
        assertEquals(0f, drag.scrollSpeed(300))
        assertEquals(0f, queueEdgeSpeed(Float.NaN, 300, 50))
    }

    @Test fun dragPreviewMovesOnlyCrossedSlotsAndTracksOvershoot() {
        for (stride in listOf(52, 65, 78, 93, 124)) {
            val drag = QueueDrag()
            val range = 2..6
            fun move(rows: Float) = drag.update(4, range, stride, rows * stride)
            move(.49f)
            assertEquals(4, drag.destination)
            move(.02f)
            assertEquals(5, drag.destination)
            assertEquals(-1f, drag.shift(5))
            move(3f)
            assertEquals(6, drag.destination)
            assertEquals(2f * stride, drag.distance, .001f)
            move(-1f)
            assertEquals(6, drag.destination)
            move(-6f)
            assertEquals(2, drag.destination)
            for (i in 0..7) assertEquals(if (i in 2..3) 1f else 0f, drag.shift(i))
            drag.clear()
            assertEquals(-1, drag.source)
            assertEquals(-1, drag.destination)
            assertEquals(0f, drag.distance)
            for (i in 0..7) assertEquals(0f, drag.shift(i))
        }
    }

    @Test fun railUsesEntireLengthAtEveryDisplayScale() {
        for (density in listOf(1f, 1.25f, 1.5f, 2f)) {
            val width = 420f * density
            assertEquals(0f, railFraction(-1f, width))
            assertEquals(1f / 420f, railFraction(density, width))
            assertEquals(.5f, railFraction(width / 2f, width))
            assertEquals(1f, railFraction(width + 1f, width))
        }
        assertNull(railFraction(0f, 0f))
        assertNull(railFraction(Float.NaN, 100f))
        assertNull(railFraction(100f, Float.POSITIVE_INFINITY))
    }

    @Test fun railKeysStepWithinBoundsAndLeaveOtherKeysToTheWindow() {
        assertEquals(0f, railKeyTarget(Key.MoveHome, .5f, .04f))
        assertEquals(1f, railKeyTarget(Key.MoveEnd, .5f, .04f))
        assertEquals(.54f, railKeyTarget(Key.DirectionUp, .5f, .04f))
        assertEquals(0f, railKeyTarget(Key.DirectionDown, .02f, .04f))
        assertEquals(1f, railKeyTarget(Key.DirectionRight, .99f, .05f))
        assertEquals(.45f, railKeyTarget(Key.DirectionLeft, .5f, .05f))
        assertNull(railKeyTarget(Key.Tab, .5f, .04f))
    }
}

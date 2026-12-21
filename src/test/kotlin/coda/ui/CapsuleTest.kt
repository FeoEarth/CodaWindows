// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import org.junit.Assert.*
import coda.core.Playback
import coda.core.QueueItem
import coda.core.Song
import org.junit.Test

class CapsuleTest {
    @Test fun upwardCapsuleDragRequiresIntentionalTravel() {
        assertFalse(expandPlayer(-7f, -100f))
        assertFalse(expandPlayer(-24f, -60f))
        assertTrue(expandPlayer(-25f, -25f))
        assertTrue(expandPlayer(-9f, -61f))
        assertFalse(expandPlayer(30f, 100f))
    }

    @Test fun desktopHandleUsesHeightCapAndMinimumFlickDistance() {
        assertFalse(dismissPlayer(900f, 160f, 160f))
        assertTrue(dismissPlayer(900f, 161f, 161f))
        assertTrue(dismissPlayer(500f, 111f, 111f))
        assertFalse(dismissPlayer(500f, 24f, 220f))
        assertTrue(dismissPlayer(500f, 25f, 220f))
        assertFalse(dismissPlayer(500f, -50f, 220f))
    }

    @Test fun mixedOrSwitchingPlaybackCannotStartAnotherQualityChange() {
        assertNull(Playback().qualityLockLabel())
        assertEquals("混音中 0%", Playback(mixPercent = 0).qualityLockLabel())
        assertEquals("混音中 100%", Playback(mixPercent = 100).qualityLockLabel())
        assertNotNull(Playback(switching = true).qualityLockLabel())
    }

    @Test fun queueSectionsUseLiveSlotOrderEvenForRepeatedSongs() {
        val song = Song("local", "1", "重复录音")
        val slots = listOf("third", "first", "fourth", "second").map { QueueItem(song, it) }
        for ((i, slot) in slots.withIndex()) with(QueueSections(slots, slot.id)) {
            assertEquals(i, current)
            assertEquals(slots.size - i, remaining)
            assertEquals(slots.take(i), slots.slice(history))
            assertEquals(slots.drop(i + 1), slots.slice(upcoming))
        }
        assertEquals(slots.indices, QueueSections(slots, null).upcoming)
        assertEquals(0, QueueSections(emptyList(), null).remaining)
    }

    @Test fun matchDesktopCompactAndSplitControlWidths() {
        with(CompactPlayerPlan(416f, 760f, true)) {
            assertEquals(352f, width, .001f)
            assertEquals(352f / 356, sliderScale, .001f)
        }
        with(CompactPlayerPlan(800f, 760f, true)) {
            assertEquals(420f, width, .001f)
            assertEquals(1.15f, sliderScale, .001f)
        }
        for (height in 450..1100) with(SplitColumnPlan(1180f, height.toFloat())) {
            assertEquals(maxOf(224f, cover), controls, .001f)
        }
    }

    @Test fun emptyTransportAndRadioUseTheSameGateForMenusAndKeys() {
        for (cmd in listOf(Command.Full, Command.Lyrics, Command.Queue, Command.Order,
            Command.RepeatMode, Command.Toggle, Command.Previous, Command.Next, Command.Heart)) {
            assertFalse(cmd.available(false))
            assertTrue(cmd.available(true))
        }
        assertFalse(Command.Queue.available(true, radio = true))
        assertFalse(Command.Previous.available(true, radio = true))
        assertFalse(Command.Order.available(true, radio = true))
        assertFalse(Command.RepeatMode.available(true, radio = true))
        assertTrue(Command.Search.available(false))
        assertTrue(Command.Up.available(false))
    }

    @Test fun narrowerWindowsNeverIncreaseTransportTargets() {
        for (width in 180..900) {
            assertTrue(CapsulePlan(width.toFloat()).hit <= CapsulePlan(width+1f).hit)
            for (height in listOf(320f,490f,550f,800f)) {
                assertTrue(CompactPlayerPlan(width.toFloat(),height,false).scale <=
                    CompactPlayerPlan(width+1f,height,false).scale)
            }
        }
    }

    @Test fun switchesDependOnCapsuleWidth() {
        for (width in listOf(346,419,420,479,480,519,520,599,600,720)) {
            val p = CapsulePlan(width.toFloat())
            assertEquals(width >= 420, p.split)
            assertEquals(width >= 480, p.panels)
            assertEquals(width >= 520, p.order)
            assertEquals(if (width >= 600) 36 else p.hit, p.utilityHit)
            assertEquals(when { !p.split -> 8; width in 480..599 -> 3; else -> 6 }, p.utilityGap)
        }
    }

    @Test fun splitPlanKeepsFootersInsideViewport() {
        for (width in 640..2400 step 47) for (height in 450..1600 step 43) {
            val plan = SplitColumnPlan(width.toFloat(),height.toFloat())
            with(plan) {
                assertTrue(scale in .9f..1.2f)
                assertTrue(cover + 2 * inset <= half + .01f)
                assertTrue(cover > 0)
                assertTrue(!volume || cover >= 260f)
                val rows = (if (volume) 204 else 172) * scale
                val gaps = (if (volume) 81 else 56) * gapScale
                assertEquals(content, cover + rows + gaps + 2 * topPadding + 16 + 44, .01f)
            }
        }
        assertFalse(SplitColumnPlan(1280f,600f).volume)
        assertTrue(SplitColumnPlan(1280f,840f).volume)
    }

    @Test fun capsuleAlwaysReservesSpaceForMetadata() {
        for (width in 180..932) with(CapsulePlan(width.toFloat())) {
            val controls = (if (previous) 3 else 2) * hit + if (order) hit * 2 else 0
            val utilities = if (split) (if (panels) 3 else 1) * utilityHit + maxOf(32, utilityHit) else 0
            val gaps = (if (split) 10 else 0) + utilityGap * (if (panels) 2 else 1)
            val display = width - inset * 2 - controls - utilities - gaps -
                (if (cover) 41 else 0) - (if (favorite) 32 else 0) - (if (more) 32 else 0)
            assertTrue("width=$width text=$display", display >= 66)
            if (width >= 306) assertTrue(more)
            if (width >= 330) assertTrue(display >= 90)
            if (split) {
                // beta.13 reserved one extra 30 dp lyrics button on wide bars.
                val previousUtilities = (if (panels) 3 else 1) * hit + 32 + if (width >= 600) 30 else 0
                assertTrue("width=$width reduced title", utilities + gaps <= previousUtilities + 16)
            }
        }
    }

    @Test fun singleColumnCanShowAQueueRowAndTransportOnShortDesktop() {
        assertFalse(useSplitPlayer(1179f, 850f))
        assertTrue(useSplitPlayer(1180f, 850f))
        assertFalse(useSplitPlayer(1180f, 330f))
        for (width in listOf(320, 484, 544, 560, 1179)) for (height in 320..915) {
            for (panel in listOf(false, true)) with(CompactPlayerPlan(width.toFloat(), height.toFloat(), panel)) {
                assertTrue(heightNeeded <= height)
                assertTrue(this.width in 250f..420f)
                assertTrue(transport >= 44 && footer >= 34)
                assertEquals(height.toFloat(), available + reserved, .01f)
                if (panel) assertTrue(available >= 112)
                else assertTrue(cover <= available && cover <= this.width && cover >= 80)
            }
        }
        assertTrue(CompactPlayerPlan(540f, 270f, true).heightNeeded > 270)
        for (height in 320..760) with(CompactPlayerPlan(780f, height.toFloat(), true)) {
            assertTrue(expandFavorites || available >= 320f)
            if (height in 500..540) assertTrue(expandFavorites)
        }
    }
}

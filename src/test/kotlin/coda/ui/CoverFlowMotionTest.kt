// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.*

class CoverFlowMotionTest {
    @Test fun smallScrollDeltasAccumulateOnlyWithinOneGestureAndDirection() {
        val wheel = CoverWheel()
        assertEquals(0, wheel.step(.5f, 10))
        assertEquals(1, wheel.step(.5f, 20))
        assertEquals(0, wheel.step(.75f, 30))
        assertEquals(0, wheel.step(.25f, 400))
        assertEquals(0, wheel.step(-.75f, 410))
        assertEquals(-1, wheel.step(-.25f, 420))
        assertEquals(0, wheel.step(Float.NaN, 430))
        assertEquals(1, wheel.step(3f, 440))
    }

    @Test fun reducedMotionFollowsDragThenSettlesWithoutAFrameClock() = runBlocking {
        val motion = CoverFlowMotion(2)
        motion.drag(3.25f)
        motion.settle(3, animate = false)
        assertEquals(3.25f, motion.position)
        motion.finish(2.5f)
        motion.settle(3, animate = false)
        assertEquals(3f, motion.position)
        motion.settle(5, animate = false)
        assertEquals(5f, motion.position)
    }

    @Test fun depthChangesOnlyAtCrossingsAndMatchesContinuousDrawOrder() {
        val indices = (0..12).toList()
        val frames = (-128..1664).map { it / 128f }
        for (position in frames) {
            val anchor = coverDepthAnchor(position)
            assertEquals(indices.sortedBy { -abs(it - position) }, indices.sortedBy { -abs(it - anchor) },
                "position=$position")
        }
        assertEquals(2, (0 until 120).map { coverDepthAnchor(5f + it / 120f) }.distinct().size)
    }

    @Test fun sameSlotReleaseKeepsLastPointerSampleUntilSpringStarts() {
        val motion = CoverFlowMotion(4)
        val samples = mutableListOf<Float>()
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                samples.add(motion.position)
                check(samples.size < 300)
                return onFrame(samples.size * 16_000_000L)
            }
        }
        runBlocking(clock) {
            motion.drag(4.2f)
            motion.drag(4.375f)
            motion.settle(4)
            assertTrue(samples.isEmpty())
            assertEquals(0, motion.release)
            motion.finish()
            motion.finish()
            assertEquals(1, motion.release)
            assertEquals(4.375f, motion.position)
            motion.settle(4)
            assertEquals(4.375f, samples.first())
            assertTrue(samples.any { it > 4f && it < 4.375f })
            assertEquals(4f, motion.position)
        }
    }
}

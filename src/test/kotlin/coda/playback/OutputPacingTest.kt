// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import kotlin.test.*

class OutputPacingTest {
    @Test fun steadyConsumptionReducesDepthOnlyOnDevicesWithRoomForTheOriginalTarget() {
        for (rate in listOf(8000, 22050, 44100, 48000, 96000, 192000, 768000)) {
            val pace = OutputPacing()
            val front = OutputBuffer.Interactive
            val back = OutputBuffer.Background
            fun at(seconds: Int, mode: OutputBuffer, capacity: Int = rate, healthy: Boolean = true) =
                pace.target(mode, mode, capacity, rate, seconds * rate.toLong(), rate / 100L, healthy)
            assertEquals(front.target(rate, rate), at(0, front))
            assertEquals(front.target(rate, rate), at(5, front))
            assertEquals(front.target(rate, rate) - rate / 100, at(6, front))
            assertTrue(pace.trimmed)
            assertEquals(back.target(rate, rate), at(7, back))
            assertEquals(back.target(rate, rate) - rate / 100, at(13, back))
            assertEquals(back.target(rate, rate) - rate / 50, at(19, back))
            assertEquals(back.target(rate, rate), at(20, back, healthy = false))
            assertFalse(pace.trimmed)
            assertEquals(rate / 20, at(35, back, rate / 20))
            assertEquals(back.target(rate, rate), at(36, back))
            pace.reset()
            assertEquals(back.target(rate, rate), at(100, back))
        }
    }

    @Test fun remoteWorkerStartsOnTheRefillAfterRestoringNormalHeadroom() {
        val pace = OutputPacing()
        val mode = OutputBuffer.Background
        fun tick(at: Long) = pace.target(mode, mode, 9600, RATE, at, QUANTUM.toLong(), true)
        val wake = 13L * RATE
        tick(0)
        assertEquals(14 * QUANTUM, tick(wake))
        assertFalse(pace.prepareWorker(wake))
        assertEquals(16 * QUANTUM, tick(wake + QUANTUM))
        assertTrue(pace.prepareWorker(wake + QUANTUM))
        assertEquals(16 * QUANTUM, tick(wake + 2 * RATE))
        assertEquals(14 * QUANTUM, tick(wake + 13 * RATE))
    }

    @Test fun aDelaySpeedsUpPollingBeforeRequiringExtraBackgroundFrames() {
        val pace = OutputPacing()
        val mode = OutputBuffer.Background
        fun at(ms: Long, elapsed: Long, request: OutputBuffer = mode) =
            pace.target(mode, request, 9600, RATE, ms * 48, elapsed * 48, true)
        at(0, 10)
        assertEquals(14 * QUANTUM, at(12000, 10))
        assertEquals(16 * QUANTUM, at(12040, 40))
        assertTrue(pace.quick)
        assertEquals(4L, mode.pollMs(7680, 9600, RATE, pace.quick))
        at(13039, 10)
        assertTrue(pace.quick)
        at(13040, 1)
        assertFalse(pace.quick)
        assertEquals(8L, mode.pollMs(7680, 9600, RATE, pace.quick))
        assertEquals(20 * QUANTUM, at(23000, 80, OutputBuffer.BackgroundReserve))
        assertFalse(pace.trimmed)
        pace.reset()
        assertFalse(pace.quick)
    }

    @Test fun shortEndpointsGetMorePollsOnlyWhenAudioIsQueued() {
        for (rate in listOf(8000, 44100, 48000, 96000, 192000)) {
            val short = rate * 3 / 100
            for (mode in listOf(OutputBuffer.Interactive, OutputBuffer.Background)) {
                assertEquals(2L, mode.pollMs(short.toLong(), short, rate))
                assertEquals(4L, mode.pollMs(0L, short, rate))
                assertEquals(4L, mode.pollMs(short.toLong(), short + 1, rate))
            }
        }
    }

    @Test fun warmupWaitsForContinuousHeadroomAndRestartsAfterAStall() {
        val warm = WorkerWarmup()
        fun at(ms: Long, frames: Int = 6, stressed: Boolean = false, capacity: Int = 6): Boolean {
            val now = ms * 1_000_000
            warm.sample(now, frames * QUANTUM, capacity * QUANTUM, RATE, stressed)
            return warm.ready(now)
        }
        assertFalse(at(0))
        assertFalse(at(249))
        assertTrue(at(250))
        assertFalse(at(251, stressed = true))
        assertFalse(at(500))
        assertFalse(at(700, frames = 3))
        assertFalse(at(701))
        assertTrue(at(951))
        warm.reset()
        assertFalse(at(1000, 1, capacity = 1))
        assertTrue(at(1250, 1, capacity = 1))
        assertFalse(at(1251, 0, capacity = 2))
    }
}

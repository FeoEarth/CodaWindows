// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import java.io.ByteArrayInputStream
import java.io.File
import coda.core.QueueItem
import coda.core.Selection
import coda.core.Song
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PlaybackBufferTest {
    @Test fun firstAudibleUpdateProtectsOnlyTheNextThreeQuartersOfASecond() {
        for (rate in listOf(8000, 44100, 47999, 48000, 192000, 768000)) {
            val reserve = OutputReserve()
            val start = rate * 2L
            val end = start + rate * 3L / 4
            fun at(frame: Long, mode: OutputBuffer = OutputBuffer.Interactive, active: Boolean = true) =
                reserve.target(mode, active, frame, 0, rate = rate)
            assertEquals(OutputBuffer.Interactive, at(start - 1))
            reserve.prepareForFirstPlayback()
            reserve.prepareForWindowChange()
            assertEquals(OutputBuffer.Quiet, at(start))
            assertEquals(rate / 25, at(end - 1).target(rate / 25, rate))
            assertEquals(OutputBuffer.Quiet, at(end - 1))
            assertEquals(OutputBuffer.Interactive, at(end))
            reserve.prepareForFirstPlayback()
            assertEquals(OutputBuffer.Interactive, at(end + 1, active = false))
            assertEquals(OutputBuffer.Interactive, at(end + 2))
            reserve.prepareForFirstPlayback()
            assertEquals(OutputBuffer.Background, at(end + 3, OutputBuffer.Background))
            assertEquals(OutputBuffer.Interactive, at(end + 4))
        }
    }

    @Test fun firstPlaybackAndFirstPlayerKeepBothDeadlinesInEitherOrder() {
        for (playerFirst in listOf(true, false)) {
            val reserve = OutputReserve()
            fun at(ms: Long) = reserve.target(OutputBuffer.Interactive, true, ms * 48, 0)
            if (playerFirst) reserve.prepareForWindowChange(firstPlayer = true)
            reserve.prepareForFirstPlayback()
            if (!playerFirst) reserve.prepareForWindowChange(firstPlayer = true)
            reserve.prepareForWindowChange()
            assertEquals(OutputBuffer.Quiet, at(0))
            assertEquals(OutputBuffer.Quiet, at(749))
            assertEquals(OutputBuffer.Reserve, at(750))
            assertEquals(OutputBuffer.Reserve, at(7999))
            assertEquals(OutputBuffer.Interactive, at(8000))
        }
    }

    @Test fun firstSoftwarePlayerOpeningCoversALateFrameThenReturnsToNormal() {
        for (rate in listOf(44100, 48000, 192000)) {
            val reserve = OutputReserve()
            val start = rate * 3L
            fun at(ms: Int, active: Boolean = true) = reserve.target(OutputBuffer.Interactive, active,
                start + ms * rate.toLong() / 1000, 0, rate = rate)
            reserve.prepareForWindowChange()
            reserve.prepareForWindowChange(firstPlayer = true)
            reserve.prepareForWindowChange()
            assertEquals(OutputBuffer.Quiet, at(0))
            assertEquals(OutputBuffer.Quiet, at(499))
            assertEquals(OutputBuffer.Reserve, at(500))
            assertEquals(OutputBuffer.Reserve, at(7486))
            assertEquals(OutputBuffer.Reserve, at(7999))
            assertEquals(OutputBuffer.Interactive, at(8000))
            reserve.prepareForWindowChange(firstPlayer = true)
            assertEquals(OutputBuffer.Quiet, at(9000))
            assertEquals(OutputBuffer.Interactive, at(9010, active = false))
            assertEquals(OutputBuffer.Interactive, at(9020))
        }
    }

    @Test fun aSlowFirstRenderTemporarilyProtectsAgainstTheNextLongFrame() {
        for (rate in listOf(44100, 48000, 192000)) {
            val reserve = OutputReserve()
            fun at(ms: Int, late: Int = 0) = reserve.target(OutputBuffer.Interactive, true,
                ms * rate.toLong() / 1000, late.toLong(), rate = rate)
            reserve.prepareForWindowChange(firstPlayer = true)
            assertEquals(OutputBuffer.Quiet, at(0))
            assertEquals(OutputBuffer.Reserve, at(550, rate / 25 - 1))
            assertEquals(OutputBuffer.Quiet, at(1544, rate / 25))
            reserve.prepareForWindowChange()
            assertEquals(OutputBuffer.Quiet, at(3597, rate * 41 / 1000))
            // The 97.56 ms stall at 6.23 s previously depleted 80.44 ms.
            val headroom = at(6210).target(rate, rate) - rate / 100
            assertTrue(headroom >= rate * 98 / 1000)
            assertEquals(OutputBuffer.Quiet, at(6226, rate * 98 / 1000))
            assertEquals(OutputBuffer.Quiet, at(7999))
            assertEquals(OutputBuffer.Reserve, at(8000))
            assertEquals(OutputBuffer.Interactive, at(19000))
        }
    }

    @Test fun clusteredRenderStallsCanCoverALongerDelayOnlyDuringTheFirstOpening() {
        for (rate in listOf(8000, 11025, 44100, 48000, 192000, 768000)) {
            val reserve = OutputReserve()
            val normal = OutputBuffer.Interactive
            val slow = (rate + 24L) / 25
            val start = 3L * rate
            fun at(frame: Long, late: Long = 0, active: Boolean = true) =
                reserve.target(normal, active, frame, late, rate = rate)
            reserve.prepareForWindowChange(firstPlayer = true)
            assertEquals(OutputBuffer.Quiet, at(start))
            assertEquals(OutputBuffer.Reserve, at(start + rate, slow - 1))
            assertEquals(OutputBuffer.Quiet, at(start + 2L * rate, slow))
            assertEquals(OutputBuffer.Quiet, at(start + 3L * rate + 1, slow))
            assertEquals(OutputBuffer.RenderBurst, at(start + 4L * rate + 1, slow))
            // A 130.08 ms refill previously drained the 114.06 ms remaining
            // after two stalls. Leave room for up to one whole write quantum.
            val target = at(start + 6L * rate)
            assertEquals(rate * 15 / 100, target.target(rate, rate))
            assertTrue(target.target(rate, rate) - rate / 100 >= rate * 131 / 1000)
            assertEquals(rate / 20, target.target(rate / 20, rate))
            reserve.prepareForWindowChange()
            assertEquals(OutputBuffer.RenderBurst, at(start + 8L * rate - 1))
            assertEquals(OutputBuffer.Quiet, at(start + 8L * rate))
            assertEquals(OutputBuffer.Reserve, at(start + 9L * rate))
            assertEquals(normal, at(start + 18L * rate))
            // A reopened device primes at frame zero before its clock runs.
            assertEquals(normal, at(0, active = false))
            reserve.prepareForWindowChange(firstPlayer = true)
            assertEquals(OutputBuffer.Quiet, at(0))
            assertEquals(OutputBuffer.Reserve, at(rate.toLong()))
            assertEquals(OutputBuffer.Quiet, at(2L * rate, slow))
            assertEquals(OutputBuffer.RenderBurst, at(2L * rate + slow, slow))
            assertEquals(normal, at(0, active = false))
            assertEquals(normal, at(1))
        }
    }

    @Test fun onlyADeepBackgroundQueueAllowsSlowerPolling() {
        for (rate in listOf(8000, 22050, 44100, 48000, 96000, 192000, 768000)) {
            val deep = rate * 15 / 100
            val ready = rate * 12L / 100
            for (buffer in OutputBuffer.entries) {
                assertEquals(4L,buffer.pollMs(ready, deep, rate, recovering = true))
                assertEquals(4L,buffer.pollMs(ready, deep - 1, rate))
                assertEquals(4L,buffer.pollMs(ready - 1, deep, rate))
                assertEquals(if (buffer == OutputBuffer.Background) 8L else 4L,
                    buffer.pollMs(ready,deep,rate))
            }
        }
    }

    @Test fun extraBackgroundPaddingIsTemporaryAndNeverExceedsTheActualCapacity() {
        for (rate in listOf(8000, 11025, 44100, 48000, 192000, 768000)) {
            val reserve = OutputReserve()
            val ordinary = OutputBuffer.Background
            val extra = OutputBuffer.BackgroundReserve
            val delay = rate * 2L / 25
            fun at(frame: Long, late: Long = 0, active: Boolean = true) =
                reserve.target(ordinary, active, frame, late, rate = rate)
            assertEquals(ordinary, at(0, delay - 1))
            assertEquals(extra, at(delay, delay))
            assertEquals(extra, at(delay + rate - 1))
            assertEquals(ordinary, at(delay + rate))
            assertEquals(rate / 5, extra.target(rate, rate))
            for (capacity in listOf(1, rate / 50, rate / 10, rate * 16 / 100, rate * 18 / 100))
                assertEquals(capacity, extra.target(capacity, rate))
            assertEquals(extra, at(2L * rate, delay))
            assertEquals(ordinary, at(0, active = false))
            assertEquals(ordinary, at(1))
            assertEquals(extra, at(delay, delay))
            assertEquals(OutputBuffer.Interactive,
                reserve.target(OutputBuffer.Interactive, true, delay + 1, 0, rate = rate))
            assertEquals(ordinary, at(delay + 2))
        }
    }

    @Test fun loudnessWindowStopsAtTheSameSampleWithoutRetainingLaterBlocks() {
        val levels = MixLevels(RATE,true)
        repeat(14 * RATE - 1) { levels.feed(.15 * sin(it * PI * .02)) }
        assertFalse(levels.complete)
        levels.feed(.1)
        assertTrue(levels.complete)
        val first = levels.finish()
        assertEquals(14.0,first.duration,0.0)
        assertNotNull(first.lufs)
        repeat(RATE) { levels.feed(1.0) }
        assertEquals(first,levels.finish())
    }

    @Test fun warmupAndLateCancellationCannotRefillAParkedPool() {
        val pool = PcmBlockPool(100, 12)
        pool.prepare(8)
        assertEquals(8, pool.available)
        val borrowed = List(5) { pool.acquire(100) }
        assertEquals(3, pool.available)
        pool.retain(2)
        pool.clear()
        borrowed.forEach(pool::release)
        pool.prepare(12)
        assertEquals(2, pool.available)
        pool.retain(0)
        assertEquals(0, pool.available)
        pool.release(pool.acquire(100))
        assertEquals(0, pool.available)
        pool.retain()
        pool.prepare(24)
        assertEquals(12, pool.available)
    }

    @Test fun meterRetiresOnlyAtTheFinalReaderAndCanRestart() {
        var idle = 0
        val source = PlaybackSpectrumSource { idle++ }
        val first = source.openReader()
        val other = source.openReader()
        first.close()
        first.close()
        assertEquals(0, idle)
        other.close()
        assertEquals(1, idle)
        source.openReader().close()
        assertEquals(2, idle)
    }

    @Test fun windowChangesOnlyProtectTheNextHalfSecondOfActiveForegroundAudio() {
        val reserve = OutputReserve()
        val normal = OutputBuffer.Interactive
        fun target(consumed: Long, mode: OutputBuffer = normal, active: Boolean = true) =
            reserve.target(mode, active, consumed, 0)
        reserve.prepareForWindowChange()
        assertEquals(normal, target(0, active = false))
        assertEquals(normal, target(1))
        reserve.prepareForWindowChange()
        assertEquals(OutputBuffer.Background, target(2, OutputBuffer.Background))
        assertEquals(normal, target(3))
        reserve.prepareForWindowChange()
        assertEquals(OutputBuffer.Quiet, target(4))
        assertEquals(6 * QUANTUM, target(5).target(6 * QUANTUM))
        assertEquals(OutputBuffer.Quiet, target(3L + RATE / 2))
        assertEquals(normal, target(4L + RATE / 2))
        reserve.prepareForWindowChange()
        assertEquals(OutputBuffer.Quiet, target(RATE.toLong()))
        assertEquals(normal, target(0, active = false))
        assertEquals(normal, target(1))
        // A short transition must not cut short recovery from a real underrun.
        reserve.target(normal, true, 2, 6L * QUANTUM, emptied = true)
        reserve.prepareForWindowChange()
        assertEquals(OutputBuffer.Quiet, target(3))
        assertEquals(OutputBuffer.Quiet, target(60L * RATE + 1))
        assertEquals(normal, target(60L * RATE + 2))
    }

    @Test fun intermittentSchedulingStallsDoNotDrainTheForegroundQueue() {
        val reserve = OutputReserve()
        var queued = OutputBuffer.Interactive.target(BACKGROUND_FRAMES)
        var consumed = 0L
        fun refill(frames: Int) {
            assertTrue("Needed $frames frames but only $queued were queued", frames <= queued)
            queued -= frames
            consumed += frames
            val late = if (frames > 2 * QUANTUM) frames.toLong() else 0L
            val target = reserve.target(OutputBuffer.Interactive, true, consumed, late).target(BACKGROUND_FRAMES)
            while (target - queued >= QUANTUM) queued += QUANTUM
            assertTrue(queued <= 9 * QUANTUM)
        }
        // Replay measured delays with ordinary 10 ms blocks between them.
        fun steady(ms: Int) = repeat(ms / 10) { refill(QUANTUM) }
        fun stall(micros: Long) = refill((micros * RATE / 1_000_000).toInt())
        stall(49_279)
        steady(1_060)
        stall(33_130)
        steady(30_030)
        stall(33_759)
        steady(9_170)
        stall(63_508)
        steady(12_100)
        assertTrue(queued in 5 * QUANTUM..6 * QUANTUM)
    }

    @Test fun reserveHistoryExpiresAndDoesNotCrossSeeksOrBackgroundTransitions() {
        val reserve = OutputReserve()
        fun interval(seconds: Int, blocks: Int = 0, mode: OutputBuffer = OutputBuffer.Interactive,
                     active: Boolean = true) = reserve.target(mode, active, seconds.toLong() * RATE, blocks.toLong() * QUANTUM)
        assertEquals(OutputBuffer.Reserve, interval(1, 3))
        assertEquals(OutputBuffer.Interactive, interval(3))
        assertEquals(OutputBuffer.Reserve, interval(40, 3))
        assertEquals(OutputBuffer.Reserve, interval(51))
        assertEquals(OutputBuffer.Interactive, interval(52))
        assertEquals(OutputBuffer.Reserve, interval(101, 3))
        assertEquals(OutputBuffer.Interactive, interval(103))
        assertEquals(OutputBuffer.Interactive, interval(0, active = false))
        assertEquals(OutputBuffer.Reserve, interval(1, 4))
        assertEquals(OutputBuffer.Interactive, interval(3))
        for (mode in listOf(OutputBuffer.Quiet, OutputBuffer.Background)) {
            assertEquals(mode, interval(4, 6, mode))
            assertEquals(OutputBuffer.Interactive, interval(5))
            assertEquals(OutputBuffer.Reserve, interval(6, 4))
            assertEquals(OutputBuffer.Interactive, interval(8))
        }
    }

    @Test fun recoveryNeedsAHealthyQueueAndExpiresInDeviceFrames() {
        val reserve = OutputReserve()
        val normal = OutputBuffer.Interactive
        assertEquals(normal, reserve.target(normal, true, RATE.toLong(), 0, emptied = true))
        assertEquals(OutputBuffer.Quiet, reserve.target(normal, true, 2L * RATE, 6L * QUANTUM, emptied = true))
        assertEquals(OutputBuffer.Background, reserve.target(OutputBuffer.Background, true, 3L * RATE, 0))
        assertEquals(OutputBuffer.Quiet, reserve.target(normal, true, 35L * RATE, 9L * QUANTUM))
        assertEquals(OutputBuffer.Quiet, reserve.target(normal, true, 62L * RATE - 1, 0))
        assertEquals(normal, reserve.target(normal, true, 62L * RATE, 0))
        assertEquals(OutputBuffer.Quiet, reserve.target(normal, true, 65L * RATE, 6L * QUANTUM, emptied = true))
        assertEquals(normal, reserve.target(normal, false, 0, 0))
        assertEquals(normal, reserve.target(normal, true, 1, 0))
    }

    @Test fun analysisWindowPreservesFragmentedSamplesAndPadsOnlyTheFinalTail() {
        val window = AnalysisWindow()
        val size = window.samples.size
        val tail = MIX_RATE + 3
        val pcm = FloatArray(size + tail) { (it % 997 - 498) / 512f }
        val bytes = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(pcm)
        val input = object : ByteArrayInputStream(bytes.array()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(173, len))
        }
        assertEquals(size, window.read(input))
        assertArrayEquals(pcm.copyOf(size), window.samples, 0f)
        assertEquals(tail, window.read(input))
        assertArrayEquals(pcm.copyOfRange(size, pcm.size).copyOf(size), window.samples, 0f)
        assertEquals(0, window.read(input))
    }

    @Test fun poolReusesOnlyReturnedFullBlocksAndKeepsExactTailLengths() {
        val size = QUANTUM * 4
        val pool = PcmBlockPool(size, 1)
        val first = pool.acquire(size)
        val second = pool.acquire(size)
        assertNotSame(first, second)
        pool.release(first)
        val tail = pool.acquire(2)
        assertEquals(2, tail.size)
        pool.release(tail)
        pool.release(second)
        assertSame(first, pool.acquire(size))
        assertNotSame(second, pool.acquire(size))
    }

    @Test fun sixPendingOutputBlocksCanRotateWithoutAllocatingAnotherBlock() {
        val size = QUANTUM * 2
        val pool = PcmBlockPool(size, 6)
        val pending = Array(6) { pool.acquire(size).apply { fill(it.toFloat()) } }
        repeat(600) { frame ->
            val index = frame % pending.size
            val consumed = pending[index]
            assertTrue(consumed.all { it == frame.toFloat() })
            pool.release(consumed)
            pending[index] = pool.acquire(size).apply { fill((frame + pending.size).toFloat()) }
            assertSame(consumed, pending[index])
        }
    }

    @Test fun retiringOneDeckNeverReusesAnOutstandingMarkerOrSpectrumBuffer() = runBlocking {
        val decoder = Decoder(File("."))
        fun deck(id: String) = Deck(QueueItem(Song("local", id, id)), Selection(), 0, false,
            decoder, this, { _, _ -> }) { awaitCancellation() }
        val first = deck("one")
        val second = deck("two")
        try {
            val start = first.marker(480, 17, "second")
            val pending = first.marker(123, 95, "incoming")
            start.samples = FloatArray(960)
            start.through = 9999
            pending.samples = FloatArray(246) { 3f }
            assertNotSame(start,pending)
            first.recycle(start)
            val reused = first.marker(120)
            assertSame(start,reused)
            assertEquals(0L,reused.through)
            assertNull(reused.target)
            assertNull(reused.samples)
            assertNull(reused.mixPercent)
            assertEquals(120,reused.frames)
            assertEquals(123,pending.frames)
            assertEquals("incoming",pending.target)
            assertEquals(95,pending.mixPercent)
            assertTrue(pending.samples!!.all { it == 3f })
            first.cancel()
            first.recycle(pending)
            assertNotSame(pending,second.marker(123))
            val held = decoder.buffers.acquire(QUANTUM * 4)
            decoder.buffers.release(held)
            decoder.buffers.clear()
            assertNotSame(held,decoder.buffers.acquire(QUANTUM * 4))
        } finally {
            first.cancel()
            second.cancel()
        }
    }

    @Test fun nextAnalysisPassOverwritesThePreviousWindowIncludingTheSilentTail() {
        val window = AnalysisWindow()
        window.samples.fill(0.75f)
        val values = floatArrayOf(.15f, -.32f, .4f)
        val bytes = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bytes.asFloatBuffer().put(values)
        assertEquals(values.size, window.read(ByteArrayInputStream(bytes.array())))
        assertArrayEquals(values, window.samples.copyOf(values.size), 0f)
        for (i in values.size until window.samples.size) if (window.samples[i] != 0f) fail("Stale PCM at $i")
    }

    @Test fun spectrumCopiesSplitHopsBeforeStereoBuffersAreReused() {
        val source = PlaybackSpectrumSource()
        source.selectTrack("tone")
        source.openReader().use { reader ->
            val mono = FloatArray(1024) { sin(2 * PI * 545 * it / RATE).toFloat() * .5f }
            val expected = SpectrumAnalyzer(1024).apply { reset(RATE) }.analyze(mono, 512)
            assertTrue(expected.any { it > 0f })
            PlaybackSpectrum(source).use { spectrum ->
                var offset = 0
                for (frames in intArrayOf(480, 480, 64)) {
                    val pcm = FloatArray(frames * 2) { if (it % 2 == 0) mono[offset + it / 2] * 2 else 0f }
                    spectrum.accept(pcm)
                    pcm.fill(0f)
                    offset += frames
                }
                val received = System.nanoTime()
                repeat(200) {
                    val actual = reader.levels(received, "tone")
                    if (actual != null) {
                        assertArrayEquals(expected, actual, 0f)
                        return
                    }
                    Thread.sleep(5)
                }
                fail("No spectrum frame for two complete hops")
            }
        }
    }
}

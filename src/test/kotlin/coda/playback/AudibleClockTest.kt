// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.QueueItem
import coda.core.Selection
import coda.core.Song
import kotlin.system.measureNanoTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AudibleClockTest {
    @Test fun onlyTheObservedTickAllocatesPlayback() {
        val clock = AudibleClock()
        val start = Playback(positionMs = 1, durationMs = 180_000)
        assertSame(start, clock.take(start))
        clock.offer("slot", Selection("hq"), 180_000, 180_010, "src", "FLAC", "pin", true, 10, "flac", 20, "下一首")
        clock.offer("slot", Selection("hq"), 180_000, 180_010, "src", "FLAC", "pin", true, 40, "flac", 20, "下一首")
        val heard = clock.take(start)
        assertEquals(40, heard.positionMs)
        assertEquals("FLAC", heard.resolvedQuality)
        assertEquals("src", heard.resolvedProvider)
        assertEquals("pin", heard.resolvedPin)
        assertEquals(true, heard.preview)
        assertEquals(20, heard.mixPercent)
        assertEquals("下一首", heard.mixTarget)
        assertSame(heard, clock.take(heard))
        clock.offer("slot", Selection("hq"), 180_000, 180_010, "src", "FLAC", "pin", true, 40, "flac", 20, "下一首")
        assertSame(heard, clock.take(heard))

        val outgoing = Playback(currentId = "a", positionMs = 1_000, durationMs = 180_000, selection = Selection("old"))
        clock.offer("a", Selection("old"), 180_000, 0, "src", "old", "old-pin", false, 179_000, "flac", null, null)
        val incoming = outgoing.copy(currentId = "b", positionMs = 0, selection = Selection(), durationMs = 200_000,
            resolvedProvider = "", resolvedQuality = "", resolvedPin = "", format = "", preview = false)
        val published = clock.take(incoming)
        assertEquals("b", published.currentId)
        assertEquals(0, published.positionMs)
        assertEquals(Selection(), published.selection)
        assertSame(published, clock.take(published))
        clock.offer("b", Selection(), 200_000, 0, "", "", "", false, 0, "", null, null)
        clock.clear()
        assertSame(published, clock.take(published))
        clock.offer("b", Selection("next"), 200_000, 0, "next", "HQ", "", false, 0, "", null, null)
        val moved = clock.apply(outgoing)
        assertEquals("b", moved.currentId)
        assertEquals("HQ", moved.resolvedQuality)
    }

    @Test fun sameTimeStillPublishesEachChangedOutputField() {
        val clock = AudibleClock()
        val current = Playback(currentId = "slot", positionMs = 3_000, durationMs = 180_000)
        fun publish(next: Playback): Playback {
            clock.offer(checkNotNull(next.currentId), next.selection, next.durationMs, next.decodedDurationMs,
                next.resolvedProvider, next.resolvedQuality, next.resolvedPin, next.preview, next.positionMs,
                next.format, next.mixPercent, next.mixTarget)
            return clock.take(current)
        }
        assertSame(current, publish(current))
        for (next in listOf(
            current.copy(selection = Selection("flac")), current.copy(durationMs = 180_020),
            current.copy(decodedDurationMs = 180_010), current.copy(resolvedProvider = "local"),
            current.copy(resolvedQuality = "HQ"), current.copy(resolvedPin = "pin"),
            current.copy(preview = true), current.copy(format = "flac"),
            current.copy(mixPercent = 0), current.copy(mixTarget = "下一首"),
        )) {
            assertEquals(next, publish(next))
            assertSame(current, clock.take(current))
        }
        assertSame(current, publish(current.copy(currentId = "old")))
        clock.offer("new", current.selection, current.durationMs, 0, "", "", "", false, current.positionMs, "", null, null)
        assertEquals(current.copy(currentId = "new"), clock.apply(current))
    }

    @Test fun coalescedTicksAdvanceTheSameQueueItem() {
        val queue = List(200) { QueueItem(Song("local", it.toString(), "曲$it")) }
        val id = queue.first().id
        val playing = Playback(queue, id, playing = true, durationMs = 180_000)
        val frames = 30_000
        fun eagerRun(): Long {
            var state = playing
            val elapsed = measureNanoTime {
                repeat(frames) { state = state.copy(positionMs = it.toLong()) }
            }
            assertEquals(frames - 1L, state.positionMs)
            return elapsed
        }
        fun foldedRun(): Long {
            var state = playing
            val gate = AudibleClock()
            var updates = 0
            val elapsed = measureNanoTime {
                repeat(frames) { index ->
                    gate.offer(id, playing.selection, playing.durationMs, 0, "", "", "", false, index.toLong(), "", null, null)
                    if (index % 3 == 2) {
                        val next = gate.take(state)
                        if (next !== state) updates++
                        state = next
                    }
                }
            }
            assertEquals(frames / 3, updates)
            assertEquals(playing.copy(positionMs = frames - 1L), state)
            return elapsed
        }
        // Sub-millisecond runs can time a JIT transition or a scheduler pause.
        // Warm both loops and give each side the first run in alternating pairs.
        repeat(6) { eagerRun(); foldedRun() }
        val samples = List(11) { index ->
            if (index % 2 == 0) eagerRun() to foldedRun()
            else {
                val folded = foldedRun()
                eagerRun() to folded
            }
        }
        val eager = samples.map { it.first }.sorted()[samples.size / 2]
        val folded = samples.map { it.second }.sorted()[samples.size / 2]
        println("playback-clock eagerNs=$eager foldedNs=$folded frames=$frames")
        assertTrue(folded < eager * 2, "folded $folded ns, eager $eager ns")
    }
}

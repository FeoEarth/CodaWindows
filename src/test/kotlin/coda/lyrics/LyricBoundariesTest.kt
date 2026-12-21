// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class LyricBoundariesTest {
    @Test fun workspacesAreExclusiveBoundedAndCannotCrossAClear() {
        val pool = LyricBoundaryPool()
        val first = pool.use(65) { it }
        assertEquals(128, first.capacity)
        pool.use(81) { next ->
            assertSame(first,next)
            pool.use(65) { assertNotSame(next, it) }
            pool.clear()
        }
        assertNotSame(first,pool.use(65) { it })
        assertNotSame(pool.use(2049) { it },pool.use(2049) { it })
        assertFailsWith<IllegalStateException> { pool.use(65) { error("failed") } }
        pool.use(65) { assertEquals(128, it.capacity) }
    }

    @Test fun aFullPoolCanGrowToReuseLongerSongsWithoutLosingItsSmallerFit() {
        val pool = LyricBoundaryPool()
        pool.use(32) { }
        val medium = pool.use(120) { it }
        val long = pool.use(680) { it }
        repeat(4) {
            assertSame(medium,pool.use(64) { it })
            assertSame(long,pool.use(800) { it })
        }
        pool.use(64) { first ->
            pool.use(800) { second -> assertNotSame(first,second) }
        }
        assertSame(long,pool.use(1024) { it })
    }

    @Test fun coldPreparationDoesNotAlterAnyPreviouslyPublishedTimeline() {
        val transcript = Transcript("song", listOf(
            LyricLine(2500,"third",duration = 1200),
            LyricLine(1000,"second",duration = 1500,background = true),
            LyricLine(1000,"first",duration = 1500),
        ))
        val view = transcript.viewport
        val before = view.timeline.position(1.0)
        assertEquals(2, before.focus)
        assertEquals(listOf(1,2), before.active.toList())
        assertEquals(0, view.timeline.position(2.5).focus)
        Executors.newFixedThreadPool(4).use { workers ->
            val tasks = List(48) { n ->
                workers.submit {
                    val rows = List(65 + 13 * n) { LyricLine(it * 600L, "row$it", duration = 500) }
                    val next = LyricPlaybackTimeline(rows)
                    for (i in rows.indices) assertEquals(i,next.position(i * .6).focus)
                    assertSame(view, transcript.viewport)
                    assertSame(before, view.timeline.position(1.0))
                    assertEquals(listOf(1,2),before.active.toList())
                }
            }
            tasks.forEach { it.get(10,TimeUnit.SECONDS) }
        }
    }

    @Test fun simultaneousMalformedOverlapsKeepOnlyTheNewestThirtyTwoIndices() {
        val view = LyricPlaybackTimeline(List(200) { LyricLine(500, "$it", duration = 2000) })
        val cursor = view.position(.5)
        assertEquals((168..199).toList(),cursor.active.toList())
        assertEquals(199,cursor.focus)
        assertEquals(setOf(199),view.position(2.5).active)
    }
}

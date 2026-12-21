// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.Playback
import coda.core.QueueItem
import coda.core.Repeat
import coda.core.Selection
import coda.core.Song
import kotlin.test.*

class PreloadTest {
    private val a = QueueItem(Song("first", "1", "A"))
    private val b = QueueItem(Song("second", "2", "B"))
    private val local = QueueItem(Song("local", "3", "C"))
    private val p = Playback(listOf(a,b), a.id, playing = true, durationMs = 100_000, positionMs = 80_000)
    private val mix = MixOptions(preload = 90)
    private val now = 500_000L
    private fun Playback.hint(ready: Boolean = false) = upcomingSource(mix,ready,now)

    @Test fun onlyAnUpcomingOnlineHandoffCanExtendARecentlyUsedSession() {
        assertEquals("second",p.hint())
        assertNull(p.hint(ready = true))
        assertNull(p.copy(playing = false).hint())
        assertNull(p.copy(sleepAtEnd = true).hint())
        assertNull(p.copy(positionMs = 0).hint())
        assertNull(p.copy(durationMs = 0).hint())
        assertNull(p.copy(mixPercent = 10).hint())
        assertNull(p.copy(queue = listOf(a,local)).hint())
        assertNull(p.copy(currentId = b.id).hint())
        assertEquals("first",p.copy(currentId = b.id,repeat = Repeat.ALL).hint())
        assertEquals("first",p.copy(repeat = Repeat.ONE).hint())
        assertNull(p.copy(repeat = Repeat.ONE,selection = Selection(provider = "local")).hint())
        assertEquals("second",p.copy(repeat = Repeat.ONE,radioSource = "station").hint())
        assertEquals("second",p.copy(positionMs = 0, autoMix = true).hint())
        assertNull(p.copy(positionMs = 0,autoMix = true,repeat = Repeat.ONE).hint())
        val lx = p.copy(resolvedProvider = "lx:sample",positionMs = 91_000)
        assertEquals("second",lx.hint())
        assertEquals("lx:sample",lx.copy(queue = listOf(a,QueueItem(a.song))).hint())
    }

    @Test fun countdownLeavesUncertainHandoffsAndMixWindowsIntact() {
        val until = now + 5_000
        assertFalse(timerAllowsPreload(12_000,null,until,now))
        assertTrue(timerAllowsPreload(7_000,null,until,now))
        assertTrue(timerAllowsPreload(2_000,null,until,now))
        assertTrue(timerAllowsPreload(12_000,null,null,now))
        assertTrue(timerAllowsPreload(12_000,mix,until,now))
        val timed = p.copy(sleepUntilMs = until)
        assertNull(timed.hint())
        assertEquals("second",timed.copy(sleepUntilMs = null).hint())
        assertEquals("second",timed.copy(autoMix = true).hint())
    }
}

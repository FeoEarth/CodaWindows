// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import coda.core.Playback
import kotlin.test.*

class BackgroundRecoveryTest {
    private val recovery = BackgroundRecovery()
    private val playing = Playback(playing = true)
    private val second = 1_000_000_000L

    private fun sample(seconds: IntRange, state: Playback = playing, since: Long? = 0L, paging: Boolean = false) {
        for (time in seconds) recovery.sample(time * second, state, since, paging)
    }

    @Test fun oneWarningRelaxesImmediatelyThenRetriesInTheSameMinimize() {
        assertTrue(recovery.allowed)
        recovery.warn(empty = false)
        assertFalse(recovery.allowed)
        sample(0..29)
        assertFalse(recovery.allowed)
        sample(30..34)
        assertTrue(recovery.allowed)
        assertEquals(4, recovery.steps)
        for (i in 1..4) {
            sample(30 + 5 * i..34 + 5 * i)
            assertEquals(4 - i, recovery.steps)
        }
    }

    @Test fun aLesserWarningCannotShortenTheProtectionAfterAFullDrain() {
        recovery.warn(empty = true)
        sample(0..9)
        recovery.warn(empty = false)
        sample(10..69)
        assertFalse(recovery.allowed)
        sample(70..70)
        assertTrue(recovery.allowed)
    }

    @Test fun repeatedFailuresBackOffOncePerAttemptAndResetAfterTwoMinutesOfSuccess() {
        for ((start, wait) in listOf(0 to 30, 31 to 60, 92 to 120, 213 to 120, 454 to 30)) {
            recovery.warn(empty = false)
            recovery.warn(empty = false)
            sample(start until start + wait)
            assertFalse(recovery.allowed)
            sample(start + wait..start + wait)
            assertTrue(recovery.allowed)
            if (start == 213) sample(334..453)
        }
    }

    @Test fun deviceFailureAndLoadingDoNotCountAsPauseOrPlayback() {
        recovery.warn(empty = false)
        sample(0..25)
        sample(26..40, Playback(error = "音频设备正被占用"), since = null)
        sample(41..52, playing.copy(loading = true))
        sample(53..55, playing.copy(switching = true))
        sample(56..90, since = null)
        assertFalse(recovery.allowed)
        sample(91..105, since = 91 * second)
        // A device replacement between samples also resets the clock.
        sample(106..135, since = 106 * second)
        assertFalse(recovery.allowed)
        sample(136..136, since = 106 * second)
        assertTrue(recovery.allowed)
    }

    @Test fun pauseHasItsOwnDelayAndDoesNotInheritPlayingTime() {
        recovery.warn(empty = true)
        sample(0..20)
        sample(21..27, Playback(), since = null)
        assertFalse(recovery.allowed)
        sample(28..28, Playback(), since = null)
        assertTrue(recovery.allowed)
    }

    @Test fun pagingAndSleepInterruptRecoveryAndBusySamplesPauseTightening() {
        recovery.suspendForPaging()
        sample(0..40, paging = true)
        assertFalse(recovery.allowed)
        sample(41..65)
        sample(400..429)
        assertFalse(recovery.allowed)
        sample(430..431)
        assertTrue(recovery.allowed)
        sample(432..440, paging = true)
        assertEquals(4, recovery.steps)
        sample(441..445)
        assertEquals(3, recovery.steps)
        recovery.warn(empty = true)
        assertFalse(recovery.allowed)
        sample(446..565)
        assertFalse(recovery.allowed)
        sample(566..566)
        assertTrue(recovery.allowed)
        assertEquals(4, recovery.steps)
    }
}

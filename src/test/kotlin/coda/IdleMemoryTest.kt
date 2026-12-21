// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.system.scarceMemory
import coda.ui.WindowActivity
import coda.ui.idleMinutes
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

class IdleMemoryTest {
    private val second = 1_000_000_000L
    private val mib = 1L shl 20
    private val prefs = Preferences.userRoot().node("/coda-test/" + UUID.randomUUID())
    @AfterTest fun clean() { prefs.removeNode() }

    @Test fun visibleWindowOnlyDegradesOncePerIdlePeriod() {
        val activity = WindowActivity(prefs)
        assertFalse(activity.enabled)
        assertEquals(5, activity.minutes)
        assertEquals(0, activity.remainingMillis(999 * second))
        assertFalse(activity.quiet)
        activity.detect(true)
        activity.interact(0)
        assertEquals(1000L, activity.remainingMillis(299 * second))
        activity.interact(299 * second)
        assertEquals(299000L, activity.remainingMillis(300 * second))
        assertEquals(1L, activity.remainingMillis(599 * second - 1L))
        assertFalse(activity.quiet)
        assertEquals(0L, activity.remainingMillis(599 * second))
        assertTrue(activity.quiet)
        activity.interact(701 * second)
        assertFalse(activity.quiet)
        activity.waitMinutes(1)
        activity.interact(702 * second)
        assertEquals(0L, activity.remainingMillis(762 * second))
        assertTrue(activity.quiet)
        activity.detect(false)
        assertFalse(activity.quiet)
        assertFalse(WindowActivity(prefs).enabled)
        assertEquals(1, WindowActivity(prefs).minutes)
    }

    @Test fun customMinutesPersistWithoutOverwritingBackgroundOrGraphicsPreferences() {
        prefs.putBoolean("ui.backgroundEconomy", false)
        prefs.put("ui.fluid", "High")
        val activity = WindowActivity(prefs)
        activity.waitMinutes(27)
        activity.detect(true)
        assertTrue(WindowActivity(prefs).enabled)
        assertEquals(27, WindowActivity(prefs).minutes)
        for (text in listOf("", "0", "-1", "1.2", "1441", "2分", "2147483648")) assertNull(idleMinutes(text))
        assertEquals(1440, idleMinutes(" 1440 "))
        assertFailsWith<IllegalArgumentException> { activity.waitMinutes(0) }
        assertEquals(27, activity.minutes)
        assertFalse(prefs.getBoolean("ui.backgroundEconomy", true))
        assertEquals("High", prefs.get("ui.fluid", ""))
        prefs.putInt("ui.idleMinutes", Int.MAX_VALUE)
        assertEquals(5, WindowActivity(prefs).minutes)
    }

    @Test fun scarcityAccountsForActualRamAndMaximumHeapRatherThanCommittedHeap() {
        assertFalse(scarceMemory(0, 0, 22, 128))
        assertFalse(scarceMemory(4096 * mib, 400 * mib, 79, 100))
        assertTrue(scarceMemory(4096 * mib, 300 * mib, 20, 100))
        assertFalse(scarceMemory(65536 * mib, 600 * mib, 20, 100))
        assertTrue(scarceMemory(65536 * mib, 512 * mib, 20, 100))
        assertTrue(scarceMemory(0, 0, 80, 100))
        assertFalse(scarceMemory(0, 0, 0, 0))
    }

    @Test fun pressureTrimsOnceAndDefersCollectionUntilPlaybackEnds() = runBlocking {
        val episode = PressureEpisode()
        var playing = true
        var trimmed = 0
        var requests = 0
        suspend fun sample(high: Boolean) = episode.sample(high, { trimmed++ }) { requests++; !playing }
        assertFalse(sample(false))
        assertEquals(0, trimmed)
        repeat(4) { assertFalse(sample(true)) }
        assertEquals(1, trimmed)
        playing = false
        assertTrue(sample(true))
        repeat(10) { assertFalse(sample(true)) }
        assertEquals(1, trimmed)
        assertEquals(5, requests)
        assertFalse(sample(false))
        assertTrue(sample(true))
        assertEquals(2, trimmed)
        assertEquals(6, requests)
    }

    @Test fun playbackAndLoadingDelayCollectionWithoutUsingUpTheCooldown() {
        var busy = true
        var calls = 0
        val policy = IdleCollection({ busy }) { calls++ }
        assertFalse(policy.request(0))
        busy = false
        assertTrue(policy.request(second))
        assertFalse(policy.request(60 * second))
        busy = true
        assertFalse(policy.request(61 * second))
        busy = false
        assertTrue(policy.request(62 * second))
        assertEquals(2, calls)
    }

    @Test fun idleAndPeriodicRequestsShareTheirCooldownAcrossWindowChanges() {
        var calls = 0
        val policy = IdleCollection({ false }) { calls++ }
        assertTrue(policy.reserve(0))
        assertFalse(policy.request(59 * second))
        assertTrue(policy.request(60 * second))
        assertFalse(policy.reserve(119 * second))
        assertTrue(policy.reserve(120 * second))
        assertEquals(1, calls)
    }
}

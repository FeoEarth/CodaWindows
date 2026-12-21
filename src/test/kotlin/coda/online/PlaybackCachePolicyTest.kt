// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import java.util.prefs.Preferences
import kotlin.test.*

class PlaybackCachePolicyTest {
    @Test fun reserveOutranksMinimumAndActiveCacheDoesNotShrinkItsOwnBudget() {
        assertEquals(0, automaticCacheMiB(-1, -8))
        assertEquals(0, automaticCacheMiB(1_000_000_000, 0))
        assertEquals(476, automaticCacheMiB(1_500_000_000, 0))
        assertEquals(1907, automaticCacheMiB(3_000_000_000, 0))
        val fifty = automaticCacheMiB(50_000_000_000, 0)
        assertEquals(4768, fifty)
        assertEquals(fifty, automaticCacheMiB(46_000_000_000, 4_000_000_000))
        assertEquals(28610, automaticCacheMiB(Long.MAX_VALUE, Long.MAX_VALUE))
    }

    @Test fun existingManualLimitsSurviveAutomaticModeAndDisable() {
        val settings = Preferences.userRoot().node("coda-cache-test-" + java.util.UUID.randomUUID())
        try {
            assertTrue(settings.automaticCache())
            assertEquals(768, settings.manualCacheMiB())
            settings.putInt(CACHE_SIZE, 1536)
            assertFalse(settings.automaticCache())
            settings.putBoolean(CACHE_AUTOMATIC, true)
            assertTrue(settings.automaticCache())
            settings.putBoolean(CACHE_ENABLED, false)
            assertEquals(1536, settings.manualCacheMiB())
            settings.putBoolean(CACHE_ENABLED, true)
            settings.putBoolean(CACHE_AUTOMATIC, false)
            assertEquals(1536, settings.manualCacheMiB())
            settings.putInt(CACHE_SIZE, Int.MAX_VALUE)
            assertEquals(8192, settings.manualCacheMiB())
        } finally { settings.removeNode() }
    }
}

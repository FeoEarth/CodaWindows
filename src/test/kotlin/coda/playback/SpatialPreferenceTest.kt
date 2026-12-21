// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import coda.online.orderedAudio
import coda.online.spatialFallbackTier
import coda.plugins.PluginFailure
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class SpatialPreferenceTest {
    @Test fun spatialUsesOnlyDeclaredVariantsInProviderSpelling() {
        val tiers = listOf("spatial", "sky", "ATMOS", "atmos_plus", "jyeffect", "master")
        assertEquals("atmos_plus", playbackTier(tiers, "highest", true))
        assertEquals("ATMOS", playbackTier(tiers - "atmos_plus", "standard", true))
        assertEquals("sky", playbackTier(listOf("spatial", "sky"), "hires", true))
        assertEquals("spatial", playbackTier(listOf("spatial"), "exhigh", true))
        assertNull(playbackTier(listOf("jyeffect", "surround", "5.1"), "exhigh", true))
        assertNull(playbackTier(emptyList(), "master", true))
        assertNull(playbackTier(listOf("atmos"), "highest", false))
        assertEquals("master", playbackTier(tiers, "highest", false))
    }

    @Test fun missingSpatialFallsBackToTheSameNetworkGoal() {
        val tiers = listOf("128k", "320k", "flac", "hires", "jyeffect")
        assertEquals("320k", playbackTier(tiers, "exhigh", true))
        assertEquals("flac", playbackTier(tiers, "lossless", true))
        assertEquals("hires", playbackTier(tiers, "highest", true))
        assertEquals("128k", playbackTier(tiers, "standard", true))
        assertEquals("flac", preferredTier(tiers + "sky", "lossless"))
        assertEquals("sky", preferredTier(tiers + "sky", "sky"))
    }

    @Test fun optInIsAutomaticOnlyAndKeepsExplicitLegacyMixes() {
        assertTrue(preferSpatialFor(Selection(), "exhigh", true))
        assertFalse(preferSpatialFor(Selection(), "exhigh", false))
        assertFalse(preferSpatialFor(Selection(), "sky", true))
        assertFalse(preferSpatialFor(Selection(), "jyeffect", true))
        assertFalse(preferSpatialFor(Selection("highest"), "highest", true))
        assertFalse(preferSpatialFor(Selection(provider = "manual"), "lossless", true))
        assertFalse(preferSpatialFor(Selection(pin = "manual"), "lossless", true))
    }

    @Test fun ordinaryPlatformMayRetryAnUnavailableSpatialTrackOnly() {
        fun fallback(code: String = "no-stream", status: Int? = null, automatic: Boolean = true,
                     pureSource: Boolean = false, preview: Boolean = false, tier: String = "atmos",
                     declared: List<String> = listOf("atmos", "320k")) =
            spatialFallbackTier(tier, "exhigh", declared, automatic, pureSource, preview,
                PluginFailure(code, "no-stream", responseStatus = status))

        assertEquals("320k", fallback())
        assertEquals("320k", fallback("unavailable", 200))
        assertNull(fallback(automatic = false))
        assertNull(fallback(pureSource = true))
        assertNull(fallback(preview = true))
        assertNull(fallback(tier = "320k"))
        assertNull(fallback(declared = listOf("320k")))
        assertNull(fallback(declared = listOf("atmos", "sky", "jyeffect")))
        for (code in listOf("timeout", "cancelled", "auth-required", "membership-required", "network",
            "permission-denied", "rate-limited", "invalid-response", "not-found", "region-blocked",
            "unsupported", "signer-unavailable", "script")) assertNull(fallback(code), code)
        for (status in listOf(401, 403, 404, 429, 503)) assertNull(fallback(status = status))
    }

    @Test fun confirmedSpatialCanWinWithoutStartingAnotherBilledSource(): Unit = runBlocking {
        val ids = listOf("first", "fallback", "unused")
        suspend fun calls(first: String, enabled: Boolean, preview: Boolean = false): List<String> {
            val asked = mutableListOf<String>()
            val result = orderedAudio(ids, ids.toSet(), 1200, qualityRank("jymaster"), spatial = enabled) { id ->
                asked += id
                if (id == "first") Stream("opaque", first, preview = preview)
                else Stream("opaque", "jymaster")
            }
            assertEquals(asked.last(), result.choice?.first)
            return asked
        }
        assertEquals(ids.take(1), calls("atmos", true))
        assertEquals(ids.take(2), calls("atmos", false))
        assertEquals(ids.take(2), calls("sky", true, preview = true))
        assertEquals(ids.take(2), calls("jyeffect", true))
        assertEquals(ids.take(2), calls("standard", true))
        assertEquals(ids.take(1), calls("jymaster", true))
    }
}

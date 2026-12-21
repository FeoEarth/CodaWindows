// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid.
package coda.playback

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSpectrumTest {
    @Test
    fun silentWindowsAndSixTonesAtDifferentSampleRates() {
        val size = 1024
        val analyzer = SpectrumAnalyzer(size)
        for (rate in intArrayOf(44100, 48000, 96000)) {
            analyzer.reset(rate)
            assertTrue(analyzer.analyze(FloatArray(size), size / 2).all { it == 0f })
            listOf(105, 210, 545, 1260, 3300, 7500).forEachIndexed { band, frequency ->
                analyzer.reset(rate)
                val hop = size / 2
                val samples = FloatArray(size)
                var bands = FloatArray(PLAYBACK_BANDS)
                repeat(24) { frame ->
                    for (i in samples.indices) samples[i] = (sin(2 * PI * frequency * (frame * hop + i) / rate) * .55).toFloat()
                    bands = analyzer.analyze(samples, hop)
                    if (frame == 0) {
                        assertEquals(0f, analyzer.bass, 0f)
                        assertEquals(0f, analyzer.melody, 0f)
                    }
                }
                assertEquals("Frequency $frequency at $rate", band, bands.indices.maxBy { bands[it] })
                assertTrue("Frequency $frequency at $rate reached ${bands[band]}", bands[band] > .09f)
            }
        }
    }

    @Test
    fun fluxOnsetRequiresAnAudibleIncreaseAndHasACooldown() {
        val detector = SpectrumOnsetDetector()
        repeat(24) { assertEquals(0f, detector.advance(.003f, true, .012f), 0f) }
        assertEquals(0f, detector.advance(.04f, false, .012f), 0f)
        assertTrue(detector.advance(.12f, true, .012f) > .7f)
        repeat(6) { assertEquals(0f, detector.advance(.9f, true, .012f), 0f) }
        detector.reset()
        assertEquals(0f, detector.advance(.9f, true, .012f), 0f)
    }

    @Test
    fun independentReadersReleaseOnceAndDiscardFramesOnlyAfterLastClose() {
        val source = PlaybackSpectrumSource()
        source.selectTrack("slot")
        val artwork = source.openReader()
        val meter = source.openReader()
        val now = 1_000_000_000L
        val frame = SpectrumFrame(FloatArray(6) { .5f }, now, source.generation.get())
        source.publish(frame, 1f, .25f)
        meter.levels(now, "slot")!!.fill(0f)
        meter.close()
        meter.close()
        assertTrue(source.hasReaders)
        assertNull(meter.takePeaks(now, "slot"))
        assertEquals(.5f, artwork.levels(now, "slot")!!.first(), 0f)
        assertEquals(.25f, artwork.takePeaks(now, "slot")!!.melody, 0f)
        assertNull(artwork.takePeaks(now, "slot"))
        source.publish(frame, 1f, .25f)
        artwork.close()
        assertTrue(!source.hasReaders)
        source.openReader().use { reader ->
            assertNull(reader.levels(now, "slot"))
            assertNull(reader.takePeaks(now, "slot"))
        }
    }

    @Test
    fun switchingTracksAndExpiredPcmDiscardOldLevelsAndOnsets() {
        val source = PlaybackSpectrumSource()
        source.selectTrack("old")
        val now = 1_000_000_000L
        val old = SpectrumFrame(FloatArray(6) { 1f }, now, source.generation.get())
        source.publish(old, 1f, .5f)
        assertNotNull(source.levels(now, "old"))
        assertNull(source.levels(now + 151_000_000L, "old"))
        source.selectTrack("next")
        source.publish(old, 1f, .5f)
        assertNull(source.levels(now, "next"))
        assertNull(source.takePeaks(now, "next"))
    }
}

// SPDX-License-Identifier: GPL-3.0-only
// Timing cases from FeoEarth/CodaAndroid, LyricEngineTest.kt.
package coda.ui

import coda.core.Playback
import coda.lyrics.*
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaraokeTest {
    @Test
    fun slowArtworkDoesNotThrottleKaraokeToTheBackdropOrDelayTransportChanges() = runBlocking {
        assertNull(karaokeSampleMs(true, FluidQuality.Low))
        assertNull(karaokeSampleMs(false, FluidQuality.Balanced))
        assertNull(karaokeSampleMs(false, FluidQuality.High))
        val low = checkNotNull(karaokeSampleMs(false, FluidQuality.Low))
        val auto = checkNotNull(karaokeSampleMs(false, FluidQuality.Auto))
        assertTrue(auto in 50..low && low <= 100)
        val playing = Playback(currentId = "first", durationMs = 40_000, positionMs = 1200, playing = true)
        val samples = listOf(
            playing, playing.copy(positionMs = 1230), playing.copy(positionMs = 1300),
            playing.copy(positionMs = 1310, playing = false), playing.copy(positionMs = 1315, playing = false),
            playing.copy(positionMs = 1320, loading = true), playing.copy(positionMs = 1325),
            playing.copy(positionMs = 1200), playing.copy(currentId = "next", positionMs = 1210),
        )
        for (interval in listOf(auto, low)) {
            val updates = samples.asFlow().karaokeSamples(interval) { playing }.toList()
            assertEquals(listOf(1200L, 1300L, 1310L, 1315L, 1320L, 1325L, 1200L, 1210L),
                updates.map { it.visible(playing).positionMs })
        }
    }

    @Test
    fun wordUpdatesReuseFreshArtworkAndNeverOverwriteASeekWithAnOlderSample() = runBlocking {
        val start = Playback(currentId = "a", durationMs = 40_000, positionMs = 930, playing = true)
        val second = start.copy(positionMs = 1010)
        val seek = start.copy(positionMs = 400)
        var frame = start
        val updates = flow {
            emit(start)
            frame = second
            emit(start.copy(positionMs = 1050)) // The shared frame is only 40 ms old.
            emit(start.copy(positionMs = 1110))
            emit(start.copy(positionMs = 1030)) // Backward seek within the frame.
            frame = seek
            emit(start.copy(positionMs = 460))
            emit(start.copy(positionMs = 500))
        }.karaokeSamples(100) { frame }.toList()
        assertEquals(listOf(930L, 1110L, 1030L, 500L), updates.map { it.sample.positionMs })
        assertEquals(400L, updates[2].visible(seek).positionMs)
        assertEquals(500L, updates.last().visible(seek).positionMs)
    }

    @Test
    fun normalGlyphFollowsSmootherStepAndLiftsPastTheEndOfTheNote() {
        val glyph = glyph("字", 300)
        assertEquals(KaraokeGlyphPhase.Unstarted, glyph.phase(-.01, false))
        val quarter = glyph.phase(.075, false)
        assertEquals(.103515625f, quarter.reveal, .000001f)
        assertEquals(0f, quarter.emphasis, 0f)
        assertTrue(quarter.lift > 0f)
        assertEquals(.30f, quarter.glow, .0001f)
        val justFinished = glyph.phase(.3, false)
        assertEquals(1f, justFinished.reveal, 0f)
        assertTrue(justFinished.lift < 1f)
        assertEquals(KaraokeGlyphPhase.Settled, glyph.phase(.851, false))
    }

    @Test
    fun heldGlyphAttacksInPointThreeSecondsAndFinishesWithPointSixteenSecondRelease() {
        val glyph = glyph("啊", 2_000)
        val attack = glyph.phase(.3, false)
        assertEquals(.832f, attack.reveal, .000001f)
        assertEquals(.8936f, glyph.phase(1.84, false).reveal, .000001f)
        assertEquals(.9468f, glyph.phase(1.92, false).reveal, .000001f)
        assertTrue(glyph.phase(1.0, false).emphasis > .85f)
        assertEquals(1f, glyph.phase(2.0, false).reveal, 0f)
        assertEquals(attack, glyph.phase(.3, false))
        val reduced = glyph.phase(.3, true)
        assertEquals(attack.reveal, reduced.reveal, 0f)
        assertEquals(0f, reduced.glow, 0f)
        assertEquals(0f, reduced.lift, 0f)
        assertEquals(0f, reduced.emphasis, 0f)
    }

    @Test
    fun latinWordSharesTheVowelEmphasisWithStaggeredGlyphPeaks() {
        val line = LyricLine(0, "so", syllables = listOf(
            LyricSyllable(0, 500, "s"), LyricSyllable(500, 1_500, "o"),
        ))
        val (s, o) = KaraokeTiming.glyphs(line)
        assertTrue(s.phase(1.0, false).emphasis > .85f)
        assertEquals(0f, o.phase(1.0, false).emphasis, 0f)
        assertTrue(o.phase(2.1, false).emphasis > .85f)
        assertEquals(0f, s.phase(2.1, false).emphasis, 0f)
    }

    @Test
    fun timingKeepsEmojiAndCombiningCharactersTogether() {
        val text = "👩‍🎤é字"
        val glyphs = KaraokeTiming.glyphs(LyricLine(1_000, text, syllables = listOf(LyricSyllable(1_000, 1_200, " $text "))))
        assertEquals(listOf("👩‍🎤", "é", "字"), glyphs.map { text.substring(it.start, it.end) })
        assertEquals(1.24, glyphs.first().startsAt, .000001)
        assertEquals(1.96, glyphs.last().endsAt, .000001)
        assertTrue(KaraokeTiming.glyphs(LyricLine(0, "错误", syllables = listOf(LyricSyllable(0, 500, "正确")))).isEmpty())
    }

    @Test
    fun exactLineIntervalsAllowOverlapsAndKeepFocusThroughGaps() {
        val lines = Lyrics.parse("", timed = """
            [1000,2400](1000,2400,0)甲
            [1600,400](1600,400,0)乙
            [3800,200]丙
        """.trimIndent())
        val timeline = LyricPlaybackTimeline(lines)
        assertEquals(0.0, timeline.advance, 0.0)
        assertEquals(LyricPlaybackPosition(-1, emptySet(), 1.0), timeline.position(.999))
        assertEquals(LyricPlaybackPosition(1, setOf(0, 1), 2.0), timeline.position(1.6))
        assertEquals(LyricPlaybackPosition(0, setOf(0), 3.4), timeline.position(2.0))
        assertEquals(LyricPlaybackPosition(1, setOf(1), 3.8), timeline.position(3.4))
        assertEquals(LyricPlaybackPosition(2, setOf(2), null), timeline.position(4.0))
        assertEquals(-1.8, timeline.timedWordGap(0, 1)!!, .000001)
    }

    @Test
    fun lineOnlyLyricsLeadTheMediaClockByTwoHundredMilliseconds() {
        val timeline = LyricPlaybackTimeline(listOf(LyricLine(1_000, "一"), LyricLine(2_000, "二")))
        assertEquals(-1, timeline.position(.7999).focus)
        assertEquals(0, timeline.position(.8).focus)
        assertEquals(.4, timeline.timeUntilFollowingLine(0, 1.0, 2.0)!!, .000001)
        assertEquals(1, timeline.position(1.8).focus)
        assertEquals(0, timeline.position(1.6).focus)
        assertNull(timeline.timeUntilFollowingLine(0, 1.0, 0.0))
    }

    @Test
    fun clockSlewsGoodSamplesAndSnapsEvenAShortExplicitSeek() {
        val start = LyricPlaybackClock().resample(2.0, 1.0, 10.0, 0, discontinuity = true)
        assertEquals(2.2, start.position(200_000_000), .000001)
        val jitter = start.resample(2.18, 1.0, 10.0, 200_000_000, discontinuity = false)
        assertEquals(2.1984, jitter.position(200_000_000), .000001)
        val seek = jitter.resample(2.12, 1.0, 10.0, 216_000_000, discontinuity = true)
        assertEquals(start.revision + 1, seek.revision)
        assertEquals(2.12, seek.position(216_000_000), .000001)
        val shortSample = seek.resample(2.07, 1.0, 10.0, 217_000_000, discontinuity = false)
        assertTrue(shortSample.position(217_000_000) > seek.position(216_000_000))
    }

    @Test
    fun clockPausesDuringBufferingAndUsesTheEffectiveMediaRate() {
        val buffered = LyricPlaybackClock().resample(7.0, 0.0, 10.0, 1_000_000_000, false)
        assertEquals(7.0, buffered.position(2_000_000_000), .000001)
        val resumed = buffered.resample(7.0, 2.0, 10.0, 2_000_000_000, false)
        assertEquals(9.0, resumed.position(3_000_000_000), .000001)
        assertEquals(10.0, resumed.position(4_000_000_000), .000001)
        val jump = resumed.resample(1.0, 2.0, 10.0, 4_000_000_000, false)
        assertEquals(1.0, jump.position(4_000_000_000), .000001)
    }

    private fun glyph(text: String, milliseconds: Long) =
        KaraokeTiming.glyphs(LyricLine(0, text, syllables = listOf(LyricSyllable(0, milliseconds, text)))).single()
}

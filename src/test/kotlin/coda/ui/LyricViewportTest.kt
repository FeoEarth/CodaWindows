// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import coda.core.*
import coda.lyrics.*
import org.junit.Test
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.Bitmap

class LyricViewportTest {
    @Test fun staggeredSpringUsesMeasuredGapsAndFinishesBeforeTheFollowingLine() {
        val first = LyricLine(1000, "春", syllables = listOf(LyricSyllable(1000, 450, "春")), duration = 450)
        val next = LyricLine(2200, "天", syllables = listOf(LyricSyllable(2200, 630, "天")), duration = 630)
        assertEquals(.75, timedWordGap(first, next)!!, .001)
        assertNull(timedWordGap(first.copy(syllables = emptyList()), next))
        val forward = LyricSpring(.20, false, 5, null)
        val reverse = LyricSpring(.75, true, 5, null)
        assertEquals(50_000_000L, forward.delayFor(2))
        assertEquals(25_000_000L, reverse.delayFor(2))
        assertTrue(forward.stiffness > reverse.stiffness)
        assertTrue(forward.fraction(1, 40_000_000L) < 1f)
        assertEquals(1f, forward.fraction(2, 40_000_000L), 0f)
        val rapid = LyricSpring(null, false, 5, .25)
        assertEquals(200_000_000L, rapid.duration)
        assertEquals(0f, rapid.fraction(5, rapid.duration), 0f)
        assertEquals(0f, LyricSpring(null, false, 3, 0.0).fraction(2, 0), 0f)
        val many = LyricSpring(null, false, 120, null)
        assertEquals(0f, many.fraction(1, many.duration - 1), 0f)
    }

    @Test fun splitFooterOffersOnlyAnnotationsPresentInThisSong() {
        val plain = LyricLine(0, "夜空", translation = " ", romanization = "\t")
        for (rows in listOf(emptyList(), listOf(plain))) {
            val controls = LyricAnnotations(rows)
            assertFalse(controls.romaji)
            assertFalse(controls.translation)
        }
        val translated = plain.copy(translation = "Night sky")
        val phonetic = plain.copy(romanization = "yozora")
        assertFalse(LyricAnnotations(listOf(translated)).romaji)
        assertFalse(LyricAnnotations(listOf(phonetic)).translation)
        val both = LyricAnnotations(listOf(plain, translated, phonetic))
        assertTrue(both.romaji)
        assertTrue(both.translation)
    }

    @Test fun resultsBelongToOneVisitEvenWithIdenticalRecordingsAndQueueIds() {
        val first = QueueItem(Song("test","1","录音"))
        val duplicate = QueueItem(first.song)
        val playing = Playback(listOf(first,duplicate),first.id)
        val target = LyricTarget(first,playing.selection,3,"",false)
        assertTrue(target.accepts(target,3,playing.copy(positionMs = 1000)))
        assertFalse(target.accepts(target,3,playing.copy(currentId = duplicate.id)))
        assertFalse(target.accepts(target,3,playing.copy(selection = Selection(provider = "other"))))
        assertFalse(target.accepts(target,4,playing))
        assertFalse(target.accepts(LyricTarget(first,playing.selection,3,"",false),3,playing))
    }

    @Test fun statusUsesWholeDocumentIncludingUntimedRowsAndInstrumentals() {
        val row = LyricLine(0,"主唱")
        val timed = row.copy(syllables = listOf(LyricSyllable(0,200,"主"),LyricSyllable(200,100,"唱")))
        val t = Transcript(source = "来源 A + 来源 B", lines = listOf(timed))
        assertEquals("来源 A + 来源 B · 逐字歌词 · 自动优选",t.status(null))
        assertTrue(t.copy(lines = listOf(timed,row)).status(null).contains("混合逐字歌词"))
        assertTrue(t.copy(lines = listOf(row)).status(null).contains("逐行歌词"))
        assertTrue(Transcript(instrumental = true).status(null).contains("纯音乐"))
        assertTrue(Transcript(plain = "文本").status(null).contains("文本歌词"))
        assertEquals("自动优选中…",Transcript(loading = true).status(null))
    }

    @Test fun scaleOnlyAutomaticTypeAndKeepBrowsingSharp() {
        assertEquals(36f, lyricPointSize(600f, 36), 0f)
        assertEquals(37f, lyricPointSize(641f, 36), 0f)
        assertEquals(48f, lyricPointSize(1200f, 36), 0f)
        assertEquals(20f, lyricPointSize(1200f, 20), 0f)
        assertEquals(30f, lyricPointSize(300f, 36), 0f)
        assertEquals(0f, lyricBlurAt(4, focused = true, browsing = false), 0f)
        assertEquals(0f, lyricBlurAt(5, focused = false, browsing = true), 0f)
        assertEquals(.65f, lyricBlurAt(-1, false, false), 0f)
        assertEquals(3.5f, lyricBlurAt(9, false, false), 0f)
        assertEquals(0f, lyricRowBlur(4, focused = false, browsing = false, enabled = false, software = false), 0f)
        assertEquals(0f, lyricRowBlur(4, focused = false, browsing = true, enabled = true, software = false), 0f)
        assertEquals(2.6f, lyricRowBlur(4, focused = false, browsing = false, enabled = true, software = false), .0001f)
        assertEquals(1.3f, lyricRowBlur(4, focused = false, browsing = false, enabled = true, software = true), .0001f)
        assertEquals(0, lyricBlurStep(0f))
        assertEquals(0, lyricBlurStep(.04f))
        assertEquals(1, lyricBlurStep(.05f))
        assertEquals(7, lyricBlurStep(.65f))
        assertEquals(35, lyricBlurStep(3.5f))
    }

    @Test fun lyricBlurTransitionsSmoothlyThroughIntermediateStepsWithoutRecomposition() = withHeadlessGraphics {
        var browsing by mutableStateOf(false)
        val steps = mutableListOf<Int>()
        val cache = HashMap<Int, BlurEffect>()
        val window = ImageComposeScene(width = 64, height = 64) {
            val target = lyricRowBlur(distance = 4, focused = false, browsing = browsing, enabled = true, software = false)
            val blur = animateFloatAsState(target, tween(220, easing = FastOutSlowInEasing), visibilityThreshold = .05f)
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                Box(Modifier.size(20.dp).graphicsLayer {
                    val step = lyricBlurStep(blur.value)
                    steps += step
                    renderEffect = if (step > 0) {
                        val px = (step * .1f).dp.toPx()
                        cache.getOrPut(step) { BlurEffect(px, px, TileMode.Clamp) }
                    } else null
                }.background(Color.White))
            }
        }
        try {
            window.render(0L).close()
            browsing = true
            var time = 16_000_000L
            repeat(20) {
                window.render(time).use { image ->
                    Bitmap.makeFromImage(image).use { pixels ->
                        assertTrue(Color(pixels.getColor(32, 32)).red > .5f)
                    }
                }
                time += 16_000_000L
            }
            assertTrue("Expected intermediate blur steps during fade-out: $steps", steps.any { it in 1..25 })
            assertEquals(0, steps.last())
            assertTrue(cache.size <= 35)
        } finally { window.close() }
    }

    @Test fun alignTheMeasuredRowIncludingAnnotationsAndFirstAndLastPadding() {
        for (height in listOf(301, 600, 1015)) {
            val padding = (height * .36).toInt()
            for (row in listOf(38, 120, 208)) {
                for (offset in listOf(-padding, 0, height - padding - row)) {
                    val delta = lyricScrollDelta(height, padding, offset, row)
                    val anchor = padding + offset - delta + .36f * row
                    assertEquals(height * .36f, anchor, .001f)
                }
            }
        }
    }

    @Test fun overlayOnlyPublishesSongAndLineChangesIncludingSeeksAndOffsets() = runBlocking {
        val first = QueueItem(Song("local", "1", "歌一"))
        val second = QueueItem(Song("local", "2", "歌二"))
        val state = Playback(listOf(first, second), first.id, playing = true)
        val timeline = LyricPlaybackTimeline(listOf(LyricLine(0, "前"), LyricLine(3000, "后")))
        val ticks = List(120) { state.copy(positionMs = it * 33L) }
        assertEquals(listOf(first.song), ticks.asFlow().distinctSongs().toList())
        val lines = ticks.asFlow().overlayPositions(timeline, 0).toList()
        assertEquals(listOf(0, 1), lines.map { it.focus })
        val seek = listOf(state, state.copy(positionMs = 2600), state)
        assertEquals(listOf(0, 1, 0), seek.asFlow().overlayPositions(timeline, 200).toList().map { it.focus })
        val changed = ticks + state.copy(currentId = second.id) + Playback()
        assertEquals(listOf(first.song, second.song, null), changed.asFlow().distinctSongs().toList())
    }

    @Test fun sidePanelCentersTheCurrentRow() {
        assertEquals(60f,lyricScrollDelta(400,200,40,40,.5f),0f)
    }

    @Test fun keepBothVoicesBrightAndRestoreContextWhileBrowsing() {
        for (distance in listOf(-9, -2, 0, 1, 6)) {
            assertEquals(1f, lyricOpacityAt(distance, true, false), 0f)
            assertEquals(.72f, lyricOpacityAt(distance, false, true), 0f)
        }
        assertEquals(.3f, lyricOpacityAt(-1, false, false), 0f)
        assertEquals(.525f, lyricOpacityAt(1, false, false), .0001f)
        assertEquals(.3f, lyricOpacityAt(6, false, false), 0f)
    }
}

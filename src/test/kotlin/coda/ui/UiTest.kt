// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.core.Song
import coda.lyrics.LyricLine
import kotlin.test.*
import java.awt.Rectangle
import java.util.Locale
import coda.lyrics.LyricAgent
import coda.lyrics.*

class UiTest {
    @Test fun lyricsFollowOutputClockAndDuplicateStarts() {
        val lyrics = listOf(LyricLine(300, "A"), LyricLine(500, "B"), LyricLine(500, "C"), LyricLine(1000, "D"))
        val timeline = LyricPlaybackTimeline(lyrics)
        assertEquals(-1, LyricPlaybackTimeline(emptyList()).position(.1).focus)
        assertEquals(-1, timeline.position(.099).focus)
        assertEquals(0, timeline.position(.1).focus)
        assertEquals(setOf(1,2), timeline.position(.3).active)
        assertEquals(2, timeline.position(.799).focus)
        assertEquals(3, timeline.position(4.0).focus)
    }

    @Test fun filteringPreservesOrderAndRecordingIdentity() {
        val track = Song("a", "1", "同名", "乐队", "SIDE A")
        val second = track.copy(sourceId = "b", album = "SIDE B")
        val songs = listOf(second, track, second)
        assertEquals(songs, songs.match(" 名 "))
        assertEquals(songs, songs.match("乐队"))
        assertEquals(listOf(track), songs.match("side a"))
        assertSame(songs, songs.match(" "))
    }

    @Test fun durationLabelsKeepSystemDigitsAcrossHourBoundaries() {
        val times = listOf(Long.MIN_VALUE, -1L, 0L, 999L, 1_000L, 60_000L, 3_599_999L, 3_600_000L, 3_901_000L,
            123 * 3_600_000L, Long.MAX_VALUE)
        val locales = listOf(Locale.ROOT, Locale.CHINA, Locale.forLanguageTag("ar-EG"),
            Locale.forLanguageTag("fa-IR"), Locale.forLanguageTag("th-TH-u-nu-thai"))
        for (locale in locales) for (ms in times) {
            val t = ms.coerceAtLeast(0) / 1000
            val expected = if (t >= 3600) String.format(locale, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
                else String.format(locale, "%d:%02d", t / 60, t % 60)
            assertEquals(expected, time(ms, locale = locale))
            assertEquals("-$expected", time(ms, remaining = true, locale = locale))
        }
    }

    @Test fun timeAndErrors() {
        assertEquals("0:00", time(-100))
        assertEquals("59:59", time(3599999))
        assertEquals("1:00:00", time(3600000))
        val secret = "请求失败 https://example.org/a?token=private"
        assertFalse(safeError(Exception(secret)).contains("private"))
        assertNull(decode(byteArrayOf(1,2,3), 128))
    }

    @Test fun destinationsPreserveRootFiltersAndScrolledPages() {
        val nav = Navigation()
        val album = Route(Page.Detail, "record")
        nav.push(album)
        nav.push(Route(Page.Detail, "record"))
        assertSame(album, nav.route)
        nav.select(Page.Library)
        nav.route.filter = "夜"
        nav.push(Route(Page.Playlist, "one"))
        nav.select(Page.Home)
        assertSame(album, nav.route)
        nav.select(Page.Library)
        assertEquals("one", nav.route.id)
        assertTrue(nav.pop())
        assertEquals("夜", nav.route.filter)
        nav.select(Page.Home)
        nav.select(Page.Home)
        assertEquals(Page.Home, nav.route.page)
        assertFalse(nav.pop())
    }

    @Test fun searchDrillDownPreservesCombinedPage() {
        val nav = Navigation()
        nav.select(Page.Search)
        val aggregate = nav.route
        aggregate.keyword = "雨"
        aggregate.query = "雨后"
        nav.push(aggregate.allResults("provider", 1))
        assertEquals("雨", nav.route.query)
        assertEquals("provider", nav.route.platform)
        assertEquals(1, nav.route.sort)
        assertFalse(nav.route.combined)
        nav.route.keyword = "风"
        assertTrue(nav.pop())
        assertTrue(nav.route.combined)
        assertEquals("雨", nav.route.keyword)
        assertEquals("雨后", nav.route.query)
    }

    @Test fun selectRangeThenToggle() {
        val tracks = (0..5).map { Song("local", "$it", "曲目 $it") }
        val r = Route(Page.Library)
        r.pick(tracks, 2, false)
        r.pick(tracks, 5, true)
        assertEquals(tracks.subList(2,6), r.selected.values.sortedBy { it.id })
        r.pick(tracks, 3, false)
        assertFalse(tracks[3].key in r.selected)
    }

    @Test fun overlappingVocalDurations() {
        val lead = LyricAgent("a","甲",false,false)
        val harmony = LyricAgent("b","乙",false,true)
        val lines = listOf(LyricLine(100, "a", duration=450, agent=lead),
            LyricLine(400,"b", duration=420, agent=harmony))
        val timeline = LyricPlaybackTimeline(lines)
        assertEquals(setOf(0,1), timeline.position(.32).active)
        assertEquals(0, timeline.position(.32).focus)
        assertEquals(setOf(1), timeline.position(.35).active)
    }

    @Test fun interludesOccurOnlyBetweenMeasuredCues() {
        val first = LyricLine(100, "长", duration = 1000, syllables = listOf(LyricSyllable(100, 1000, "长")))
        val rows = listOf(first, LyricLine(6100, "音"))
        val display = lyricDisplayRows(rows)
        assertEquals(2, rows.size)
        assertEquals(3, display.size)
        assertTrue(display[1].isInterlude)
        assertEquals(1, LyricPlaybackTimeline(display).position(3.5).focus)
        val glyphs = KaraokeTiming.glyphs(display[1])
        assertEquals(3, glyphs.size)
        assertTrue(glyphs[1].phase(3.5, false).reveal in .3f.. .6f)
        val untimed = listOf(first.copy(syllables = emptyList()), rows.last())
        assertSame(untimed, lyricDisplayRows(untimed))
    }

    @Test fun normalizedPlacementStaysInsideLeftMonitor() {
        val area = Rectangle(-1920, 20, 1920, 1020)
        assertEquals(Rectangle(-1360, 920, 800, 120), placement(area,800,120,.5,1.0))
        assertEquals(area, placement(area,3000,1900,Double.NaN,-2.0))
    }

    @Test fun railAnnouncementStepsByPercent() {
        assertEquals(0, announcedRailPercent(Float.NaN))
        assertEquals(0, announcedRailPercent(-1f))
        assertEquals(100, announcedRailPercent(2f))
        assertEquals(33, announcedRailPercent(.333f))
    }

    @Test fun coverFlowLimitsWorkForLargeCatalogues() {
        val g = CoverFlowGeometry(960f,600f)
        assertEquals(0f, g.x(0f))
        assertTrue(g.visibleRange(2000f, 100_000).count() < 32)
        assertEquals(0f, CoverFlowPhysics.settleTarget(.5f,-12f,10))
        assertEquals(9f, CoverFlowPhysics.settleTarget(8.5f,12f,10))
        assertEquals(.5f, CoverFlowPhysics.flipEased(.4f), .0001f)
    }
}

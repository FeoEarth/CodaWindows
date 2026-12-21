// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.reports

import coda.core.Song
import coda.library.ListeningEvent
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.test.*

class WeeklyReportTest {
    private val song = Song("sample", "a", "歌", "甲", durationMs = 180_000)

    private fun event(at: ZonedDateTime, heard: Long = 60_000): ListeningEvent =
        ListeningEvent(at.toInstant().toString(), song, at.toInstant().toEpochMilli(), heard, 180_000)

    @Test fun adjacentWeeksAssignEachStartOnceEvenAcrossNewYear() {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.of(2026, 1, 1)
        val week = ReportPeriod.Week.range(0, today, Locale.CHINA)
        val start = assertNotNull(week.start)
        val end = assertNotNull(week.end)
        val last = ReportPeriod.Week.range(1, today, Locale.CHINA)
        assertEquals("本周", week.label)
        assertEquals("上周", last.label)
        assertEquals(start, last.end)
        assertEquals(start.plusDays(7), end)
        assertEquals(start, ReportPeriod.Week.range(1, end, Locale.CHINA).start)
        val first = start.atStartOfDay(zone)
        val next = end.atStartOfDay(zone)
        val rows = listOf(event(first.minusNanos(1_000_000)), event(first),
            event(next.minusNanos(1_000_000), 29_999), event(next))
        fun report(range: ReportRange) = listeningReport(rows.asSequence(), range, rows.first().startedAt, zone, today)
        assertEquals(60_000L, report(last).totalMs)
        assertFalse(report(last).earlier)
        val current = report(week)
        assertTrue(current.earlier)
        assertEquals(89_999L, current.totalMs)
        assertEquals(1, current.plays)
        assertEquals(1, current.activeDays)
        assertEquals(listOf(60_000L, 0L, 0L, 0L, 0L, 0L, 29_999L), current.buckets.map { it.ms })
        assertEquals(60_000L, report(ReportPeriod.Week.range(0, end, Locale.CHINA)).totalMs)
    }

    @Test fun sevenLocalDaysCanSpan167Or169Hours() {
        val zone = ZoneId.of("America/New_York")
        for ((sunday, hours) in listOf(LocalDate.of(2026, 3, 8) to 167L, LocalDate.of(2026, 11, 1) to 169L)) {
            val range = ReportPeriod.Week.range(0, sunday, Locale.FRANCE)
            val monday = sunday.minusDays(6)
            assertEquals(monday, range.start)
            val end = assertNotNull(range.end).atStartOfDay(zone)
            assertEquals(hours, Duration.between(monday.atStartOfDay(zone), end).toHours())
            val dates = List(7) { monday.plusDays(it.toLong()) }
            val rows = dates.map { event(it.atStartOfDay(zone)) } + event(end.minusSeconds(1), 30_000) + event(end)
            val report = listeningReport(rows.asSequence(), range, rows.first().startedAt, zone, sunday)
            assertEquals(dates, report.buckets.map { it.start })
            assertEquals(7, report.longestStreak)
            assertEquals(7, report.activeDays)
            assertEquals(8, report.plays)
            assertEquals(450_000L, report.totalMs)
            assertEquals(90_000L, report.buckets.last().ms)
            assertEquals(report.totalMs, report.hours.sum())
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import coda.reports.*
import java.nio.file.*
import java.time.*
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.test.*

class ListeningTest {
    private val start = LocalDate.of(2025, 12, 30)
    private val epoch = start.atTime(14, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private val song = Song("sample", "abc", "第一首", "甲 / 乙", durationMs = 180000)

    @Test fun periodsRanksThresholdsAndCard() {
        val rows = listOf(
            ListeningEvent("a", song, epoch, 60000, 180000),
            ListeningEvent("b", song.copy(sourceId = "second"), epoch + 86400000L, 60100, 180000),
            ListeningEvent("c", song.copy(artist = "丙"), epoch + 172800000L, 20000, 180000),
            ListeningEvent("d", song, epoch + 172820000L, 4999, 7000)
        )
        val today = start.plusDays(2)
        fun report(period: ReportPeriod, offset: Int = 0) = listeningReport(rows.asSequence(),
            period.range(offset, today, Locale.CHINA), epoch, ZoneOffset.UTC, today)
        assertEquals(120100, report(ReportPeriod.Month, 1).totalMs)
        assertEquals(0, report(ReportPeriod.Year).plays)
        assertTrue(report(ReportPeriod.Month).earlier)
        assertEquals(7, report(ReportPeriod.Week).buckets.size)
        val all = report(ReportPeriod.All)
        assertEquals(140100, all.totalMs)
        assertEquals(2, all.longestStreak)
        assertEquals(2, all.songs.size)
        assertEquals(2, all.plays)
        assertEquals(14, all.busiestHour)
        assertEquals(2, all.artists.first().plays)
        val file = Files.createTempFile("share", ".png")
        try {
            all.exportCard(file)
            val card = ImageIO.read(file.toFile())
            assertEquals(1080, card.width)
            assertEquals(1440, card.height)
        } finally { Files.delete(file) }
    }

    @Test fun meterRejectsSeeksAndSeparatesQueueOccurrences() {
        val meter = ListeningMeter()
        val items = listOf(QueueItem(song), QueueItem(song))
        fun sample(second: Int, position: Long, index: Int = 0, volume: Float = 1f) =
            meter.sample(Playback(items, items[index].id, playing = true, positionMs = position, volume = volume),
                second * 1000L, epoch + second * 1000L)
        sample(0, 0)
        assertNull(sample(1, 50000))
        val first = assertNotNull(sample(6, 55000))
        assertEquals(5000L, first.heardMs)
        assertEquals(6000L, sample(7, 56000, volume = 0f)?.heardMs)
        assertNull(sample(10, 59000))
        assertNull(sample(11, 0, 1))
        val second = assertNotNull(sample(16, 5000, 1))
        assertNotEquals(first.id, second.id)
    }
}

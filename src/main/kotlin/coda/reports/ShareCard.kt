// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.reports

import coda.library.atomicWrite
import java.awt.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.Locale
import javax.imageio.ImageIO

/** Render from a frozen report so changing the active period cannot change an in-progress export. */
internal fun ListeningReport.exportCard(path: Path) {
    val image = BufferedImage(1080, 1440, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.paint = GradientPaint(0f, 0f, Color(0x502345), 800f, 1320f, Color(0x11132C))
        g.fillRect(0, 0, image.width, image.height)
        val rose = Color(0xFFAC9D)
        val dim = Color(0xE1D1E0)
        fun text(value: String, x: Int, y: Int, size: Int, tint: Color = Color.WHITE, limit: Int = 960 - x) {
            g.font = Font(Font.DIALOG, if (size >= 34) Font.BOLD else Font.PLAIN, size)
            g.color = tint
            val metrics = g.fontMetrics
            var clipped = value.take(100)
            if (metrics.stringWidth(clipped) > limit) {
                while (clipped.isNotEmpty() && metrics.stringWidth("$clipped…") > limit) clipped = clipped.dropLast(1)
                clipped += "…"
            }
            g.drawString(clipped, x, y)
        }
        text("Coda    /    听歌报告", 72, 100, 36, rose)
        text(range.start?.let { "$it   —   ${range.end!!.minusDays(1)}" } ?: "全部时间", 72, 171, 30, dim)
        text(totalMs.reportDuration(Locale.CHINA), 72, 295, 79)
        text("有效播放 $plays 次     ·     活跃 $activeDays 天     ·     最长连续 $longestStreak 天", 74, 372, 32)
        text("$listenerType    $listenerDetail", 72, 482, 36, rose)
        val max = hours.max().coerceAtLeast(1)
        val peakHour = busiestHour
        hours.forEachIndexed { index, value ->
            val height = (value * 145.0 / max).toInt().coerceAtLeast(4)
            g.color = if (index == peakHour) rose else Color(0xAF9BCA)
            g.fillRoundRect(72 + index * 39, 680 - height, 30, height, 12, 12)
        }
        for (hour in listOf(0, 6, 12, 18, 23)) text(hour.toString().padStart(2, '0'), 72 + hour * 39, 721, 22, dim, 38)
        text("常听歌曲", 72, 822, 34, rose)
        songs.take(5).forEachIndexed { index, rank ->
            val y = 910 + index * 88
            text("0${index + 1}", 72, y, 32, dim)
            text(rank.item.title, 150, y, 36, limit = 422)
            text(rank.item.artist, 610, y, 26, dim, 225)
            text("${rank.plays} 播放", 860, y, 26, dim, 155)
        }
        text("最常听的歌手    ${artists.firstOrNull()?.item ?: "未知"}", 72, 1370, 30, rose)
    } finally { g.dispose() }
    val bytes = ByteArrayOutputStream()
    check(ImageIO.write(image, "png", bytes))
    path.toAbsolutePath().atomicWrite(bytes.toByteArray())
}

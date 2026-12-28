// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import kotlin.test.*

class PageLayoutTest {
    @Test fun windowWidthIsAlreadyInLogicalUnits() {
        fun layout(pixels: Int, scale: Float) = with(Density(scale)) { PageLayout.forWidth(pixels.toDp()) }
        assertSame(PageLayout.Standard, layout(560, 1f))
        assertSame(PageLayout.Standard, layout(2400, 2f))
        assertSame(PageLayout.Wide, layout(1920, 1.5f))
        assertSame(PageLayout.Wide, layout(2560, 2f))
        assertSame(PageLayout.Large, layout(2560, 1.5f))
        assertSame(PageLayout.Large, layout(3840, 2f))
        assertSame(PageLayout.Large, layout(3840, 1f))
    }

    @Test fun textGrowsWithoutChangingPointerOrWindowCoordinates() {
        for (scale in listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)) {
            val system = Density(scale)
            for ((layout, size) in PageLayout.entries.zip(listOf(13, 14, 15))) {
                val page = layout.textDensity(system)
                assertEquals(with(system) { 36.dp.roundToPx() }, with(page) { 36.dp.roundToPx() })
                assertEquals(size * scale, with(page) { 13.sp.toPx() }, .01f)
                assertEquals(1.35f, layout.textDensity(Density(scale, 1.35f)).fontScale)
            }
        }
    }

    @Test fun formsStayReadableWhileSettingsCanUseBothColumns() {
        for (width in 320..5120) {
            val size = PageLayout.forWidth(width.dp)
            val form = minOf(size.formWidth, width.dp) - size.inset.dp * 2
            val directory = minOf(size.directoryWidth, width.dp) - size.inset.dp * 2
            assertTrue(form <= 1000.dp)
            if (size.wide) {
                assertTrue((directory - PageLayout.columnGap) / 2 >= 560.dp)
                assertTrue(directory > form && directory <= 1360.dp)
            } else assertEquals(form, directory)
        }
    }

    @Test fun settingsDirectoryFitsTwoColumnsAtDefaultSizeAndStacksForLargeType() {
        val layout = PageLayout.Standard
        // A 1200dp frame can have 5dp non-client borders on each side.
        val width = 1190.dp
        val limit = layout.settingsWidth(width, 1f)
        assertTrue(limit > layout.formWidth)
        assertTrue((minOf(limit, width) - layout.inset.dp * 2 - PageLayout.columnGap) / 2 >= 560.dp)
        assertEquals(layout.formWidth, layout.settingsWidth(width, 1.35f))
        assertEquals(layout.formWidth, layout.settingsWidth(960.dp, 1f))
    }

    @Test fun shortWideWindowReservesSpaceForTheBottomPlayer() {
        val small = WindowChrome(1280.dp, 690.dp, false)
        val large = WindowChrome(1920.dp, 1040.dp, false)
        assertFalse(PageLayout.Standard.spaciousDirectory(1200.dp))
        assertFalse(PageLayout.Wide.spaciousDirectory(690.dp - small.top - small.clearance))
        assertTrue(PageLayout.Large.spaciousDirectory(1040.dp - large.top - large.clearance))
    }

    @Test fun wideDirectoryPreservesSearchResultsAndReadingOrder() {
        for (query in listOf("", "设置", "http", "歌词", "快捷键", "扫码", "不可能匹配")) {
            val sections = settingsSections(query)
            val columns = settingsColumns(sections)
            assertEquals(sections, columns.flatten())
            assertTrue(columns.size <= 2 && columns.none { it.isEmpty() })
            if (query.isEmpty()) assertEquals(listOf(7, 8), columns.map { c -> c.sumOf { it.links.size } })
        }
    }

    @Test fun fractionalScalingKeepsFormTextAndSwitchInsideTheSameRow() = withHeadlessGraphics {
        for (scale in listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)) {
            val width = (1661 * scale).roundToInt()
            var label = Rect.Zero
            var control = Rect.Zero
            var field = Rect.Zero
            var toggled = false
            val scene = ImageComposeScene(width, (230 * scale).roundToInt(), Density(scale)) {
                MaterialTheme {
                    PageContent(1661.dp) {
                        val layout = LocalPageLayout.current
                        Feed(inset = layout.inset, limit = layout.formWidth) {
                            item {
                                PreferenceGroup("播放与网络") {
                                    Bar {
                                        Line("音乐请求跟随系统代理",
                                            Modifier.weight(1f).onGloballyPositioned { label = it.boundsInRoot() })
                                        CodaSwitch(false, { toggled = it },
                                            Modifier.onGloballyPositioned { control = it.boundsInRoot() })
                                    }
                                    CodaInput("搜索设置", {}, Modifier.width(320.dp)
                                        .onGloballyPositioned { field = it.boundsInRoot() }, search = true)
                                }
                            }
                        }
                    }
                }
            }
            try {
                scene.render(0L).close()
                scene.render(16_000_000L).close()
                assertEquals(width.toFloat(), label.left + control.right, 2f)
                assertEquals(42f * scale, control.width, 1f)
                assertEquals(35f * scale, field.height, 1f)
                assertTrue(label.height in (18 * scale)..(23 * scale), "scale=$scale bounds=$label")
                assertTrue(label.right < control.left && label.bottom < field.top)
                scene.sendPointerEvent(PointerEventType.Press, control.center)
                scene.sendPointerEvent(PointerEventType.Release, control.center)
                assertTrue(toggled, "Missed switch at $scale")
            } finally { scene.close() }
        }
    }
}

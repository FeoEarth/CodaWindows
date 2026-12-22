// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

class DisplayScaleTest {
    @Test fun preferencesAreLocalIndependentAndResettable() {
        val prefs = Preferences.userRoot().node("coda-scale-" + UUID.randomUUID())
        try {
            prefs.putInt("ui.theme", 2)
            prefs.putInt("ui.lyricSize", 37)
            assertEquals(DisplayScale(), DisplayScale.read(prefs))
            DisplayScale(125, 95).store(prefs)
            val saved = DisplayScale.read(prefs)
            assertEquals(DisplayScale(125, 95), saved)
            saved.copy(font = 120).store(prefs)
            assertEquals(DisplayScale(125, 120), DisplayScale.read(prefs))
            prefs.putInt("ui.zoom", Int.MAX_VALUE)
            assertEquals(DisplayScale(100, 120), DisplayScale.read(prefs))
            prefs.put("ui.fontScale", "invalid")
            assertEquals(DisplayScale(), DisplayScale.read(prefs))
            DisplayScale(80, 125).store(prefs)
            DisplayScale().store(prefs)
            assertEquals(DisplayScale(), DisplayScale.read(prefs))
            assertEquals(2, prefs.getInt("ui.theme", 0))
            assertEquals(37, prefs.getInt("ui.lyricSize", 0))
        } finally { prefs.removeNode() }
    }

    @Test fun aSmallClientTemporarilyLimitsZoomWithoutChangingFontOrSavedChoice() {
        val selected = DisplayScale(150, 115)
        assertEquals(DisplayScale(100, 115), selected.fit(550.dp, 330.dp))
        assertEquals(DisplayScale(125, 115), selected.fit(700.dp, 800.dp))
        assertEquals(DisplayScale(110, 115), selected.fit(1600.dp, 374.dp))
        assertSame(selected, selected.fit(1920.dp, 1080.dp))
        assertEquals(DisplayScale(80), DisplayScale(80).fit(512.dp, 320.dp))
        for (w in 560..2048) {
            val applied = selected.fit(w.dp, 600.dp)
            assertTrue(w * 100 >= applied.zoom * 560)
        }
    }

    @Test fun zoomAndTextCompoundOnceWithSystemScaling() {
        for (dpi in listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)) {
            val system = Density(dpi, 1.2f)
            assertSame(system, DisplayScale().density(system))
            for (font in listOf(85, 100, 125)) {
                val option = DisplayScale(125, font)
                val scaled = option.density(system)
                assertEquals(50f * dpi, with(scaled) { 40.dp.toPx() }, .001f)
                assertEquals(1.2f * font / 100, scaled.fontScale, .001f)
                assertEquals(scaled.fontScale, PageLayout.Large.textDensity(scaled, font).fontScale, .001f)
            }
        }
    }

    @Test fun zoomReflowsTheSameWindowAndFontOnlyChangesText() = withHeadlessGraphics {
        val option = mutableStateOf(DisplayScale())
        var layout = PageLayout.Standard
        var label = Rect.Zero
        var control = Rect.Zero
        var bodyPx = 0f
        var clicks = 0
        val scene = ImageComposeScene(2400, 880, Density(1.5f)) {
            MaterialTheme {
                ScaledWindow(option.value) { size ->
                    PageContent(size.width) {
                        layout = LocalPageLayout.current
                        bodyPx = with(LocalDensity.current) { 13.sp.toPx() }
                        Bar {
                            Line("界面与字体", Modifier.weight(1f).onGloballyPositioned { label = it.boundsInRoot() })
                            CodaSwitch(false, { clicks++ }, Modifier.onGloballyPositioned { control = it.boundsInRoot() })
                        }
                    }
                }
            }
        }
        var frame = 0L
        fun render(zoom: Int, font: Int, expected: PageLayout) {
            option.value = DisplayScale(zoom, font)
            repeat(2) { scene.render(++frame * 16_000_000L).close() }
            assertSame(expected, layout)
            assertEquals(15f * 1.5f * zoom / 100 * font / 100, bodyPx, .01f)
            assertEquals(42f * 1.5f * zoom / 100, control.width, 1f)
            assertTrue(label.right < control.left)
            scene.sendPointerEvent(PointerEventType.Press, control.center)
            scene.sendPointerEvent(PointerEventType.Release, control.center)
        }
        try {
            render(100, 100, PageLayout.Large)
            render(125, 85, PageLayout.Wide)
            val small = label.height
            val hit = control
            render(125, 125, PageLayout.Wide)
            assertTrue(label.height > small)
            assertEquals(hit, control)
            render(150, 125, PageLayout.Standard)
            render(80, 85, PageLayout.Large)
            render(100, 100, PageLayout.Large)
            assertEquals(6, clicks)
        } finally { scene.close() }
    }
}

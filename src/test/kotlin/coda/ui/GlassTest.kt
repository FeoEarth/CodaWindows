// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.math.roundToInt
import kotlin.test.*
import org.jetbrains.skia.Bitmap

class GlassTest {
    @Test fun originalOptOutSurvivesChangingEitherOptionAndRestarting() {
        val node = Preferences.userRoot().node("coda-test-" + UUID.randomUUID())
        try {
            assertEquals(GlassMode.Auto, GlassOptions(node).mode)
            node.putBoolean("ui.blur", false)
            node.put("ui.glass", "unknown")
            val settings = GlassOptions(node)
            assertFalse(settings.playerBackground)
            assertEquals(GlassMode.Off, settings.mode)
            settings.playerBackground(true)
            assertEquals(GlassMode.Off, GlassOptions(node).mode)
            node.remove("ui.playerBackground")
            settings.select(GlassMode.Full)
            settings.motion(false)
            settings.reduce(true)
            settings.dispersion(false)
            settings.failShader()
            val restored = GlassOptions(node)
            assertEquals(GlassMode.Full, restored.mode)
            assertFalse(restored.playerBackground)
            assertFalse(restored.motion)
            assertTrue(restored.reduceTransparency)
            assertFalse(restored.dispersion)
            assertFalse(restored.shaderFailed)
        } finally { node.removeNode() }
    }

    @Test fun onlyAVisibleAcceleratedWindowMayUseALens() {
        fun choose(mode: GlassMode = GlassMode.Auto, gpu: Boolean = true, large: Boolean = false,
                   hidden: Boolean = false, contrast: Boolean = false, resting: Boolean = false, failed: Boolean = false) =
            glassTier(mode, gpu, large, hidden, contrast, resting, failed)
        assertEquals(GlassTier.Full, choose())
        assertEquals(GlassTier.Reduced, choose(large = true))
        assertEquals(GlassTier.Full, choose(GlassMode.Full, large = true))
        assertEquals(GlassTier.Reduced, choose(GlassMode.Reduced))
        assertEquals(GlassTier.Frosted, choose(GlassMode.Frosted))
        assertEquals(GlassTier.Off, choose(GlassMode.Off))
        for (mode in GlassMode.entries) {
            assertEquals(GlassTier.Off, choose(mode, hidden = true))
            assertEquals(GlassTier.Off, choose(mode, contrast = true))
            assertEquals(GlassTier.Off, choose(mode).chrome(covered = true, scrolling = false, accelerated = true))
            assertEquals(GlassTier.Off, choose(mode).chrome(covered = true, scrolling = true, accelerated = false))
            if (mode == GlassMode.Off) continue
            assertEquals(GlassTier.Frosted, choose(mode, gpu = false))
            assertEquals(GlassTier.Frosted, choose(mode, failed = true))
            assertEquals(GlassTier.Still, choose(mode, resting = true))
            assertEquals(GlassTier.Still, choose(mode, gpu = false).chrome(covered = false, scrolling = true, accelerated = false))
            assertEquals(choose(mode), choose(mode).chrome(covered = false, scrolling = true, accelerated = true))
        }
        assertEquals(GlassTier.Full, choose().chrome(covered = false, scrolling = true, accelerated = true))
        assertEquals(GlassTier.Frosted, choose(GlassMode.Frosted).chrome(covered = false, scrolling = true, accelerated = true))
    }

    @Test fun outputWarningsSuspendCaptureUntilFifteenQuietSeconds() {
        val safety = GlassRecovery(5)
        assertFalse(safety.protect(5, 0L))
        assertTrue(safety.protect(6, 1L))
        assertTrue(safety.protect(6, 15_000_000_000L))
        assertTrue(safety.protect(8, 15_000_000_001L))
        assertTrue(safety.protect(8, 30_000_000_000L))
        assertFalse(safety.protect(8, 30_000_000_001L))
    }

    @Test fun opticsScaleWithTheCurveAndKeepDispersionOffTextPanels() {
        for (role in GlassRole.entries) {
            for (side in listOf(0f, 1f, 16f, 36f, 64f, 900f)) {
                val full = role.optics(side, GlassTier.Full, true)
                val eco = role.optics(side, GlassTier.Reduced, true)
                assertTrue(full.band in 0f..(side * .45f))
                assertTrue(full.bend in 0f..(full.band * 2f))
                assertTrue(eco.bend <= full.bend && eco.blur <= full.blur)
                assertFalse(eco.depth || eco.disperse)
                assertFalse(role.optics(side, GlassTier.Full, false).disperse)
                assertEquals(0f, role.optics(side, GlassTier.Frosted, true).bend)
            }
        }
        assertFalse(GlassRole.Floating.optics(52f, GlassTier.Full, true).disperse)
        assertFalse(GlassRole.Toolbar.optics(36f, GlassTier.Full, true).disperse)
        assertFalse(GlassRole.Menu.optics(200f, GlassTier.Full, true).disperse)
        assertFalse(GlassRole.Panel.optics(300f, GlassTier.Full, true).disperse)
        assertTrue(GlassRole.Selection.optics(38f, GlassTier.Full, true).disperse)
    }

    @Test fun bothEndsOfTheSlidingPillSettleWithoutOverflow() {
        assertEquals(0f, tabStretch(2f, 2f))
        assertEquals(.35f, tabStretch(4f, 0f))
        assertEquals(-.35f, tabStretch(0f, 4f))
        for (step in 0..40) for (rear in 0..40) {
            val x = step / 10f
            val stretch = tabStretch(x, rear / 10f)
            assertTrue(x - maxOf(0f, stretch) >= 0f)
            assertTrue(x - minOf(0f, stretch) <= 4f)
        }
    }

    @Test fun glassAndMotionCanBeFoundFromSettings() {
        for (term in listOf("液态玻璃", "色散", "动效", "减少透明度", "毛玻璃")) {
            assertTrue(settingsSections(term).any { section -> section.links.any { it.page == Page.Appearance } })
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun changingQualityDoesNotReorderNestedDismissHandlers() = withHeadlessGraphics {
        var sample by mutableStateOf(true)
        var nested by mutableStateOf(true)
        var parentClosed = false
        val window = ImageComposeScene(width = 48, height = 24) {
            ModalGate.Enter({ parentClosed = true }, backdrop = sample)
            if (nested) ModalGate.Enter({ nested = false })
        }
        val escape = KeyEvent(Key.Escape, KeyEventType.KeyDown)
        try {
            window.render(0).close()
            assertTrue(ModalGate.needsBackdrop)
            sample = false
            window.render(16_000_000).close()
            assertFalse(ModalGate.needsBackdrop)
            assertTrue(ModalGate.handle(escape))
            assertFalse(nested)
            assertFalse(parentClosed)
            window.render(32_000_000).close()
            assertTrue(ModalGate.handle(escape))
            assertTrue(parentClosed)
        } finally { window.close() }
        assertFalse(ModalGate.active)
    }

    @Test fun highDpiLensUsesTheCorrectSourceRectangleAtReducedResolution() = withHeadlessGraphics {
        assertEquals(.5f, lensScale(GlassTier.Reduced, 2f))
        assertEquals(1f, lensScale(GlassTier.Full, 2f))
        for (scale in listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)) checkMovingLens(scale)
    }

    private fun checkMovingLens(scale: Float) {
        fun px(dp: Int) = (dp * scale).roundToInt()
        var x by mutableIntStateOf(12)
        val window = ImageComposeScene(width = px(200), height = px(90), density = Density(scale)) {
            MaterialTheme(colorScheme = night) {
                val glass = rememberGlassScene(GlassTier.Reduced)
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().glassSource(glass, Color.White).drawBehind {
                        drawRect(Color.Blue)
                        drawRect(Color.Red, size = Size(size.width / 2, size.height))
                    })
                    GlassFace(Modifier.offset(x.dp, 20.dp).size(88.dp, 42.dp), glass, GlassRole.Floating, CircleShape)
                }
            }
        }
        try {
            for ((step, left) in listOf(12, 100, 56).withIndex()) {
                x = left
                window.render(step * 32_000_000L).close()
                window.render(step * 32_000_000L + 16_000_000L).use { image ->
                    Bitmap.makeFromImage(image).use { pixels ->
                        for (offset in listOf(22, 66)) {
                            val color = Color(pixels.getColor(px(left + offset), px(41)))
                            assertTrue(if (left + offset < 100) color.red - color.blue > .38f
                                else color.blue - color.red > .38f, "scale=$scale x=$left offset=$offset color=$color")
                        }
                    }
                }
            }
        } finally { window.close() }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun passiveBackdropDoesNotBlockEscapeOrReportModalActive() = withHeadlessGraphics {
        var toast by mutableStateOf(true)
        var sheet by mutableStateOf(false)
        val window = ImageComposeScene(width = 48, height = 24) {
            ModalGate.HoldBackdrop(toast)
            if (sheet) ModalGate.Enter({ sheet = false }, backdrop = false)
        }
        val escape = KeyEvent(Key.Escape, KeyEventType.KeyDown)
        try {
            window.render(0).close()
            assertTrue(ModalGate.needsBackdrop)
            assertFalse(ModalGate.active)
            assertFalse(ModalGate.handle(escape))
            sheet = true
            window.render(16_000_000).close()
            assertTrue(ModalGate.needsBackdrop)
            assertTrue(ModalGate.active)
            assertTrue(ModalGate.handle(escape))
            assertFalse(sheet)
            window.render(32_000_000).close()
            assertTrue(ModalGate.needsBackdrop)
            assertFalse(ModalGate.active)
            toast = false
            window.render(48_000_000).close()
            assertFalse(ModalGate.needsBackdrop)
        } finally { window.close() }
        assertFalse(ModalGate.needsBackdrop)
        assertFalse(ModalGate.active)
    }

    @Test fun glassMenuAndSidePanelRenderAcrossQualityTiers() = withHeadlessGraphics {
        for ((tier, density) in listOf(
            GlassTier.Full to 1f,
            GlassTier.Reduced to 2f,
            GlassTier.Frosted to 1f,
            GlassTier.Still to 1f,
            GlassTier.Off to 1f,
        )) {
            var expanded by mutableStateOf(true)
            val width = (360 * density).roundToInt()
            val height = (240 * density).roundToInt()
            val window = ImageComposeScene(width = width, height = height, density = Density(density)) {
                MaterialTheme(colorScheme = day) {
                    val chrome = rememberGlassScene(tier)
                    val panel = rememberGlassScene(if (ModalGate.needsBackdrop) tier else GlassTier.Off)
                    CompositionLocalProvider(LocalGlassTier provides tier, LocalChromeGlass provides chrome,
                        LocalPanelGlass provides panel) {
                        Box(Modifier.fillMaxSize().glassSource(panel, Color.White)) {
                            Box(Modifier.fillMaxSize().glassSource(chrome, Color.White).drawBehind {
                                drawRect(Color.Blue)
                            })
                            FloatingPanel(Modifier.offset(180.dp, 12.dp).size(160.dp, 200.dp),
                                radius = 20.dp, elevation = 12.dp, scene = LocalChromeGlass.current,
                                role = GlassRole.Panel) {
                                Spacer(Modifier.fillMaxSize())
                            }
                            Box(Modifier.offset(16.dp, 16.dp).size(32.dp)) {
                                CodaMenu(expanded, { expanded = false }) {
                                    Menu("播放下一首") { expanded = false }
                                    HorizontalDivider()
                                    Menu("加入播放队列") { expanded = false }
                                }
                            }
                        }
                    }
                }
            }
            try {
                window.render(0).close()
                window.render(16_000_000).use { image ->
                    Bitmap.makeFromImage(image).use { pixels ->
                        val side = Color(pixels.getColor((260 * density).roundToInt(), (110 * density).roundToInt()))
                        if (tier.refracts) {
                            assertTrue(side.blue - side.red > .18f, "Side panel should refract backdrop ($tier): $side")
                        } else if (tier == GlassTier.Off) {
                            assertEquals(day.surface, side, "Side panel should be opaque when Off")
                        }
                    }
                }
                assertEquals(tier != GlassTier.Off && tier != GlassTier.Still, ModalGate.needsBackdrop, "tier=$tier")
                expanded = false
                window.render(32_000_000).close()
                assertFalse(ModalGate.needsBackdrop, "tier=$tier")
            } finally { window.close() }
        }
    }

    @Test fun coloredArtworkCannotHideTheSelectedTab() = withHeadlessGraphics {
        fun contrast(a: Color, b: Color): Float {
            val x = a.luminance() + .05f
            val y = b.luminance() + .05f
            return maxOf(x, y) / minOf(x, y)
        }
        var cover by mutableStateOf(Color.White)
        var palette by mutableStateOf(day)
        var tier by mutableStateOf(GlassTier.Full)
        val window = ImageComposeScene(width = 140, height = 64) {
            MaterialTheme(colorScheme = palette) {
                val scene = rememberGlassScene(tier)
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().glassSource(scene, Color.White).drawBehind { drawRect(cover) })
                    Box(Modifier.offset(8.dp, 8.dp).size(104.dp, 48.dp)) {
                        GlassFace(Modifier.matchParentSize(), scene, GlassRole.Floating, CircleShape)
                        TabSelectionPill(Modifier.fillMaxSize().padding(4.dp), scene, lift = 0f)
                    }
                }
            }
        }
        var time = 0L
        try {
            for (scheme in listOf(day, night)) for (quality in listOf(GlassTier.Full, GlassTier.Reduced)) {
                palette = scheme
                tier = quality
                for (color in listOf(Color.Black, Color.White, Color.Red, Color.Green, Color.Blue, scheme.primary)) {
                    cover = color
                    window.render(time).close()
                    time += 16_000_000
                    window.render(time).use { image ->
                        Bitmap.makeFromImage(image).use { pixels ->
                            val tab = Color(pixels.getColor(60, 32))
                            assertTrue(contrast(tab, scheme.secondary) >= 3f, "icon $tab on $color ($quality)")
                            assertTrue(contrast(tab, scheme.onPrimaryContainer) >= 4.5f, "label $tab on $color ($quality)")
                        }
                    }
                }
            }
        } finally { window.close() }
    }

    @Test fun desktopLensBendsTheEdgeAndReleasesItsSourceWhenHidden() = withHeadlessGraphics {
        var tier by mutableStateOf(GlassTier.Full)
        var fill by mutableStateOf(Color.Blue)
        var progress by mutableFloatStateOf(1f)
        var recordings = 0
        lateinit var capture: GlassScene
        val window = ImageComposeScene(width = 144, height = 144) {
            MaterialTheme(colorScheme = day) {
                val scene = rememberGlassScene(tier)
                SideEffect { capture = scene }
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().glassSource(scene, Color.White).drawBehind {
                        recordings++
                        drawRect(fill)
                        drawRect(Color.Red, size = Size(22f, size.height))
                    })
                    GlassFace(Modifier.offset(16.dp, 12.dp).size(112.dp, 48.dp), scene, GlassRole.Selection, CircleShape)
                    // Also inspect the optics before the foreground contrast layer.
                    Spacer(Modifier.offset(16.dp, 84.dp).size(112.dp, 48.dp)
                        .glassFill(scene, GlassRole.Selection, CircleShape))
                    Spacer(Modifier.fillMaxSize().graphicsLayer().drawBehind {
                        drawRect(Color.Black, size = Size(progress, size.height))
                    })
                }
            }
        }
        var time = 0L
        fun render(): Pair<List<Color>, Color> {
            window.render(time).close()
            time += 16_000_000
            return window.render(time).use { image ->
                Bitmap.makeFromImage(image).use { pixels ->
                    (0..143).map { Color(pixels.getColor(it, 36)) } to Color(pixels.getColor(72, 108))
                }
            }
        }
        try {
            val (sample, blue) = render()
            val source = assertNotNull(capture.layer).graphicsLayer
            assertEquals(Color.Red, sample[12])
            assertTrue(sample[18].blue > sample[18].red, "Edge must bend the adjacent stripe: " + sample[18])
            assertTrue(sample[72].blue > .75f && blue.blue > .75f)
            val count = recordings
            progress = 8f
            assertEquals(Color.Black, render().first[6])
            assertEquals(count, recordings, "A playhead update must not draw the source page again")
            fill = Color.Green
            val (next, green) = render()
            assertEquals(count + 1, recordings, "Each content change should draw the source just once")
            assertTrue(green.green > .75f && green.blue < .5f)
            assertTrue(next[72].green > .75f && next[72].green > next[72].blue)
            tier = GlassTier.Reduced
            val reduced = render().first
            assertTrue(reduced[18].green > reduced[18].red, "Reduced lens must still bend the stripe")
            assertSame(source, capture.layer?.graphicsLayer)
            tier = GlassTier.Off
            render()
            assertTrue(source.isReleased)
            assertNull(capture.layer)
            assertNull(capture.haze)
            tier = GlassTier.Frosted
            render()
            val haze = assertNotNull(capture.haze)
            assertEquals(1, haze.areas.size)
            assertNull(capture.layer)
            tier = GlassTier.Still
            render()
            assertTrue(haze.areas.isEmpty(), "A static or suspended scene must detach the blur source")
            assertNull(capture.haze)
            assertNull(capture.layer)
        } finally { window.close() }
    }
}

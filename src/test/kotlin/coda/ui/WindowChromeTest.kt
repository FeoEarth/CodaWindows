// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import coda.core.Playback
import coda.core.QueueItem
import coda.core.Song
import coda.system.CaptionButton
import coda.system.CaptionState
import coda.system.decodeCaptionState
import java.awt.event.KeyEvent as VK
import java.util.Locale
import org.jetbrains.skiko.GraphicsApi
import kotlin.test.*

class WindowChromeTest {
    @Test fun firstDesktopLyricWindowFitsLargeDoubleLines() {
        assertEquals(140, defaultLyricHeight(26, true))
        assertEquals(140, defaultLyricHeight(64, false))
        assertEquals(164, defaultLyricHeight(64, true))
    }

    @Test fun shortSearchKeepsControlsInOneRowOnlyWhenTheSourceMenuAlsoFits() {
        for (integrated in listOf(false, true)) {
            assertTrue(WindowChrome(550.dp, 336.dp, false, integrated).inlineSearchActions)
            assertTrue(WindowChrome(540.dp, 509.dp, true, integrated).inlineSearchActions)
            assertFalse(WindowChrome(539.dp, 336.dp, true, integrated).inlineSearchActions)
            assertFalse(WindowChrome(560.dp, 510.dp, false, integrated).inlineSearchActions)
        }
    }

    @Test fun latinOnlyFacesMustNotDisplaceAvailableChineseAndKanaGlyphs() {
        val fallback = windowsTypeface(Locale.US) { name, sample ->
            when (name) {
                "Segoe UI Variable Text", "Noto Sans" -> sample.all { it.code < 128 }
                "Microsoft YaHei UI" -> 'あ' !in sample
                "Noto Serif CJK SC" -> true
                else -> false
            }
        }
        assertEquals("Noto Serif CJK SC", fallback)
        assertEquals("Microsoft YaHei UI", windowsTypeface(Locale.US) { name, sample ->
            name == "Microsoft YaHei UI" && 'あ' !in sample || name == "Segoe UI" && sample == "Coda"
        })
    }

    @Test fun zoomTracksMeasuredPositionHeightAndCornersEvenWhenTheMaskSettlesLater() {
        val chrome = WindowChrome(960.dp, 640.dp, false)
        val bounds = androidx.compose.ui.geometry.Rect(245f, 808f, 1001f, 902f)
        val origin = PlayerOrigin(bounds, 39f)
        fun pose(fraction: Float, mask: Float = fraction) = chrome.playerPose(1440f, 960f, 1.5f, fraction, origin, mask)
        val start = pose(0f)
        assertEquals(bounds.width, start.scale * 1440, .01f)
        assertEquals(bounds.height, start.maskHeight * start.scale, .01f)
        assertEquals(39f, start.corner * start.scale, .01f)
        assertEquals(bounds.center.x, 720f + start.x, .01f)
        assertEquals(bounds.center.y, 480f + start.y, .01f)
        val partial = pose(.6f, .4f)
        assertEquals(start.y * .4f, partial.y, .01f)
        assertEquals(start.corner * .6f, partial.corner, .01f)
        assertEquals(PlayerPose(1f, 0f, 0f, 960f, 0f), pose(1f))
        assertEquals(start, pose(0f))
    }

    @Test fun titleDragUsesOnlyTheMeasuredGapAndLeavesThePlayerHandleInteractive() {
        for (dpi in listOf(1f, 1.25f, 1.5f, 2f)) {
            fun px(dp: Int) = Math.round(dp * dpi)
            val width = px(560)
            val gap = IntRect(px(165), 0, px(312), px(40))
            val button = px(46)
            val zoom = IntRect(width - 2 * button, 0, width - button, px(32))
            val browser = captionArea(width, dpi, gap, zoom, player = false, blocked = false)
            assertEquals(gap.left, browser.left)
            assertEquals(gap.right, width - browser.rightInset)
            assertEquals(gap.bottom, browser.height)
            assertEquals(0, browser.handle)
            assertEquals(zoom, IntRect(browser.x, browser.y, browser.endX, browser.endY))
            val player = captionArea(width, dpi, gap, zoom, player = true, blocked = false)
            assertEquals(0, player.left)
            assertEquals(3 * button, player.rightInset)
            assertTrue(browser.rightInset >= 3 * button)
            assertTrue(player.handle >= px(120))
            assertTrue(player.left < (width - player.handle) / 2)
            assertTrue(width - player.rightInset > (width + player.handle) / 2)
            assertTrue(player.height <= px(34))
            val blocked = captionArea(width, dpi, gap, zoom, player = true, blocked = true)
            assertEquals(0, blocked.height)
            assertEquals(0, blocked.endX)
        }
    }

    @Test fun toolbarReservesWindowButtonsAndRetainsADragGap() {
        for (width in listOf(320, 360, 460, 509, 510, 544, 560, 743, 744, 1200)) {
            val chrome = WindowChrome(width.dp, 640.dp, false, integrated = true)
            assertTrue(chrome.toolbarEnd >= windowControlsInset + 16.dp)
            val account = if (chrome.compactAccount) 55.dp else 215.dp
            val actions = if (chrome.compact) 72.dp else 108.dp
            val spinner = if (width >= 360) 25.dp else 0.dp
            val gap = width.dp - chrome.side - account - 16.dp - spinner - actions - chrome.toolbarEnd
            assertTrue(gap >= 10.dp, "width=$width gap=$gap")
            val playlistActions = (3 * chrome.playlistHit + if (chrome.compact) 0 else 36).dp
            val playlistGap = width.dp - chrome.side - 36.dp - 16.dp - spinner - playlistActions - chrome.toolbarEnd
            assertTrue(playlistGap >= 10.dp, "playlist width=$width gap=$playlistGap")
            val external = WindowChrome(width.dp, 640.dp, false)
            assertEquals(external.side, external.toolbarEnd)
        }
    }

    @Test fun hoveringButtonsDoesNotRepublishTheSameNativeBounds() {
        val calls = mutableListOf<coda.system.CaptionArea>()
        val bar = TitleBar { calls.add(it) }
        val area = captionArea(560, 1f, IntRect(160, 0, 310, 48), IntRect(468, 0, 514, 48), false, false)
        bar.publish(area)
        for (button in CaptionButton.entries) {
            bar.state = CaptionState(button, true)
            bar.publish(area.copy())
        }
        bar.publish(area.copy(height = 40))
        assertEquals(listOf(area, area.copy(height = 40)), calls)
    }

    @Test fun integratedCompactWindowsAlwaysPlaceTheMiniPlayerAboveTheTabs() {
        for (width in listOf(320, 360, 484, 550, 743, 775)) for (height in listOf(320, 336, 509, 510, 639, 640, 780)) {
            val chrome = WindowChrome(width.dp, height.dp, true, integrated = true)
            assertTrue(chrome.stacked)
            assertEquals(width.dp - chrome.side * 2, chrome.playerWidth)
            assertTrue(chrome.clearance >= chrome.bottom + chrome.tabHeight + chrome.gap + 52.dp)
            assertTrue(height.dp - chrome.top - chrome.clearance >= 170.dp)
            val pose = chrome.playerPose(width.toFloat(), height.toFloat(), 1f, 0f)
            assertEquals(0f, pose.x)
            assertEquals(height / 2f - (chrome.bottom + chrome.tabHeight + chrome.gap).value - 26f, pose.y)
        }
    }

    @Test fun thresholdsUseAvailableWidthAndKeepPlayerControlsReachable() {
        assertTrue(WindowChrome(743.dp, 720.dp, false).compact)
        assertFalse(WindowChrome(744.dp, 720.dp, false).compact)
        assertTrue(WindowChrome(775.dp, 720.dp, true).compact)
        assertFalse(WindowChrome(776.dp, 720.dp, true).compact)
        assertTrue(WindowChrome(650.dp, 650.dp, true).stacked)
        assertEquals(1360.dp, WindowChrome(2300.dp, 1200.dp, false).bar)
        for (width in 484..1520) {
            for (previous in listOf(false, true)) {
                val chrome = WindowChrome(width.dp, 331.dp, previous)
                assertFalse(chrome.stacked)
                assertTrue(chrome.playerWidth >= 310.dp, "width=$width previous=$previous")
                assertTrue(331.dp - chrome.top - chrome.clearance >= 220.dp)
                assertTrue(chrome.clearance >= chrome.bottom + 52.dp)
            }
        }
        assertTrue(WindowChrome(458.dp, 360.dp, true).stacked)
        assertFalse(WindowChrome(544.dp, 331.dp, true).stacked)
        assertFalse(Command.Previous.available(hasTrack = true, radio = true))
    }

    @Test fun landscapeCapsulesMatchAdaptiveDesktopBar() {
        // 1200 − 2 × 20 side margins, then two 10dp gaps and 7 capped cells.
        val wide = WindowChrome(1200.dp, 780.dp, false)
        assertEquals(176.dp, wide.leading)
        assertEquals(732.dp, wide.playerWidth)
        assertEquals(232.dp, wide.trailing)
        val smallest = WindowChrome(744.dp, 331.dp, false)
        assertEquals(46.dp, smallest.cell)
        assertEquals(346.dp, smallest.playerWidth)
        assertEquals(12.dp, smallest.bottom)
        val stacked = WindowChrome(650.dp, 640.dp, true)
        assertEquals(626.dp, stacked.playerWidth)
        assertEquals(142.dp, stacked.clearance)
        assertEquals(64.dp, stacked.tabHeight)
        assertEquals(48.dp, stacked.top)
        assertEquals(40.dp, smallest.top)
    }

    @Test fun stackedTabsLeaveRoomForTheLastRowAndKeepLibraryDestinations() {
        for (w in listOf(420, 483, 560, 743, 775)) for (h in listOf(370, 509, 510, 639, 640, 720)) {
            val chrome = WindowChrome(w.dp, h.dp, true)
            if (!chrome.stacked) continue
            val covered = chrome.bottom + chrome.tabHeight + chrome.gap + 52.dp
            assertEquals(when { chrome.short -> 5.dp; h < 640 -> 8.dp; else -> 12.dp }, chrome.clearance - covered)
            assertEquals(when { chrome.short -> 103.dp; h < 640 -> 122.dp; else -> 142.dp }, chrome.clearance)
            assertTrue(chrome.tabHeight >= 38.dp)
        }
        assertEquals(listOf(Page.Cloud, Page.History, Page.Downloads, Page.Collections), libraryLinks.map { it.page })
    }

    @Test fun onlySoftwareAdaptersTriggerTheCpuFallback() {
        assertNull(RenderMode.Auto.backend { 1 })
        assertNull(RenderMode.Auto.backend { -1 })
        assertEquals("SOFTWARE", RenderMode.Auto.backend { 0 })
        assertEquals("SOFTWARE", RenderMode.Direct3D.backend { 0 })
        assertEquals("DIRECT3D", RenderMode.Direct3D.backend { 1 })
        // A compatibility layer may advertise hardware over a CPU OpenGL driver.
        assertEquals("SOFTWARE", RenderMode.Auto.backend { 2 })
        assertEquals("DIRECT3D", RenderMode.Direct3D.backend { 2 })
        assertEquals("OPENGL", RenderMode.OpenGL.backend { error("Direct3D is not involved") })
        assertEquals("SOFTWARE", RenderMode.Software.backend { error("No hardware probe needed") })
    }

    @Test fun rendererDefaultsKeepExplicitBackendAndSkikoOverrides() {
        val node = java.util.prefs.Preferences.userRoot().node("coda-test-" + java.util.UUID.randomUUID())
        try {
            val properties = java.util.Properties()
            properties.setProperty("skiko.renderApi", "SOFTWARE")
            configureRenderer(node, properties)
            assertEquals("false", properties.getProperty("skiko.gc.auto"))
            val liveResize = "skiko.rendering.windows.direct3DSynchronousLiveResize"
            assertEquals("true", properties.getProperty(liveResize))
            assertEquals("SOFTWARE", properties.getProperty("skiko.renderApi"))

            properties.setProperty("skiko.gc.auto", "true")
            properties.setProperty(liveResize, "false")
            configureRenderer(node, properties)
            assertEquals("true", properties.getProperty("skiko.gc.auto"))
            assertEquals("false", properties.getProperty(liveResize))
        } finally { node.removeNode() }
    }

    @Test fun windowsSoftwareRenderingDoesNotOpenASecondDirect3dDeviceForAwt() {
        fun configure(mode: RenderMode, gpu: Int = 1, windows: Boolean = true, env: String? = null,
                      api: String? = null, d3d: String? = null) = java.util.Properties().apply {
            if (api != null) setProperty("skiko.renderApi", api)
            if (d3d != null) setProperty("sun.java2d.d3d", d3d)
            configureBackend(mode, windows, env) { gpu }
        }
        val fallback = configure(RenderMode.Auto, gpu = 0)
        assertEquals("SOFTWARE", fallback.getProperty("skiko.renderApi"))
        assertEquals("false", fallback.getProperty("sun.java2d.d3d"))
        assertEquals("false", configure(RenderMode.Auto, gpu = 2).getProperty("sun.java2d.d3d"))
        assertNull(configure(RenderMode.Direct3D, gpu = 2).getProperty("sun.java2d.d3d"))
        assertEquals("false", configure(RenderMode.Software).getProperty("sun.java2d.d3d"))
        assertEquals("true", configure(RenderMode.Software, d3d = "true").getProperty("sun.java2d.d3d"))
        assertEquals("false", configure(RenderMode.Auto, api = "SOFTWARE").getProperty("sun.java2d.d3d"))
        for (api in listOf("SOFTWARE_FAST", "SOFTWARE_COMPAT", "DIRECT_SOFTWARE")) {
            assertEquals("false", configure(RenderMode.Auto, env = api).getProperty("sun.java2d.d3d"))
        }
        assertNull(configure(RenderMode.Software, windows = false).getProperty("sun.java2d.d3d"))
        assertNull(configure(RenderMode.Software, env = "DIRECT3D").getProperty("sun.java2d.d3d"))
        for (mode in listOf(RenderMode.Auto, RenderMode.Direct3D, RenderMode.OpenGL)) {
            assertNull(configure(mode).getProperty("sun.java2d.d3d"))
        }
    }

    @Test fun graphicsPreferencesSurviveRestartAndRejectUnknownModes() {
        val node = java.util.prefs.Preferences.userRoot().node("coda-test-" + java.util.UUID.randomUUID())
        try {
            node.put("ui.renderer", "unknown")
            node.put(FLUID_KEY, "unknown")
            val options = PlayerGraphicsSettings(node)
            assertEquals(RenderMode.Auto, options.initial)
            assertEquals(FluidQuality.Auto, options.quality)
            options.select(RenderMode.Software)
            options.select(FluidQuality.Low)
            assertEquals(RenderMode.Auto, options.initial)
            val restored = PlayerGraphicsSettings(node)
            assertEquals(RenderMode.Software, restored.initial)
            assertEquals(FluidQuality.Low, restored.quality)
            restored.select(RenderMode.Direct3D)
            assertEquals(RenderMode.Direct3D, RenderMode.read(node, windows = true))
            assertEquals(RenderMode.Auto, RenderMode.read(node, windows = false))
        } finally { node.removeNode() }
    }

    @Test fun framesReleaseTheirPlaybackAndBackgroundAdaptsToLoad() {
        val frames = PlayerFrames()
        val first = Playback(playing = true, positionMs = 210)
        frames.publish(first)
        val sample = frames.sample
        val next = first.copy(positionMs = 270)
        frames.publish(next)
        assertSame(sample, frames.sample)
        assertEquals(next, sample?.value)
        frames.publish(null)
        assertNull(frames.sample)
        val screen = IntSize(2560, 1440)
        assertEquals(0L, fluidIntervalMs(FluidQuality.Off, true, screen, 20))
        assertTrue(fluidIntervalMs(FluidQuality.Auto, true, screen, 16) >
            fluidIntervalMs(FluidQuality.Auto, true, screen, 3))
        assertTrue(fluidIntervalMs(FluidQuality.Auto, false, screen, 10) >
            fluidIntervalMs(FluidQuality.Auto, true, screen, 10))
        assertTrue(sameRailPosition(first, next, 100))
        assertFalse(sameRailPosition(next, first, 100))
        assertFalse(sameRailPosition(first, next.copy(playing = false), 100))
        assertFalse(sameRailPosition(first, next.copy(currentId = "other"), 100))
        assertFalse(sameRailPosition(first.copy(positionMs = 990), next.copy(positionMs = 1001), 100))
    }

    @Test fun rendererControlsBackdropSamplingEvenAtHighDpi() {
        for (api in listOf(GraphicsApi.DIRECT3D, GraphicsApi.OPENGL, GraphicsApi.METAL)) assertTrue(api.accelerated())
        for (api in listOf(GraphicsApi.SOFTWARE_COMPAT, GraphicsApi.SOFTWARE_FAST, GraphicsApi.UNKNOWN)) assertFalse(api.accelerated())
        for (density in listOf(1f, 1.25f, 2f, 3f, 4f)) {
            val gpu = glassInputScale(density, true)
            assertTrue(gpu in .25f.. .5f)
            assertTrue(gpu > glassInputScale(density, false))
        }
        assertEquals(.125f, glassInputScale(2f, false))
    }

    @Test fun fluidRenderingPreservesAspectRatioAndRespectsTheBackendBudget() {
        val screen = IntSize(3840, 2160)
        assertEquals(IntSize(960, 540), fluidViewport(screen, FluidQuality.Auto, true))
        assertEquals(IntSize(640, 360), fluidViewport(screen, FluidQuality.Low, true))
        assertEquals(screen, fluidViewport(screen, FluidQuality.High, true))
        assertEquals(IntSize(288, 162), fluidViewport(screen, FluidQuality.Auto, false))
        assertEquals(IntSize(270, 480), fluidViewport(IntSize(2160, 3840), FluidQuality.High, false))
        val small = IntSize(128, 64)
        assertEquals(small, fluidViewport(small, FluidQuality.Low, false))
    }

    @Test fun windowsFontMatchesTheDisplayScriptAndFallsBackToInstalledFaces() {
        val fonts = setOf("Yu Gothic UI", "Microsoft JhengHei UI", "Microsoft YaHei UI", "Segoe UI Variable Text")
        assertEquals("Yu Gothic UI", windowsTypeface(Locale.JAPAN) { name, _ -> name in fonts })
        assertEquals("Microsoft JhengHei UI", windowsTypeface(Locale.TAIWAN) { name, _ -> name in fonts })
        assertEquals("Microsoft JhengHei UI", windowsTypeface(Locale.forLanguageTag("zh-Hant")) { name, _ -> name in fonts })
        assertEquals("Microsoft YaHei UI", windowsTypeface(Locale.CHINA) { name, _ -> name in fonts })
        assertEquals("Segoe UI Variable Text", windowsTypeface(Locale.US) { name, _ -> name in fonts })
        assertEquals("Segoe UI", windowsTypeface(Locale.CHINA) { name, _ -> name == "Segoe UI" })
        assertEquals("Noto Sans", windowsTypeface(Locale.US) { name, _ -> name == "Noto Sans" })
        assertNull(windowsTypeface(Locale.JAPAN) { _, _ -> false })
    }

    @Test fun zoomUsesTheActualPlayerCapsuleInWideStackedAndInlineWindows() {
        for ((w,h) in listOf(1200 to 780, 2200 to 920, 650 to 640, 560 to 331)) {
            val c = WindowChrome(w.dp, h.dp, false)
            for (dpi in listOf(1f, 1.25f, 2f)) {
                val width = w * dpi
                val height = h * dpi
                val start = c.playerPose(width, height, dpi, 0f)
                val left = (width - c.bar.value * dpi) / 2 + if (c.stacked) 0f else (c.leading + c.gap).value * dpi
                val bottomInset = c.bottom.value + if (c.stacked) (c.tabHeight + c.gap).value else 0f
                assertEquals(left, (1f - start.scale) * width / 2 + start.x, .01f)
                assertEquals(c.playerWidth.value * dpi, width * start.scale, .01f)
                assertEquals(height - (bottomInset + 26) * dpi, height / 2 + start.y, .01f)
                assertEquals(52 * dpi, start.maskHeight * start.scale, .01f)
                assertEquals(PlayerPose(1f, 0f, 0f, height, 0f),
                    c.playerPose(width, height, dpi, 1f))
            }
        }
    }

    @Test fun draggingUsesContinuousPositionsClampedToTabCenters() {
        assertEquals(0f, tabPosition(-60f, 300, 3))
        assertEquals(0f, tabPosition(50f, 300, 3))
        assertEquals(.5f, tabPosition(100f, 300, 3))
        assertEquals(1f, tabPosition(150f, 300, 3))
        assertEquals(2f, tabPosition(310f, 300, 3))
        assertEquals(3f, tabPosition(196f, 224, 4))
    }

    @Test fun dwmTakesColorRefWithoutAlpha() {
        assertEquals(0x373229, coda.system.colorRef(0xff293237.toInt()))
        assertEquals(0x030201, coda.system.colorRef(0x00010203))
    }

    @Test fun altDistinguishesSystemShortcutsAndMenuAccessKeys() {
        val menu = ApplicationMenu()
        fun alt(key: Int, down: Boolean = true, ctrl: Boolean = false) =
            menu.handle(key, down, down, false, ctrl) { emptyList() }
        assertTrue(alt(VK.VK_ALT))
        assertFalse(menu.open)
        alt(VK.VK_ALT, down = false)
        assertEquals(MenuGroup.File, menu.group)
        alt(VK.VK_V)
        assertEquals(MenuGroup.View, menu.group)
        assertTrue(alt(VK.VK_UNDEFINED, down = false))
        for (key in listOf(VK.VK_SPACE, VK.VK_F4, VK.VK_TAB)) {
            alt(VK.VK_ALT)
            assertFalse(alt(key))
            alt(VK.VK_ALT, down = false)
            assertFalse(menu.open)
        }
        assertFalse(alt(VK.VK_UNDEFINED, down = false))
        assertFalse(alt(VK.VK_P, ctrl = true))
        assertFalse(menu.open)
    }

    @Test fun shortcutsReserveTextEntryAndWindowAccessKeys() {
        assertFalse(shortcutAllowed(Command.Search, VK.VK_A))
        for (key in listOf(VK.VK_C, VK.VK_V, VK.VK_X, VK.VK_Z, VK.VK_Y))
            assertFalse(shortcutAllowed(Command.Search, key + (1 shl 16)))
        assertFalse(shortcutAllowed(Command.Search, VK.VK_Z + (2 shl 16)))
        assertTrue(shortcutAllowed(Command.Search, VK.VK_F + (1 shl 16)))
        assertTrue(shortcutAllowed(Command.Search, VK.VK_F3))
        assertFalse(shortcutAllowed(Command.Full, VK.VK_F10))
        for (key in listOf(VK.VK_F4, VK.VK_SPACE, VK.VK_LEFT, VK.VK_F, VK.VK_V, VK.VK_P, VK.VK_H))
            assertFalse(shortcutAllowed(Command.Toggle, key + (4 shl 16)))
    }

    @Test fun searchRebindingRespectsEditorsAndSystemBack() {
        val ctrl = 1 shl 16
        val shift = 2 shl 16
        val alt = 4 shl 16
        assertTrue(searchFromEditor(ctrl + VK.VK_F))
        assertTrue(searchFromEditor(ctrl + shift + VK.VK_K))
        assertTrue(searchFromEditor(VK.VK_F3))
        assertFalse(searchFromEditor(VK.VK_F10))
        assertFalse(searchFromEditor(alt + ctrl + VK.VK_E))
        for (key in listOf(VK.VK_A, VK.VK_C, VK.VK_V, VK.VK_X, VK.VK_Z, VK.VK_Y, VK.VK_DELETE,
            VK.VK_HOME, VK.VK_END, VK.VK_LEFT, VK.VK_BACK_SPACE, VK.VK_INSERT, VK.VK_SPACE)) {
            assertFalse(searchFromEditor(ctrl + key))
            assertFalse(searchFromEditor(ctrl + shift + key))
        }
        assertFalse(shortcutAllowed(Command.Search, alt + shift + VK.VK_LEFT))
    }

    @Test fun sleepMenuTracksSongAndAllowsCancellationAfterQueueIsCleared() {
        val empty = Playback()
        val track = QueueItem(Song("local", "track", "歌曲"))
        val playing = Playback(queue = listOf(track), currentId = track.id)
        assertTrue(empty.sleepMenuRows {}.none { it.enabled })
        var scheduled: Int? = null
        val rows = playing.sleepMenuRows { scheduled = it }
        assertFalse(rows.last().enabled)
        rows.first { it.title == "30 分钟" }.run()
        assertEquals(30, scheduled)
        assertTrue(playing.copy(sleepAtEnd = true).sleepMenuTitle().contains("本曲结束"))
        val timer = empty.copy(sleepUntilMs = 1_800_000L)
        assertTrue(timer.sleepMenuTitle().contains("停止"))
        timer.sleepMenuRows { scheduled = it }.single { it.enabled }.run()
        assertEquals(0, scheduled)
    }

    @Test fun firstEnterOnlySelectsAndAltClickDoesNotToggleTheMenu() {
        val menu = ApplicationMenu()
        var invoked = 0
        val actions = listOf(MenuAction("禁用", enabled = false) { fail() }, MenuAction("打开") { invoked++ })
        fun key(code: Int, down: Boolean = true) = menu.handle(code, down, false, false, false) { actions }
        key(VK.VK_ALT)
        menu.pointerPressed()
        key(VK.VK_ALT, down = false)
        assertFalse(menu.open)
        key(VK.VK_F10)
        assertTrue(key(VK.VK_ENTER))
        assertEquals(1, menu.index)
        assertEquals(0, invoked)
        assertTrue(key(VK.VK_SPACE))
        assertEquals(1, invoked)
        assertFalse(menu.open)
    }

    @Test fun keyboardWrapsSkipsDisabledRowsAndLeavesOneLevelAtATime() {
        val menu = ApplicationMenu()
        var called = 0
        val actions = listOf(MenuAction("无效", enabled = false) { fail() },
            MenuAction("播放") { called++ }, MenuAction("定时关闭", timer = true))
        fun key(key: Int) = menu.handle(key, true, false, false, false) { actions }
        assertFalse(key(VK.VK_ENTER))
        key(VK.VK_F10)
        key(VK.VK_LEFT)
        assertEquals(MenuGroup.Help, menu.group)
        key(VK.VK_RIGHT)
        key(VK.VK_P)
        assertEquals(MenuGroup.Playback, menu.group)
        key(VK.VK_DOWN)
        assertEquals(1, menu.index)
        key(VK.VK_UP)
        assertEquals(2, menu.index)
        key(VK.VK_RIGHT)
        assertTrue(menu.timer)
        key(VK.VK_ESCAPE)
        assertFalse(menu.timer)
        assertTrue(menu.open)
        assertEquals(2, menu.index)
        key(VK.VK_HOME)
        key(VK.VK_ENTER)
        assertEquals(1, called)
        assertFalse(menu.open)
        key(VK.VK_F10)
        key(VK.VK_ESCAPE)
        assertFalse(menu.open)
        assertEquals(1, called)
    }

    @Test fun nativeCaptionButtonsUseWindowsOrderAndKeepPressSeparateFromHover() {
        val buttons = listOf(CaptionButton.Minimize, CaptionButton.Maximize, CaptionButton.Close)
        assertEquals(buttons, CaptionButton.entries)
        assertEquals(138.dp, windowControlsInset)
        for ((code, button) in listOf(8, 9, 20).zip(buttons)) {
            assertEquals(CaptionState(button), decodeCaptionState("$code"))
            assertEquals(CaptionState(button, pressed = true), decodeCaptionState("-$code"))
        }
        for (code in listOf("", "0", "1", "2", "-3", "invalid")) assertEquals(CaptionState(), decodeCaptionState(code))
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// Normalized placement follows Coda's Features/Player/DesktopLyrics.swift.
package coda.ui

import androidx.compose.runtime.*
import java.awt.Dimension
import java.awt.Frame
import java.awt.Insets
import java.awt.event.WindowStateListener
import java.util.prefs.Preferences
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.beans.PropertyChangeListener
import javax.swing.Timer
import kotlin.math.*

/**
 * OpenJDK Win32GraphicsConfig retains each monitor origin in virtual desktop coordinates.
 * It already scales the width/height and WToolkit scales the taskbar insets. Compose
 * Window.setSizeImpl also uses logical AWT dimensions (including non-client chrome).
 * Never divide these values or scale the virtual-desktop origin a second time.
 */
internal data class Area(
    val id: String, val rect: Rectangle, val scaleX: Double = 1.0, val scaleY: Double = 1.0,
    val originX: Int = rect.x, val originY: Int = rect.y,
) {
    // Only for comparing a single native window with another monitor's work area.
    // The OS supplies physical origins but logical offsets relative to those origins.
    fun relativeTo(peer: Area): Rectangle {
        if (this == peer) return rect
        fun x(value: Int) = peer.originX + ((originX - peer.originX + (value - originX) * scaleX) / peer.scaleX).roundToInt()
        fun y(value: Int) = peer.originY + ((originY - peer.originY + (value - originY) * scaleY) / peer.scaleY).roundToInt()
        val left = x(rect.x)
        val top = y(rect.y)
        return Rectangle(left,top,x(rect.x + rect.width) - left,y(rect.y + rect.height) - top)
    }
}

internal fun workArea(bounds: Rectangle, insets: Insets): Rectangle {
    val left = insets.left.coerceIn(0, (bounds.width - 1).coerceAtLeast(0))
    val top = insets.top.coerceIn(0, (bounds.height - 1).coerceAtLeast(0))
    return Rectangle(bounds.x + left, bounds.y + top,
        (bounds.width - left - insets.right.coerceAtLeast(0)).coerceAtLeast(1),
        (bounds.height - top - insets.bottom.coerceAtLeast(0)).coerceAtLeast(1))
}

internal fun placement(area: Rectangle, width: Int, height: Int, x: Double, y: Double): Rectangle {
    val w = width.coerceIn(1, max(1, area.width))
    val h = height.coerceIn(1, max(1, area.height))
    fun place(space: Int, value: Double) = (space * (if (value.isFinite()) value.coerceIn(0.0,1.0) else .5)).roundToInt()
    return Rectangle(area.x + place(area.width - w, x), area.y + place(area.height - h, y), w, h)
}

private fun monitors(): List<Area> = runCatching {
    val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val primary = env.defaultScreenDevice
    env.screenDevices.sortedByDescending { it == primary }.mapNotNull { device ->
        // During hotplug the old GraphicsDevice can disappear between these calls.
        runCatching {
            val config = device.defaultConfiguration
            val bounds = config.bounds
            if (bounds.isEmpty) return@mapNotNull null
            val rect = workArea(bounds, Toolkit.getDefaultToolkit().getScreenInsets(config))
            val transform = config.defaultTransform
            Area(device.iDstring, rect, transform.scaleX, transform.scaleY, bounds.x, bounds.y)
        }.getOrNull()
    }
}.getOrDefault(emptyList())

internal fun List<Area>.best(rectangle: Rectangle, deviceId: String? = null): Area {
    fun overlap(screen: Area): Long {
        val common = screen.rect.intersection(rectangle)
        return max(0, common.width).toLong() * max(0, common.height)
    }
    // Mixed-DPI layouts can have overlapping logical rectangles or gaps.
    // Trust the device chosen by the peer when it intersects the window.
    return firstOrNull { it.id == deviceId && overlap(it) > 0 } ?: maxBy(::overlap)
}

internal fun minimumFrame(work: Rectangle) = Dimension(min(560,work.width), min(370,work.height))

/** Keep deliberate cross-monitor moves, including Windows Snap's hidden borders.
 * Refit to one monitor only when the visible frame actually extends off the desktop. */
internal fun fitDragged(bounds: Rectangle, screen: Area, screens: List<Area>, fallback: Rectangle): Rectangle {
    val minimum = minimumFrame(screen.rect)
    if (bounds.width < minimum.width || bounds.height < minimum.height) return fallback
    val visible = Rectangle(bounds.x + 10,bounds.y,bounds.width - 20,bounds.height - 10)
    if (visible.isEmpty) return fallback
    // Snap hides a narrow resize border on both sides of a tiled window.
    // A one-sided overflow on a small work area is an actual overrun, including
    // the 522×370 frame returned by Windows on a 512×360 @2x work area.
    val area = screen.rect
    // A full-height tile has an outer resize border on one side and below.
    // Keep the tiny-work-area fallback for programmatic min-size overflows.
    val sideBorder = (area.x - bounds.x in 1..10) || (bounds.x + bounds.width - area.x - area.width in 1..10)
    val tiled = bounds.y == area.y && bounds.width < area.width && sideBorder && area.contains(visible)
    if (tiled) return bounds
    val over = bounds.width > area.width &&
        (bounds.x >= area.x || bounds.maxX <= area.maxX) ||
        bounds.height > area.height && bounds.y >= area.y
    if (!over && area.contains(visible)) return bounds
    val work = screens.map { it.relativeTo(screen) }.filter { it.intersects(visible) }
    if (work.size < 2) return fallback
    val outside = java.awt.geom.Area(visible)
    for (area in work) {
        // Fractional scaling can round the same seam to neighboring pixels.
        outside.subtract(java.awt.geom.Area(Rectangle(area).apply { grow(1,1) }))
    }
    if (outside.isEmpty) return bounds
    // Two side-by-side panels of different heights. Keep horizontal placement
    // while making the caption and bottom controls fit above both taskbars.
    val top = work.maxOf { it.y }
    val bottom = work.minOf { it.y + it.height }
    if (bottom - top < minimum.height) return fallback
    val height = min(bounds.height,bottom - top)
    val adjusted = Rectangle(bounds.x,bounds.y.coerceIn(top,bottom - height),bounds.width,height)
    val strip = java.awt.geom.Area(Rectangle(visible.x,adjusted.y,visible.width,adjusted.height))
    work.forEach { strip.subtract(java.awt.geom.Area(Rectangle(it).apply { grow(1,1) })) }
    return if (strip.isEmpty) adjusted else fallback
}

internal data class MainBounds(
    val screen: String = "",
    val width: Int = 1200,
    val height: Int = 780,
    val x: Double = .5,
    val y: Double = .5,
    val maximized: Boolean = false,
) {
    fun restore(screens: List<Area>): Rectangle {
        val area = (screens.firstOrNull { it.id == screen } ?: screens.first()).rect
        val minimum = minimumFrame(area)
        return placement(area, width.coerceAtLeast(minimum.width), height.coerceAtLeast(minimum.height), x, y)
    }

    fun record(screen: Area, bounds: Rectangle, state: Int): MainBounds {
        if (state and Frame.ICONIFIED != 0) return this
        if (state and Frame.MAXIMIZED_BOTH != 0) return copy(screen = screen.id, maximized = true)
        if (bounds.isEmpty) return this
        val area = screen.rect
        fun fraction(offset: Int, available: Int) =
            if (available <= 0) .5 else (offset.toDouble() / available).coerceIn(0.0,1.0)
        return MainBounds(screen.id, bounds.width, bounds.height,
            fraction(bounds.x - area.x, area.width - bounds.width),
            fraction(bounds.y - area.y, area.height - bounds.height))
    }

    fun store(prefs: Preferences) {
        // Retain the original size keys so earlier installations migrate in place.
        prefs.putInt("width",width)
        prefs.putInt("height",height)
        prefs.put("ui.main.screen",screen)
        prefs.putDouble("ui.main.x",x)
        prefs.putDouble("ui.main.y",y)
        prefs.putBoolean("ui.main.maximized",maximized)
    }
}

internal fun loadMainBounds(prefs: Preferences) = MainBounds(
    prefs.get("ui.main.screen",""), prefs.getInt("width",1200), prefs.getInt("height",780),
    prefs.getDouble("ui.main.x",.5), prefs.getDouble("ui.main.y",.5), prefs.getBoolean("ui.main.maximized",false)
)

internal fun MainBounds.initialFrame(): Rectangle =
    restore(monitors().ifEmpty { listOf(Area("", Rectangle(0,0,560,370))) })

/** AWT events are in outer-frame units. Do not feed maximized dimensions back into
 * the normal restore rectangle, or a later double-click will appear to do nothing. */
@Composable
internal fun TrackMainBounds(target: Frame, prefs: Preferences, initial: MainBounds) {
    DisposableEffect(target) {
        var screens = monitors()
        var normal = initial
        fun sync() {
            if (!target.isDisplayable || !target.isShowing || target.extendedState and Frame.ICONIFIED != 0) return
            val current = monitors()
            if (current.isEmpty()) return
            val changed = screens != current
            screens = current
            val bounds = target.bounds
            val screen = current.best(bounds, target.graphicsConfiguration?.device?.iDstring)
            val minimum = minimumFrame(screen.rect)
            if (minimum != target.minimumSize) target.minimumSize = minimum
            val state = target.extendedState
            val next = if (changed && state == Frame.NORMAL) {
                // On unplug use the primary screen. On DPI/taskbar changes keep
                // the previous logical size and normalized relative position.
                normal.copy(maximized = false)
            } else normal.record(screen,bounds,state)
            if (state == Frame.NORMAL) {
                val restored = next.restore(current)
                val fitted = if (changed) restored else fitDragged(bounds,screen,current,restored)
                if (bounds != fitted) target.bounds = fitted
            }
            val actual = target.bounds
            val settled = next.record(current.best(actual,target.graphicsConfiguration?.device?.iDstring),actual,state)
            if (settled != normal) {
                normal = settled
                normal.store(prefs)
            }
        }
        val debounce = Timer(350) { sync() }.apply { isRepeats = false }
        val observer = object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent) = debounce.restart()
            override fun componentResized(e: ComponentEvent) = debounce.restart()
            override fun componentShown(e: ComponentEvent) = debounce.restart()
            override fun componentHidden(e: ComponentEvent) { debounce.stop() }
        }
        val states = WindowStateListener { debounce.restart() }
        val displayChange = PropertyChangeListener {
            if (target.isShowing) debounce.restart()
        }
        val focusChange = object : WindowFocusListener {
            override fun windowGainedFocus(e: WindowEvent) {
                if (target.isShowing && !debounce.isRunning && screens != monitors()) debounce.restart()
            }
            override fun windowLostFocus(e: WindowEvent) {}
        }
        target.addComponentListener(observer)
        target.addWindowStateListener(states)
        target.addPropertyChangeListener("graphicsConfiguration", displayChange)
        target.addWindowFocusListener(focusChange)
        debounce.restart()
        onDispose {
            target.removeComponentListener(observer)
            target.removeWindowStateListener(states)
            target.removePropertyChangeListener("graphicsConfiguration", displayChange)
            target.removeWindowFocusListener(focusChange)
            debounce.stop()
            sync()
        }
    }
}

// Avoid hiding the button that opened the first desktop lyrics window.
// Work in the peer's logical coordinates, including negative monitor origins.
internal fun avoidPlayer(area: Rectangle, lyrics: Rectangle, controls: Rectangle): Rectangle {
    if (!lyrics.intersects(controls)) return lyrics
    val last = area.y + area.height - lyrics.height
    val below = controls.y + controls.height
    val above = controls.y - lyrics.height
    val y = when {
        below <= last -> minOf(last, below + 8)
        above >= area.y -> maxOf(area.y, above - 8)
        // A very small work area cannot hold both. Leave the larger part visible.
        above - area.y >= last - below -> area.y
        else -> last
    }
    return Rectangle(lyrics.x, y, lyrics.width, lyrics.height)
}

private fun Session.initialLyricsBounds(screen: Area, preferred: Rectangle): Rectangle {
    val bar = playerOrigin?.frame ?: return preferred
    if (background || full || !window.isShowing || screen.id != window.graphicsConfiguration?.device?.iDstring)
        return preferred
    val top = window.y + window.insets.top + floor(bar.top / screen.scaleY).toInt()
    // Include the tab row below the compact player.
    val controls = Rectangle(window.x, top, window.width, window.y + window.height - top)
    return avoidPlayer(screen.rect, preferred, controls)
}

internal fun defaultLyricHeight(size: Int, double: Boolean) =
    if (double) maxOf(140, ceil(size * 2.4).toInt() + 10) else 140

internal fun Session.companionBounds(key: String, center: Boolean, screens: List<Area> = monitors()): Rectangle? {
    if (screens.isEmpty()) return null
    val prefix = "ui.$key."
    val id = prefs.get(prefix + "screen", "")
    val screen = screens.find { it.id == id } ?: screens.best(window.bounds, window.graphicsConfiguration?.device?.iDstring)
    val defaultY = if (key == "mini") .12 else .9
    val x = if (center) .5 else prefs.getDouble(prefix + "x", .5)
    val savedY = prefs.getDouble(prefix + "y", Double.NaN)
    val y = if (savedY.isFinite()) savedY else defaultY
    val w = if (key == "mini") 436 else prefs.getInt(prefix + "width", 780).coerceAtLeast(300)
    val h = if (key == "mini") 86 else prefs.getInt(prefix + "height", defaultLyricHeight(overlaySize, lyricDouble)).coerceAtLeast(88)
    val preferred = placement(screen.rect, w, h, x, y)
    return if (key == "lyrics" && !savedY.isFinite()) initialLyricsBounds(screen, preferred)
        else preferred
}

@Composable
internal fun Session.RestoreBounds(key: String, target: Window, center: Boolean) {
    DisposableEffect(target, center) {
        val prefix = "ui.$key."
        var initialized = false
        var screens = monitors()
        fun restore() {
            companionBounds(key, center, screens)?.let { target.bounds = it }
        }
        fun save() {
            if (screens.isEmpty() || target.width < 100 || target.height < 50) return
            val (id, area) = screens.best(target.bounds,target.graphicsConfiguration?.device?.iDstring)
            val dx = area.width - target.width
            val dy = area.height - target.height
            val fx = if (center || abs(target.centerX() - area.centerX) < 8) .5
                else ((target.x - area.x) / dx.coerceAtLeast(1).toDouble()).coerceIn(0.0,1.0)
            val fy = ((target.y - area.y) / dy.coerceAtLeast(1).toDouble()).coerceIn(0.0,1.0)
            prefs.put(prefix + "screen", id)
            if (!center) prefs.putDouble(prefix + "x", fx)
            prefs.putDouble(prefix + "y", fy)
            prefs.putInt(prefix + "width", target.width)
            prefs.putInt(prefix + "height", target.height)
            val next = placement(area, target.width, target.height, fx, fy)
            if (target.bounds != next) target.bounds = next
        }
        fun refreshScreens() {
            val current = monitors()
            if (screens != current) { screens = current; restore() }
        }
        val debounce = Timer(420) { save() }.apply { isRepeats = false }
        val observer = object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent) = debounce.restart()
            override fun componentResized(e: ComponentEvent) = debounce.restart()
            override fun componentShown(e: ComponentEvent) = refreshScreens()
        }
        val displayChange = PropertyChangeListener { refreshScreens() }
        val focusChange = object : WindowFocusListener {
            override fun windowGainedFocus(e: WindowEvent) = refreshScreens()
            override fun windowLostFocus(e: WindowEvent) {}
        }
        // Compose applies its initial WindowState after composition. Restore on the next AWT turn,
        // before registering the position writer, so default platform placement cannot overwrite it.
        val initialize = Timer(55) {
            restore()
            initialized = true
            target.addComponentListener(observer)
            target.addPropertyChangeListener("graphicsConfiguration", displayChange)
            target.addWindowFocusListener(focusChange)
        }.apply { isRepeats = false; start() }
        onDispose {
            initialize.stop()
            target.removeComponentListener(observer)
            target.removePropertyChangeListener("graphicsConfiguration", displayChange)
            target.removeWindowFocusListener(focusChange)
            debounce.stop()
            // A quick close can run before the deferred restore.
            if (initialized && target.isShowing) save()
        }
    }
}

private fun Window.centerX() = x + width / 2.0

/** Layered windows with WS_EX_TRANSPARENT send mouse events through to the window behind them. */
internal fun passThrough(window: Window, enabled: Boolean): Boolean {
    if (!com.sun.jna.Platform.isWindows()) return false
    return runCatching {
        val user = com.sun.jna.platform.win32.User32.INSTANCE
        val hwnd = com.sun.jna.platform.win32.WinDef.HWND(com.sun.jna.Native.getComponentPointer(window))
        val old = user.GetWindowLong(hwnd, -20)
        val flags = 0x20 or 0x08000000
        val next = if (enabled) old or flags or 0x80000 else old and flags.inv()
        if (old != next) user.SetWindowLong(hwnd, -20, next)
        user.GetWindowLong(hwnd, -20) and flags == next and flags
    }.getOrDefault(false)
}

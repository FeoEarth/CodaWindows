// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.EventQueue
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.HierarchyListener
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.beans.PropertyChangeListener
import java.awt.Toolkit
import java.awt.Window

private interface WindowManager : StdCallLibrary {
    fun DwmSetWindowAttribute(window: HWND, attribute: Int, value: IntByReference, bytes: Int): Int
}

private val dwm by lazy { Native.load("dwmapi", WindowManager::class.java) }

private const val HIGH_CONTRAST = "win.highContrast.on"

// Physical pixels relative to the AWT client area. The player has a separate
// central handle which must remain part of the Compose scene.
internal data class CaptionArea(val left: Int, val rightInset: Int, val height: Int, val handle: Int,
                               val x: Int, val y: Int, val endX: Int, val endY: Int)

internal fun interface CaptionHost {
    fun update(area: CaptionArea)
}

// Signed WM_NCHITTEST values from titlebar.cpp. Negative means pressed.
internal enum class CaptionButton(val hit: Int) {
    Minimize(8), Maximize(9), Close(20)
}

internal data class CaptionState(val button: CaptionButton? = null, val pressed: Boolean = false)

internal fun decodeCaptionState(data: String): CaptionState {
    val hit = data.toIntOrNull() ?: return CaptionState()
    val button = CaptionButton.entries.find { it.hit == kotlin.math.abs(hit) } ?: return CaptionState()
    return CaptionState(button, hit < 0)
}

/** Bind to one native peer. Falling back leaves the system caption and all
 * of its buttons intact on Linux, older installations and unsupported desktops. */
internal fun watchTitleBar(
    window: Window,
    onButton: (CaptionState) -> Unit,
    changed: (CaptionHost?) -> Unit,
): AutoCloseable {
    if (!Platform.isWindows()) return AutoCloseable {}
    val native = runCatching { Mailbox.native }.getOrNull() ?: return AutoCloseable {}
    var peer: Pointer? = null
    var watcher: WindowsEvent? = null
    var active = true
    fun detach() {
        val old = peer ?: return
        peer = null
        changed(null)
        runCatching { native.codaTitleWatch(old, null) }
        native.codaTitleBar(old, 0)
        watcher = null
    }
    fun refresh() {
        if (!active) return
        val handle = if (window.isDisplayable) runCatching { Native.getComponentPointer(window) }.getOrNull() else null
        if (peer == handle) return
        detach()
        if (handle == null || runCatching { native.codaTitleBar(handle, 1) }.getOrNull() != 1) return
        peer = handle
        val callback = WindowsEvent { type, data ->
            if (active && type.toString() == "caption") {
                val state = decodeCaptionState(data.toString())
                EventQueue.invokeLater { if (active && handle == peer) onButton(state) }
            }
            1
        }
        watcher = callback
        runCatching { native.codaTitleWatch(handle, callback) }
        changed(CaptionHost { r ->
            if (handle == peer) native.codaTitleArea(handle, r.left, r.rightInset, r.height, r.handle,
                r.x, r.y, r.endX, r.endY)
        })
        window.validate()
    }
    // Hierarchy changes can be dispatched under the AWT tree lock. Let the
    // peer finish creation before the native thread recalculates its frame.
    val lifecycle = HierarchyListener {
        if (it.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L) EventQueue.invokeLater(::refresh)
    }
    window.addHierarchyListener(lifecycle)
    EventQueue.invokeLater(::refresh)
    return AutoCloseable {
        active = false
        window.removeHierarchyListener(lifecycle)
        detach()
    }
}

/** The peer may be created after composition, or recreated on a monitor change. */
internal fun watchWindowChrome(window: Window, dark: Boolean, background: Int,
                              onAppearance: (contrast: Boolean, animations: Boolean) -> Unit): AutoCloseable {
    if (!Platform.isWindows()) return AutoCloseable {}
    val toolkit = Toolkit.getDefaultToolkit()
    var active = true
    fun refresh() = EventQueue.invokeLater {
        if (active && window.isShowing) {
            val contrast = toolkit.getDesktopProperty(HIGH_CONTRAST) == true
            onAppearance(contrast, clientAnimations())
            windowChrome(window, dark, background, contrast)
        }
    }
    val shown = object : ComponentAdapter() {
        override fun componentShown(event: ComponentEvent) = refresh()
    }
    // Re-read accessibility settings on return from Windows Settings without polling.
    val focus = object : WindowAdapter() {
        override fun windowGainedFocus(event: WindowEvent) = refresh()
    }
    window.addWindowFocusListener(focus)
    val changed = PropertyChangeListener { refresh() }
    window.addComponentListener(shown)
    window.addPropertyChangeListener("graphicsConfiguration", changed)
    toolkit.addPropertyChangeListener(HIGH_CONTRAST, changed)
    refresh()
    return AutoCloseable {
        active = false
        window.removeWindowFocusListener(focus)
        window.removeComponentListener(shown)
        window.removePropertyChangeListener("graphicsConfiguration", changed)
        toolkit.removePropertyChangeListener(HIGH_CONTRAST, changed)
    }
}

internal fun colorRef(argb: Int) =
    ((argb and 255) shl 16) or (argb and 0xff00) or (argb ushr 16 and 255)

/** Preserve native hit testing, Snap Layouts, system menu, and maximize/restore. */
private fun windowChrome(window: Window, dark: Boolean, background: Int, contrast: Boolean) {
    if (!Platform.isWindows() || !window.isDisplayable) return
    runCatching {
        val handle = HWND(Native.getComponentPointer(window))
        fun set(attribute: Int, value: Int) =
            dwm.DwmSetWindowAttribute(handle, attribute, IntByReference(value), Int.SIZE_BYTES)
        // DWMWA_USE_IMMERSIVE_DARK_MODE. Older Windows 10 builds used attribute 19.
        val immersive = if (dark && !contrast) 1 else 0
        if (set(20, immersive) < 0) set(19, immersive)
        // Windows 11 DWMWA_CAPTION_COLOR and DWMWA_TEXT_COLOR take COLORREF (BGR).
        set(35, if (contrast) -1 else colorRef(background))
        set(36, if (contrast) -1 else if (dark) 0xffffff else 0x211b1c)
    }
}

private interface WindowSettings : StdCallLibrary {
    fun SystemParametersInfoW(action: Int, parameter: Int, value: IntByReference, flags: Int): Int
    fun MessageBoxW(owner: HWND?, text: WString, title: WString, style: Int): Int
}

private val user32 by lazy { Native.load("user32", WindowSettings::class.java) }
private const val SPI_GETCLIENTAREAANIMATION = 0x1042

private fun clientAnimations(): Boolean = runCatching {
    val enabled = IntByReference()
    user32.SystemParametersInfoW(SPI_GETCLIENTAREAANIMATION, 0, enabled, 0) == 0 || enabled.value != 0
}.getOrDefault(true)

/** Only for a failed launch, where neither the Compose scene nor its renderer is reliable. */
internal fun startupFailure() {
    // Coda.exe itself shows a native error on nonzero child exit (packaging/launcher.cpp).
    if (!Platform.isWindows() || System.getenv("CODA_INVOKE") != null) return
    runCatching {
        user32.MessageBoxW(null,
            WString("Coda 未能启动，请检查运行时文件和 %LOCALAPPDATA%\\Coda\\logs\\coda.log。"),
            WString("Coda"), 0x10)
    }
}

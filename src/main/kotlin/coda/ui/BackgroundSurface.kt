// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import coda.Diagnostics
import org.jetbrains.skiko.SkiaLayer
import java.awt.Container
import java.awt.Frame
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.JFrame

internal fun JFrame.mainLayer(): SkiaLayer? {
    val panel = contentPane.components.singleOrNull() as? Container ?: return null
    if (panel.layout != null) return null
    return panel.components.filterIsInstance<SkiaLayer>().singleOrNull()
}

// Activating a companion window can focus the AWT frame instead of
// its Compose canvas. Leave any already focused child alone.
@Composable
internal fun JFrame.FocusMainLayer() {
    androidx.compose.runtime.DisposableEffect(this) {
        fun forward() { if (isFocusOwner) mainLayer()?.requestFocus() }
        val listener = object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) = forward()
        }
        addFocusListener(listener)
        forward()
        onDispose { removeFocusListener(listener) }
    }
}

// Skiko reports the tiny render target to Compose as a real window resize.
// Keep the last layout while parked. Switching to compact mode would evict
// the visible lazy rows, reset focus and rebuild both toolbars on restore.
// This retains just constraints, never a screenshot or another render layer.
@Composable
internal fun Modifier.retainSceneSize() = then(remember {
    var previous: Constraints? = null
    Modifier.layout { measurable, bounds ->
        // At high DPI a one-pixel AWT surface can span several device pixels.
        val tiny = bounds.maxWidth <= 8 && bounds.maxHeight <= 8
        if (!tiny) previous = bounds
        val child = measurable.measure(previous ?: bounds)
        layout(bounds.constrainWidth(child.width), bounds.constrainHeight(child.height)) { child.place(0, 0) }
    }
})

// Retain the scene, native peer and window bounds, but give
// the renderer a non-zero, tiny target while the main window is out of sight.
// Ignore other layouts (including nested components and the lyrics window).
@JvmOverloads
internal fun parkBackgroundSurface(window: JFrame, log: Diagnostics, onRestore: () -> Unit = {}): AutoCloseable? {
    if (!window.isDisplayable || window.isVisible && window.extendedState and Frame.ICONIFIED == 0) return null
    val layer = window.mainLayer() ?: return null
    val panel = layer.parent ?: return null
    if (!layer.isDisplayable || layer.x != 0 || layer.y != 0 || layer.size != panel.size ||
        layer.width <= 1 || layer.height <= 1) return null
    return BackgroundSurface(window, panel, layer, log, onRestore).also { it.park() }
}

// Called on the AWT event thread, including cancellation on restore or exit.
private class BackgroundSurface(
    private val window: JFrame,
    private val panel: Container,
    private val layer: SkiaLayer,
    private val log: Diagnostics,
    private val onRestore: () -> Unit,
) : WindowAdapter(), AutoCloseable {
    private var closed = false
    private val shown = object : ComponentAdapter() {
        override fun componentShown(event: ComponentEvent) {
            if (window.extendedState and Frame.ICONIFIED == 0) close()
        }
    }

    fun park() {
        window.addWindowListener(this)
        window.addComponentListener(shown)
        try {
            layer.setSize(1, 1)
            layer.doLayout()
            // Hidden peers skip scheduled paints. SOFTWARE_COMPAT also skips
            // the pre-show frame on resize, so explicitly record the tiny frame.
            if (layer.isShowing) layer.needRender() else layer.renderImmediately()
        } catch (error: RuntimeException) {
            log.event("desktop.surface.suspend.failed", error)
            close()
        }
    }

    override fun windowDeiconified(event: WindowEvent) = close()

    override fun close() {
        if (closed) return
        closed = true
        window.removeComponentListener(shown)
        window.removeWindowListener(this)
        // A display/scale change may already have resized the layer. Use the
        // current panel dimensions and never write back a stale window size.
        if (!layer.isDisplayable || layer.parent !== panel || layer.width != 1 || layer.height != 1) return
        try {
            // Deiconification precedes Compose's window-state callback. Allow
            // the current thumbnail to participate in the first full paint.
            if (window.isVisible && window.extendedState and Frame.ICONIFIED == 0) onRestore()
            layer.size = panel.size
            layer.doLayout()
            layer.needRender()
        } catch (error: RuntimeException) {
            log.event("desktop.surface.restore.failed", error)
            window.invalidate()
            window.validate()
            window.repaint()
        }
    }
}

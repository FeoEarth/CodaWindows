// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import coda.system.CaptionArea
import coda.system.CaptionHost
import coda.system.CaptionButton
import coda.system.CaptionState
import java.awt.Frame
import java.awt.event.WindowEvent
import java.awt.event.WindowStateListener
import kotlin.math.roundToInt

private val buttonWidth = 46.dp
internal val windowControlsInset = buttonWidth * CaptionButton.entries.size

internal class TitleBar(private val host: CaptionHost) {
    var gap by mutableStateOf(IntRect.Zero)
    var state by mutableStateOf(CaptionState())
    private var sent: CaptionArea? = null

    fun publish(area: CaptionArea) {
        if (area == sent) return
        host.update(area)
        sent = area
    }
}

internal fun Modifier.captionGap(bar: TitleBar?): Modifier = if (bar == null) this else
    onGloballyPositioned { bar.gap = it.boundsInWindow().roundToIntRect() }

internal fun captionArea(width: Int, density: Float, gap: IntRect, zoom: IntRect, player: Boolean, blocked: Boolean): CaptionArea {
    if (blocked) return CaptionArea(0, 0, 0, 0, 0, 0, 0, 0)
    fun px(dp: Int) = (dp * density).roundToInt()
    val left = if (player) 0 else gap.left
    val right = if (player) zoom.width * 3 else (width - gap.right).coerceAtLeast(0)
    val height = if (player) px(32) else gap.bottom
    return CaptionArea(left, right, height, if (player) px(128) else 0, zoom.left, zoom.top, zoom.right, zoom.bottom)
}

private val Frame.maximized get() = extendedState and Frame.MAXIMIZED_BOTH == Frame.MAXIMIZED_BOTH

// Pointer input is handled by the HWND. Keyboard and accessibility activation
// use the same frame and close policy even without a non-client mouse event.
private fun CaptionButton.activate(frame: Frame) {
    when (this) {
        CaptionButton.Close -> frame.dispatchEvent(WindowEvent(frame, WindowEvent.WINDOW_CLOSING))
        CaptionButton.Minimize -> frame.extendedState = frame.extendedState or Frame.ICONIFIED
        CaptionButton.Maximize -> frame.extendedState = if (frame.maximized) Frame.NORMAL else Frame.MAXIMIZED_BOTH
    }
}

// Outside the player transform so that the caption never moves with the artwork.
@Composable
internal fun Session.WindowButtons(bar: TitleBar, modifier: Modifier) {
    val frame = window as Frame
    var maximized by remember(frame) { mutableStateOf(frame.maximized) }
    DisposableEffect(frame) {
        val listener = WindowStateListener { maximized = frame.maximized }
        frame.addWindowStateListener(listener)
        onDispose { frame.removeWindowStateListener(listener) }
    }
    val info = LocalWindowInfo.current
    val density = LocalDensity.current.density
    val size = info.containerSize
    var zoom by remember(bar) { mutableStateOf(IntRect.Zero) }
    val area = captionArea(size.width, density, bar.gap, zoom, full, ModalGate.active || commands.menu.open)
    SideEffect { bar.publish(area) }
    val row = if (full) 32.dp else WindowChrome.topHeight((size.height / density).dp)
    val tint = if (full) Color.White else colors.onBackground
    Row(modifier.height(row)) {
        for (button in CaptionButton.entries) {
            val target = if (button == CaptionButton.Maximize) Modifier.onGloballyPositioned {
                zoom = it.boundsInWindow().roundToIntRect()
            } else Modifier
            val label = when (button) {
                CaptionButton.Minimize -> "最小化"
                CaptionButton.Maximize -> if (maximized) "还原" else "最大化"
                CaptionButton.Close -> "关闭"
            }
            val interactions = remember { MutableInteractionSource() }
            val focus by interactions.collectIsFocusedAsState()
            val keyPressed by interactions.collectIsPressedAsState()
            val hovered = bar.state.button == button
            val pressed = keyPressed || (hovered && bar.state.pressed)
            val close = button == CaptionButton.Close && (hovered || pressed)
            val background = when {
                close -> Color(0xFFC42B1C).copy(if (pressed) .88f else 1f)
                pressed -> tint.copy(.12f)
                hovered -> tint.copy(.075f)
                else -> Color.Transparent
            }
            val ink = when {
                close -> Color.White
                hovered || info.isWindowFocused -> tint
                else -> tint.copy(.48f)
            }
            Box(target.width(buttonWidth).fillMaxHeight().background(background).focusRing(focus, RectangleShape)
                .semantics { contentDescription = label }
                .clickable(interactions, indication = null, role = Role.Button) { button.activate(frame) }, Alignment.Center) {
                CaptionGlyph(button, ink, maximized)
            }
        }
    }
}

@Composable
private fun CaptionGlyph(button: CaptionButton, ink: Color, maximized: Boolean) {
    Canvas(Modifier.size(10.dp)) {
        // Snap thin horizontal and vertical strokes to device pixels at fractional scales.
        val stroke = 1.dp.roundToPx().coerceAtLeast(1).toFloat()
        val start = stroke / 2
        val end = size.width - start
        fun line(x: Float, y: Float, toX: Float, toY: Float) =
            drawLine(ink, Offset(x, y), Offset(toX, toY), stroke, StrokeCap.Square)
        when (button) {
            CaptionButton.Minimize -> {
                val y = ((size.height - stroke) / 2).roundToInt() + start
                line(start, y, end, y)
            }
            CaptionButton.Close -> {
                line(start, start, end, end)
                line(start, end, end, start)
            }
            CaptionButton.Maximize -> {
                val shift = if (maximized) 2.dp.roundToPx().toFloat() else 0f
                line(start, start + shift, end - shift, start + shift)
                line(start, start + shift, start, end)
                line(start, end, end - shift, end)
                line(end - shift, end, end - shift, start + shift)
                if (maximized) {
                    line(start + shift, start, end, start)
                    line(end, start, end, end - shift)
                }
            }
        }
    }
}

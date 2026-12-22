// SPDX-License-Identifier: AGPL-3.0-or-later
// Anchored controls from Coda v0.1.7 SidebarView, PlaybackDeviceButton and PlayerBar.
package coda.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.*

internal class PopoverPosition(private val edge: Int, private val above: Boolean) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                                   popupContentSize: IntSize): IntOffset {
        val width = popupContentSize.width
        val height = popupContentSize.height
        val top = anchorBounds.top - edge - height
        val bottom = anchorBounds.bottom + edge
        val x = if (above) anchorBounds.center.x - width / 2
            else if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left else anchorBounds.right - width
        val y = when {
            above && top >= edge -> top
            bottom + height <= windowSize.height - edge -> bottom
            top >= edge -> top
            // When neither side fits, overlap the anchor as little as possible.
            anchorBounds.top < windowSize.height - height - edge -> bottom
            anchorBounds.bottom > height + edge -> top
            above -> top
            else -> bottom
        }
        fun bounded(value: Int, available: Int) =
            if (available < 2 * edge) available.coerceAtLeast(0) / 2 else value.coerceIn(edge,available - edge)
        return IntOffset(bounded(x,windowSize.width - width),bounded(y,windowSize.height - height))
    }
}

// The panel samples the composed main window, outside all overlays.
@Composable
internal fun FloatingPanel(modifier: Modifier, radius: Dp, elevation: Dp, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(radius)
    val role = if (elevation >= 20.dp) GlassRole.Panel else GlassRole.Menu
    // The overlay's scrollable body must never be part of its optical layer.
    Surface(modifier.shadow(elevation, shape, clip = false, ambientColor = Color.Black.copy(.30f),
        spotColor = Color.Black.copy(.42f)), shape, Color.Transparent, contentColor = colors.onSurface) {
        Box(propagateMinConstraints = true) {
            GlassFace(Modifier.matchParentSize().graphicsLayer(), LocalPanelGlass.current, role, shape)
            content()
        }
    }
}

@Composable
internal fun Modifier.presentLayer(above: Boolean? = null): Modifier {
    val motion = detailMotion
    val progress = remember { Animatable(if (motion) 0f else 1f) }
    LaunchedEffect(progress, motion) {
        if (!motion) progress.snapTo(1f)
        else if (progress.value != 1f) progress.animateTo(1f, spring(dampingRatio = .86f, stiffness = 620f))
    }
    if (!motion) return this
    return graphicsLayer {
        val t = progress.value
        alpha = (t * 1.45f).coerceIn(0f,1f)
        transformOrigin = when (above) {
            true -> TransformOrigin(.5f,1f)
            false -> TransformOrigin(.5f,0f)
            null -> TransformOrigin.Center
        }
        scaleX = 1f - (1f - t) * if (above == null) .055f else .04f
        scaleY = scaleX
    }
}

@Composable
internal fun CodaPopover(width: Dp, dismiss: () -> Unit, above: Boolean = true, radius: Dp = 20.dp,
                         maxHeight: Dp = 420.dp, navigateRows: Boolean = true, content: @Composable () -> Unit) {
    val edge = with(LocalDensity.current) { 6.dp.roundToPx() }
    ModalGate.Enter(dismiss, backdrop = LocalGlassTier.current != GlassTier.Off)
    Popup(remember(edge, above) { PopoverPosition(edge, above) },dismiss,PopupProperties(focusable = true)) {
        val focus = LocalFocusManager.current
        FloatingPanel(Modifier.width(width).heightIn(max = maxHeight).presentLayer(above)
            .onPreviewKeyEvent(ModalGate::handle).onPreviewKeyEvent {
                if (!navigateRows || it.type != KeyEventType.KeyDown) false
                else when (it.key) {
                    Key.DirectionUp -> focus.moveFocus(FocusDirection.Previous)
                    Key.DirectionDown -> focus.moveFocus(FocusDirection.Next)
                    else -> false
                }
            }, radius, 10.dp, content)
    }
}

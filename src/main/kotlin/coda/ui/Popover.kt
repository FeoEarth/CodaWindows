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

internal class MenuPosition(
    private val offset: IntOffset,
    private val edge: Int,
    private val onPlacement: (Boolean) -> Unit = {},
) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection,
                                   popupContentSize: IntSize): IntOffset {
        val width = popupContentSize.width
        val height = popupContentSize.height
        val preferredX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.left + offset.x
            else anchorBounds.right - width - offset.x
        val fallbackX = if (layoutDirection == LayoutDirection.Ltr) anchorBounds.right - width - offset.x
            else anchorBounds.left + offset.x
        val belowY = anchorBounds.bottom + offset.y
        val aboveY = anchorBounds.top - height - offset.y
        val placedAbove = belowY + height > windowSize.height - edge && aboveY >= edge
        onPlacement(placedAbove)
        val x = when {
            preferredX in edge..(windowSize.width - width - edge) -> preferredX
            fallbackX in edge..(windowSize.width - width - edge) -> fallbackX
            else -> preferredX
        }
        val y = if (placedAbove) aboveY else belowY
        fun bounded(value: Int, available: Int) =
            if (available < 2 * edge) available.coerceAtLeast(0) / 2 else value.coerceIn(edge, available - edge)
        return IntOffset(bounded(x, windowSize.width - width), bounded(y, windowSize.height - height))
    }
}

// The panel samples its assigned backdrop source, outside its own contents.
@Composable
internal fun FloatingPanel(
    modifier: Modifier,
    radius: Dp,
    elevation: Dp,
    scene: GlassScene = LocalPanelGlass.current,
    role: GlassRole = if (elevation >= 20.dp) GlassRole.Panel else GlassRole.Menu,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(radius)
    val border = if (scene.tier == GlassTier.Off) BorderStroke(1.dp, colors.outlineVariant.copy(.65f)) else null
    // The overlay's scrollable body must never be part of its optical layer.
    Surface(modifier.shadow(elevation, shape, clip = false, ambientColor = Color.Black.copy(.28f),
        spotColor = Color.Black.copy(.38f)), shape, Color.Transparent, contentColor = colors.onSurface, border = border) {
        Box(propagateMinConstraints = true) {
            GlassFace(Modifier.matchParentSize().graphicsLayer(), scene, role, shape)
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
            }, radius, 10.dp, content = content)
    }
}

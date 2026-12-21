// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda 0.1.7 DesktopNowPlayingPresentation.swift.
package coda.ui

import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.*

internal data class PlayerPose(val scale: Float, val x: Float, val y: Float, val maskHeight: Float, val corner: Float)

/** Keep the player at the size of the window. Scale around its centre, then
 * mask to the capsule, so lyrics and both columns keep their final line breaks. */
internal data class PlayerOrigin(val frame: Rect, val corner: Float)

internal fun WindowChrome.playerPose(width: Float, height: Float, density: Float, progress: Float,
                                     origin: PlayerOrigin? = null, maskProgress: Float = progress): PlayerPose {
    val rest = 1f - progress.coerceIn(0f, 1f)
    val mask = 1f - maskProgress.coerceIn(0f, 1f)
    if (rest == 0f && mask == 0f) return PlayerPose(1f, 0f, 0f, height, 0f)
    // Only needed before the first placement or if the peer has just changed.
    val source = origin?.takeIf { it.frame.width > 0 && it.frame.height > 0 &&
        it.frame.right <= width + 1 && it.frame.bottom <= height + 1 } ?: run {
        val x = (width - bar.value * density) / 2 + if (stacked) 0f else (leading + gap).value * density
        val y = height - (bottom + if (stacked) tabHeight + gap else 0.dp).value * density
        PlayerOrigin(Rect(x, y - 52 * density, x + playerWidth.value * density, y), 26 * density)
    }
    val rect = source.frame
    val scale = (rect.width / width.coerceAtLeast(1f)).coerceIn(.05f, 1f)
    val strip = minOf(height, rect.height / scale)
    return PlayerPose(1f - (1f - scale) * rest, (rect.center.x - width / 2) * rest,
        (rect.center.y - height / 2) * rest, height - (height - strip) * mask,
        source.corner / scale * mask)
}

internal fun playerPull(translation: Float, height: Float): Float {
    val limit = height * .08f
    return if (translation >= 0f) translation else if (limit <= 0f) 0f
        else -limit * (1 - 1 / (1 - translation * .55f / limit))
}

// Ease the tangent into the straight edges. At the collapsed end retain the
// circular ends of the actual glass capsule. No mask is used at rest.
internal data class PlayerMask(val height: Float, val corner: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val top = (size.height - height) / 2
        val bottom = top + height
        val width = size.width
        val radius = minOf(width / 2, height / 2, corner).coerceAtLeast(0f)
        if (radius == 0f) return Outline.Rectangle(Rect(0f, top, width, bottom))
        val reach = minOf(width / 2, height / 2, radius * 1.45f)
        val inset = radius * .447715f
        return Outline.Generic(Path().apply {
            moveTo(reach, top)
            lineTo(width - reach, top)
            cubicTo(width - inset, top, width, top + inset, width, top + reach)
            lineTo(width, bottom - reach)
            cubicTo(width, bottom - inset, width - inset, bottom, width - reach, bottom)
            lineTo(reach, bottom)
            cubicTo(inset, bottom, 0f, bottom - inset, 0f, bottom - reach)
            lineTo(0f, top + reach)
            cubicTo(0f, top + inset, inset, top, reach, top)
            close()
        })
    }
}

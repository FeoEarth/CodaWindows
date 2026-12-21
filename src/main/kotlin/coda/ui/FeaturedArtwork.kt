// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

internal val featuredSize = DpSize(250.dp, 334.dp)
internal const val FEATURED_EDGE = 600

// Skia replays a layer's blur and mask on every playhead tick. Keep only the
// finished pixels in the visible card, leaving titles, hover and actions live.
@Composable
internal fun FeaturedCover(picture: ImageBitmap) {
    val edge = with(LocalDensity.current) { featuredSize.width.roundToPx().coerceIn(1, FEATURED_EDGE) }
    val artwork = remember(picture, edge) { renderFeaturedCover(picture, edge) }
    Image(artwork, null, Modifier.size(featuredSize), contentScale = ContentScale.FillBounds,
        filterQuality = FilterQuality.Low)
}

// Use the same square crop, mirrored extension and fade as FeaturedCard.swift.
// Bound the temporary surfaces and result by the decoded cover resolution.
internal fun renderFeaturedCover(picture: ImageBitmap, edge: Int): ImageBitmap {
    require(edge in 1..FEATURED_EDGE)
    val target = IntSize(edge, edge)
    val side = edge.toFloat()
    val square = Size(side, side)
    val original = Size(picture.width.toFloat(), picture.height.toFloat())
    val zoom = ContentScale.Crop.computeScaleFactor(original, square)
    val scaled = Size(original.width * zoom.scaleX, original.height * zoom.scaleY).toIntSize()
    val offset = Alignment.Center.align(scaled, target, LayoutDirection.Ltr)
    val density = Density(side / featuredSize.width.value)
    fun DrawScope.cover() = clipRect {
        drawImage(picture, dstOffset = offset, dstSize = scaled, filterQuality = FilterQuality.Medium)
    }
    val height = (featuredSize.height.value * density.density).roundToInt()
    return drawCachedBitmap(edge, height) { canvas, native ->
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, canvas, square) {
            translate(top = side * .66f) {
                scale(1.15f, -1.15f) {
                    val blur = 20.dp.toPx()
                    BlurEffect(blur, blur, TileMode.Clamp).skiaImageFilter.use { filter ->
                        org.jetbrains.skia.Paint().use { paint ->
                            paint.imageFilter = filter
                            native.saveLayer(0f, 0f, side, side, paint)
                            try { cover() } finally { native.restore() }
                        }
                    }
                }
            }
            canvas.saveLayer(Rect(Offset.Zero, square), Paint())
            try {
                cover()
                drawRect(Brush.verticalGradient(.78f to Color.Black, 1f to Color.Transparent), blendMode = BlendMode.DstIn)
            } finally { canvas.restore() }
        }
    }
}

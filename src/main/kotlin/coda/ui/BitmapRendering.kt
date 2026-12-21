// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.asSkiaBitmap
import org.jetbrains.skia.Canvas as SkiaCanvas

// The cache owns the finished pixels only. Close the offscreen drawing
// context immediately, including during a resize or a failed render.
internal fun drawCachedBitmap(
    width: Int, height: Int, hasAlpha: Boolean = true,
    draw: (Canvas, SkiaCanvas) -> Unit,
): ImageBitmap {
    val image = ImageBitmap(width, height, hasAlpha = hasAlpha)
    val pixels = image.asSkiaBitmap()
    try {
        SkiaCanvas(pixels).use { native ->
            native.clear(if (hasAlpha) 0 else 0xff000000.toInt())
            draw(native.asComposeCanvas(), native)
        }
        pixels.setImmutable()
        return image
    } catch (error: Throwable) {
        pixels.close()
        throw error
    }
}

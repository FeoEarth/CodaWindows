// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.toComposeImageBitmap
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FeaturedArtworkTest {
    @Test fun cachedDrawingClosesItsCanvasWithoutInvalidatingPublishedPixels() = withHeadlessGraphics {
        lateinit var context: org.jetbrains.skia.Canvas
        val image = drawCachedBitmap(9, 7) { canvas, native ->
            context = native
            assertTrue(canvas.skiaCanvas === native)
            native.clear(0xff996633.toInt())
        }
        assertTrue(context.isClosed)
        assertTrue(image.asSkiaBitmap().isImmutable)
        assertEquals(0xff996633.toInt(), image.asSkiaBitmap().getColor(8, 6))
        assertFailsWith<IllegalStateException> {
            drawCachedBitmap(1, 1) { _, native ->
                context = native
                error("draw failed")
            }
        }
        assertTrue(context.isClosed)
        assertEquals(0, drawCachedBitmap(2, 2) { _, _ -> }.asSkiaBitmap().getColor(0, 0))
    }

    private fun cover(width: Int, height: Int) = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        for (y in 0 until height) for (x in 0 until width) {
            val outside = x !in (width - height) / 2 until (width + height) / 2
            setRGB(x, y, when {
                outside -> 0x00ff00
                y < height / 2 -> 0xff0000
                else -> 0x0000ff
            })
        }
    }.toComposeImageBitmap()

    @Test fun wideImageIsCenterCroppedAndMirroredBelowTheSquare() = withHeadlessGraphics {
        val photo = cover(600, 300)
        for (width in listOf(250, 500, FEATURED_EDGE)) {
            val image = renderFeaturedCover(photo, width).asSkiaBitmap()
            assertTrue(image.isImmutable)
            assertEquals(width, image.width)
            assertEquals((width * 334 + 125) / 250, image.height)
            val x = width / 2
            assertEquals(0xffff0000.toInt(), image.getColor(10, width / 4))
            assertEquals(0xff0000ff.toInt(), image.getColor(width - 10, 3 * width / 4))
            val upper = image.getColor(x, width + 1)
            val lower = image.getColor(x, image.height - 4)
            assertTrue(upper and 255 > 180)
            assertTrue((lower ushr 16) and 255 > 180)
            assertEquals(255, lower ushr 24)
        }
    }

    @Test fun outputHasAFixedPixelBudgetAndDoesNotChangeWhenAnotherCoverIsDrawn() = withHeadlessGraphics {
        val photo = cover(300, 300)
        assertFailsWith<IllegalArgumentException> { renderFeaturedCover(photo, 0) }
        assertFailsWith<IllegalArgumentException> { renderFeaturedCover(photo, FEATURED_EDGE + 1) }
        val first = renderFeaturedCover(photo, 250).asSkiaBitmap()
        val original = first.getColor(125, 332)
        renderFeaturedCover(cover(700, 200), 500)
        assertEquals(original, first.getColor(125, 332))
    }
}

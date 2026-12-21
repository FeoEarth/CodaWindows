// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.Image
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ArtworkRasterTest {
    private fun cover(w: Int, h: Int) = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB).apply {
        for (y in 0 until h) for (x in 0 until w) {
            val r = 255 * x / w
            val b = 255 * y / h
            val g = if ((x < w / 2) == (y < h / 2)) 25 else 232
            setRGB(x, y, (r shl 16) or (g shl 8) or b)
        }
    }.toComposeImageBitmap()

    private fun Image.pixels() = Bitmap().use { bitmap ->
        check(bitmap.allocN32Pixels(width, height, false) && readPixels(bitmap))
        checkNotNull(bitmap.readPixels())
    }

    @Test fun softwareMatchesShaderDuringPlaybackResizeContrastAndCoverTransition() {
        val raster = assertNotNull(ArtworkRaster.create())
        ArtworkFlow(raster).use { cpu ->
            ArtworkFlow().use { reference ->
                val covers = listOf(cover(540, 300), cover(90, 210))
                val levels = floatArrayOf(.8f,.3f,.7f,.9f,1f,.9f)
                for (i in 0 until 18) {
                    for (flow in listOf(cpu, reference)) {
                        if (i == 0 || i == 8) flow.cover(covers[i / 8])
                        flow.dark = i < 5 || i > 10
                        flow.increasedContrast = i in 3..6
                        flow.motion.advance(.08f, if (i < 2) null else levels, .8f, .6f, true)
                    }
                    val (w, h) = if (i < 9) 128 to 72 else 71 to 122
                    val actual = cpu.draw(w, h, .08f).use {
                        assertEquals(ColorAlphaType.OPAQUE, it.imageInfo.colorInfo.alphaType)
                        it.pixels()
                    }
                    val expected = reference.draw(w, h, .08f).use { it.pixels() }
                    assertEquals(expected.size, actual.size)
                    var total = 0
                    var max = 0
                    for (index in actual.indices) {
                        val error = abs((actual[index].toInt() and 255) - (expected[index].toInt() and 255))
                        total += error
                        max = maxOf(max, error)
                    }
                    // CPU and SkSL round after bilinear interpolation at different stages.
                    assertTrue(max <= 2 && total < actual.size * .1, "frame $i max=$max sum=$total")
                }
            }
        }
    }

    @Test fun publishedFrameDoesNotChangeWhenWorkerReusesTheBuffer() {
        ArtworkFlow(assertNotNull(ArtworkRaster.create())).use { flow ->
            flow.cover(cover(45, 90))
            flow.draw(96, 72, .04f).use { first ->
                val snapshot = first.pixels()
                flow.dark = false
                flow.draw(96, 72, .04f).use { assertTrue(!it.pixels().contentEquals(snapshot)) }
                assertContentEquals(snapshot, first.pixels())
            }
        }
    }
}

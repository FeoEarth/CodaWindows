// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid.
package coda.playback

import androidx.compose.ui.graphics.toComposeImageBitmap
import coda.ui.ArtworkFlow
import java.awt.image.BufferedImage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface

class FluidMotionTest {
    @Test
    fun flowingAtDifferentRefreshRatesUsesTheSameRealTime() {
        for (rate in intArrayOf(60, 90, 120, 144)) {
            val motion = FluidMotion()
            repeat(rate * 2) { motion.advance(1f / rate, null, flowing = true) }
            assertEquals(2.94, motion.time, .00001)
            assertTrue(motion.atRest)
        }
    }

    @Test
    fun impulsesRiseThroughBothStagesAndPauseHoldsTheFlowClock() {
        val motion = FluidMotion()
        val input = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f)
        motion.advance(1f / 60f, input, .8f, .6f, flowing = true)
        assertTrue(motion.bands[3] in .02f..0.08f)
        assertTrue(motion.bands.indices.filter { it != 3 }.all { motion.bands[it] == 0f })
        assertTrue(motion.pulse in .12f..0.27f)
        val time = motion.time
        repeat(600) { motion.advance(1f / 120f, null, flowing = false) }
        assertEquals(time, motion.time, 0.0)
        assertTrue(motion.atRest)
    }

    @Test
    fun atlasInputBelowTheFloorOrInvalidDoesNotMoveAnyLens() {
        val motion = FluidMotion()
        repeat(120) { motion.advance(1f / 120f, floatArrayOf(Float.NaN, -1f, .12f), flowing = false) }
        assertTrue(motion.bands.all { it == 0f })
        motion.silence()
        assertTrue(motion.atRest)
    }

    @Test
    fun artworkShaderDrawsMotionAndTransitionsWithoutAWindow() {
        val art = BufferedImage(96, 64, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until art.height) for (x in 0 until art.width) {
            art.setRGB(x, y, ((x * 2) shl 16) or ((y * 3) shl 8) or 127)
        }
        ArtworkFlow().use { flow ->
            flow.cover(art.toComposeImageBitmap())
            fun frame() = flow.draw(128, 72, .04f).use { image ->
                image.encodeToData()!!.use { it.bytes }
            }
            val still = frame()
            assertTrue(still.size > 1000)
            // Exercise the display shader on a headless Skia canvas with the same viewport and uniforms.
            Surface.makeRasterN32Premul(128, 72).use { surface ->
                flow.shader(128, 72, 0f).use { shader ->
                    Paint().use { paint ->
                        paint.shader = shader
                        surface.canvas.drawRect(Rect.makeWH(128f, 72f), paint)
                    }
                }
                val direct = surface.makeImageSnapshot().use { it.encodeToData()!!.use { data -> data.bytes } }
                assertTrue(direct.contentEquals(still))
            }
            flow.dark = false
            val light = frame()
            assertTrue(!light.contentEquals(still))
            flow.increasedContrast = true
            assertTrue(!frame().contentEquals(light))
            flow.increasedContrast = false
            flow.dark = true
            assertTrue(frame().contentEquals(still))
            repeat(15) { flow.motion.advance(.04f, FloatArray(6) { 1f }, .4f, .7f, true) }
            assertTrue(!frame().contentEquals(still))
            flow.cover(BufferedImage(32, 64, BufferedImage.TYPE_INT_RGB).toComposeImageBitmap())
            assertTrue(!frame().contentEquals(frame()))
        }
    }
}

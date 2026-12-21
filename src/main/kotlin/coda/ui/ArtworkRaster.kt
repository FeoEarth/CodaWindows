// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import coda.playback.FluidMotion
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.Pixmap
import org.jetbrains.skia.impl.BufferUtil
import java.lang.ref.Reference
import java.nio.ByteBuffer

/** CPU-only frame renderer. Confined to the same sequential worker as ArtworkFlow. */
internal class ArtworkRaster private constructor() {
    private val state = FloatArray(15)

    private external fun renderPixels(
        output: ByteBuffer, width: Int, height: Int,
        image: ByteBuffer, w: Int, h: Int,
        old: ByteBuffer?, oldWidth: Int, oldHeight: Int,
        motion: FloatArray,
    ): Boolean

    // Only the owners made here and in ArtworkFlow can reach this method.
    // SkPixmap describes the layout. Its data belongs to the image or bitmap.
    private fun Pixmap?.view(w: Int, h: Int): ByteBuffer? = this?.use {
        if (w !in 1..480 || h !in 1..480 || it.info.colorType != ColorType.BGRA_8888 ||
            it.rowBytes != w * 4 || it.computeByteSize() != w * h * 4) return null
        val address = it.addr.takeIf { address -> address != 0L } ?: return null
        // Use Skiko's direct view without a JNA Pointer wrapper per texture
        // per frame. A JVM without direct buffer support uses the SkSL path.
        try { BufferUtil.getByteBufferFromPointer(address, w * h * 4) }
        catch (_: IllegalArgumentException) { null }
    }

    fun draw(width: Int, height: Int, image: Image, old: Image?, blend: Float, motion: FluidMotion,
             dark: Boolean, contrast: Boolean): Image? {
        if (width !in 1..480 || height !in 1..480) return null
        state[0] = motion.time.toFloat()
        state[1] = motion.energy
        state[2] = motion.pulse
        state[3] = motion.melodyPulse
        state[4] = motion.melody
        state[5] = motion.detail
        state[6] = blend
        state[7] = if (dark) 1f else 0f
        state[8] = if (contrast) 1f else 0f
        motion.bands.copyInto(state, destinationOffset = 9)
        return Bitmap().use { frame ->
            if (!frame.allocN32Pixels(width, height, true)) return null
            // Views belong to Skia and must never escape the synchronous call.
            // Keep both input owners reachable until native sampling has finished.
            try {
                val output = frame.peekPixels().view(width, height) ?: return null
                val front = image.peekPixels().view(image.width, image.height) ?: return null
                val prior = old?.let { it.peekPixels().view(it.width, it.height) }
                if (!renderPixels(output, width, height, front, image.width, image.height, prior,
                        old?.width ?: 0, old?.height ?: 0, state)) return null
            } finally {
                Reference.reachabilityFence(old)
                Reference.reachabilityFence(image)
            }
            // Immutable snapshots share the buffer with the frame. The next
            // frame gets separate storage while Compose still displays this one.
            Image.makeFromBitmap(frame.setImmutable())
        }
    }

    companion object {
        private val available = try {
            System.loadLibrary("coda-playback")
            true
        } catch (_: UnsatisfiedLinkError) { false }

        fun create() = if (available) ArtworkRaster() else null
    }
}

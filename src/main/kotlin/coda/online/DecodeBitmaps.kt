// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Codec
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode

internal val decodeBitmaps = DecodeBitmaps()

// Borrow only mutable codec scratch space. The final pixels are owned by
// Compose and can outlive a cell, a cache eviction or an account change.
internal class DecodeBitmaps(private val create: () -> Bitmap = ::Bitmap) {
    private class Slot(val width: Int, val height: Int, val bitmap: Bitmap)
    private val free = ArrayDeque<Slot>(2)
    private var generation = 0L
    @Volatile private var parked = false
    private var lastWidth = 0
    private var lastHeight = 0
    private var repeated = false

    fun park(value: Boolean) = synchronized(free) {
        if (parked == value) return@synchronized
        parked = value
        if (value) clear()
    }

    // Only warm a size that was used repeatedly in the foreground.
    // Keep at most one blank 256 KiB raster while the window is parked.
    fun prepare() {
        val width: Int
        val height: Int
        val epoch: Long
        synchronized(free) {
            if (!parked || !repeated || free.isNotEmpty()) return
            width = lastWidth
            height = lastHeight
            epoch = generation
        }
        val bitmap = create()
        var kept = false
        try {
            if (!bitmap.allocN32Pixels(width, height)) return
            bitmap.erase(0)
            synchronized(free) {
                if (parked && epoch == generation && free.isEmpty()) {
                    free.addLast(Slot(width, height, bitmap))
                    kept = true
                }
            }
        } finally { if (!kept) bitmap.close() }
    }

    private fun draw(output: Bitmap, source: Image, from: Rect, to: Rect) {
        Canvas(output).use { canvas ->
            canvas.clear(0)
            canvas.drawImageRect(source, from, to, SamplingMode.LINEAR, null, true)
        }
    }

    fun scale(codec: Codec, width: Int, height: Int, output: Bitmap, target: Rect) {
        val from = Rect.makeWH(width.toFloat(), height.toFloat())
        val area = width.toLong() * height
        if (area > (if (parked) 256L * 256 else 512L * 512)) {
            create().use { source ->
                check(source.allocN32Pixels(width, height))
                codec.readPixels(source)
                Image.makeFromBitmap(source.setImmutable()).use { draw(output, it, from, target) }
            }
            return
        }
        val epoch: Long
        val cached = synchronized(free) {
            epoch = generation
            val index = free.indexOfFirst { it.width == width && it.height == height }
            if (index >= 0) free.removeAt(index) else null
        }
        val source = cached?.bitmap ?: create()
        var retained = false
        try {
            if (cached == null) check(source.allocN32Pixels(width, height))
            codec.readPixels(source)
            // The raster image borrows these pixels only while the CPU canvas
            // draws. Close both views before another request can write them.
            checkNotNull(source.peekPixels()).use { input ->
                Image.makeFromPixmap(input).use { draw(output, it, from, target) }
            }
            if (!source.isImmutable) {
                source.erase(0)
                synchronized(free) {
                    if (epoch == generation && (!parked || area <= 256L * 256)) {
                        if (!parked && area <= 256L * 256) {
                            repeated = width == lastWidth && height == lastHeight
                            lastWidth = width
                            lastHeight = height
                        }
                        if (free.size == (if (parked) 1 else 2)) free.removeFirst().bitmap.close()
                        free.addLast(cached ?: Slot(width, height, source))
                        retained = true
                    }
                }
            }
        } finally {
            if (!retained) source.close()
        }
    }

    fun clear() = synchronized(free) {
        generation++
        while (free.isNotEmpty()) free.removeFirst().bitmap.close()
    }
}

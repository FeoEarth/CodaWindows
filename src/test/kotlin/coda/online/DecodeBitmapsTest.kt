// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import org.jetbrains.skia.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class DecodeBitmapsTest {
    @Test fun parkingPreparesOnlyOneProvenSmallRasterAndRejectsLargeScratch() {
        var created = 0
        val pool = DecodeBitmaps { created++; Bitmap() }
        val red = sample(120,0xffff0000.toInt())
        val large = sample(300,0xff0000ff.toInt())
        try {
            Bitmap().use { out ->
                assertTrue(out.allocN32Pixels(80,80))
                pool.park(true)
                pool.prepare()
                assertEquals(0, created)
                pool.park(false)
                repeat(2) { pool.draw(red,out) }
                assertEquals(1, created)
                pool.park(true)
                repeat(3) { pool.prepare() }
                assertEquals(2, created)
                repeat(2) { pool.draw(large,out) }
                assertEquals(4, created)
                pool.park(false)
                pool.draw(red,out)
                assertEquals(4, created)
                assertEquals(0xffff0000.toInt(),out.getColor(40,40))
            }
        } finally { pool.clear() }
    }

    @Test fun smallerJpegTiersPreferNativeScalesWithinTheExistingDecodeBudget() {
        assertEquals(4, jpegEighths(515, 192, 256))
        assertEquals(3, jpegEighths(515, 192, 192))
        assertEquals(8, jpegEighths(960, 800, 900))
        assertEquals(2, jpegEighths(960, 160, 256))
        for (edge in listOf(37, 255, 515, 640, 960, 1200, 4096, 8192)) {
            for (cap in listOf(0, 192, 256, 900)) {
                for (limit in 1..minOf(900, edge)) {
                    val eighths = jpegEighths(edge, limit, cap)
                    val original = jpegEighths(edge, minOf(edge, maxOf(limit, cap)), 0)
                    assertTrue(eighths in 1..original && (edge * eighths + 7) / 8 >= limit)
                }
            }
        }
    }

    private fun sample(size: Int, color: Int): ByteArray = Surface.makeRasterN32Premul(size, size).use { frame ->
        frame.canvas.clear(color)
        frame.makeImageSnapshot().use { source ->
            source.encodeToData(EncodedImageFormat.PNG)!!.use { it.bytes }
        }
    }

    private fun DecodeBitmaps.draw(bytes: ByteArray, target: Bitmap) {
        Data.makeFromBytes(bytes).use { data ->
            Codec.makeFromData(data).use { scale(it, it.width, it.height, target, Rect.makeWH(target.width.toFloat(), target.height.toFloat())) }
        }
    }

    @Test fun translucentEdgesMatchTheOriginalLinearCanvasAfterReuse() {
        val bytes = Surface.makeRasterN32Premul(173, 119).use { frame ->
            frame.canvas.clear(0)
            Paint().use { brush ->
                brush.color = 0x885c13ff.toInt()
                frame.canvas.drawCircle(40f, 55f, 36f, brush)
                brush.color = 0xffeb6712.toInt()
                frame.canvas.drawRect(Rect.makeXYWH(50f, 30f, 97f, 55f), brush)
            }
            frame.makeImageSnapshot().use { source ->
                source.encodeToData(EncodedImageFormat.PNG)!!.use { it.bytes }
            }
        }
        val pool = DecodeBitmaps()
        val source = Rect.makeWH(173f,119f)
        val target = Rect.makeWH(91f,62f)
        try {
            Bitmap().use { original ->
                assertTrue(original.allocN32Pixels(173,119))
                Data.makeFromBytes(bytes).use { data ->
                    Codec.makeFromData(data).use { it.readPixels(original) }
                }
                Bitmap().use { expected ->
                    assertTrue(expected.allocN32Pixels(91,62))
                    Image.makeFromBitmap(original.setImmutable()).use { image ->
                        Canvas(expected).use { canvas ->
                            canvas.clear(0)
                            canvas.drawImageRect(image,source,target,SamplingMode.LINEAR,null,true)
                        }
                    }
                    val reference = assertNotNull(expected.readPixels(expected.imageInfo,expected.rowBytes))
                    repeat(3) {
                        Bitmap().use { actual ->
                            assertTrue(actual.allocN32Pixels(91,62))
                            actual.erase(0xffffffff.toInt())
                            pool.draw(bytes,actual)
                            assertContentEquals(reference,actual.readPixels(actual.imageInfo,actual.rowBytes))
                        }
                    }
                }
            }
        } finally { pool.clear() }
    }

    @Test fun reuseIsBoundedAndNeverAltersDisplayedPixels() {
        var created = 0
        val pool = DecodeBitmaps { created++; Bitmap() }
        val red = sample(120, 0xffff0000.toInt())
        val blue = sample(120, 0xff0000ff.toInt())
        try {
            Bitmap().use { displayed ->
                assertTrue(displayed.allocN32Pixels(80,80))
                pool.draw(red,displayed)
                displayed.setImmutable()
                Bitmap().use { other ->
                    assertTrue(other.allocN32Pixels(80,80))
                    repeat(40) { pool.draw(blue,other) }
                    assertEquals(1,created)
                    assertEquals(0xff0000ff.toInt(), other.getColor(40,40))
                    assertEquals(0xffff0000.toInt(), displayed.getColor(40,40))
                    pool.clear()
                    pool.draw(red,other)
                    assertEquals(2,created)
                    val large = sample(513,0)
                    repeat(2) { pool.draw(large,other) }
                    assertEquals(4,created)
                    pool.draw(sample(140,0),other)
                    pool.draw(sample(160,0),other)
                    pool.draw(red,other)
                    assertEquals(7,created)
                }
            }
        } finally { pool.clear() }
    }

    @Test fun closingAnEpochDoesNotInvalidateAnInFlightDecodeOrRetainItsBuffer() {
        val borrowed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val created = AtomicInteger()
        val pool = DecodeBitmaps {
            created.incrementAndGet()
            borrowed.countDown()
            check(release.await(5,TimeUnit.SECONDS))
            Bitmap()
        }
        val red = sample(128,0xffff0000.toInt())
        fun draw() = Bitmap().use { out ->
            assertTrue(out.allocN32Pixels(96,96))
            pool.draw(red,out)
            assertEquals(0xffff0000.toInt(),out.getColor(60,60))
        }
        try {
            Executors.newSingleThreadExecutor().use { executor ->
                val job = executor.submit { draw() }
                assertTrue(borrowed.await(5,TimeUnit.SECONDS))
                pool.clear()
                release.countDown()
                job.get(5,TimeUnit.SECONDS)
                draw()
                assertEquals(2,created.get())
            }
        } finally { release.countDown(); pool.clear() }
    }
}

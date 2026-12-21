// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coda.core.Song
import coda.online.ArtworkSource
import kotlinx.coroutines.flow.MutableStateFlow
import java.awt.image.BufferedImage
import kotlinx.coroutines.*
import kotlin.test.*
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Surface

class ArtworkCacheTest {
    private val song = Song("p", "1", "A", accountId = "me", installation = "installed",
        cover = "https://example.org/cover.jpg")
    private val first = song.artworkKey(1, 192)
    private fun picture() = BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB).toComposeImageBitmap()

    @Test fun detailTiersRoundUpAndNeverReduceThePlayerOrPanoramicCropBudget() {
        assertEquals(320, detailArtworkTarget(1f, 144.dp))
        assertEquals(400, detailArtworkTarget(1.25f, 144.dp))
        assertEquals(512, detailArtworkTarget(1.5f, 144.dp))
        assertEquals(640, detailArtworkTarget(2f, 144.dp))
        assertEquals(900, detailArtworkTarget(3f, 224.dp))
        assertEquals(900, detailArtworkTarget(1f, Dp.Unspecified))
        assertEquals(400, artworkTarget(2f, 176.dp))
        assertEquals(640, artworkTarget(3f, 180.dp))
        assertEquals(900, artworkTarget(4f, 260.dp))
        for (n in 1..500) assertTrue(detailArtworkTarget(1f, n.dp) >= minOf(n * 2, 900))
        for (n in 1..500) assertTrue(artworkTarget(2f, n.dp) >= minOf(n * 2, 900))
    }

    @Test fun parkingRetainsOnlyTheCurrentThumbnailAndDropsStaleLoaders() = runBlocking {
        val cache = ArtworkCache()
        val current = cache.load(first) { picture() }
        val large = first.copy(target = 900)
        cache.load(large) { BufferedImage(400,400,BufferedImage.TYPE_INT_RGB).toComposeImageBitmap() }
        val stale = first.copy(account = "another")
        cache.load(stale) { picture() }
        val future = first.copy(cover = "different")
        cache.load(future) { cache.park(first); picture() }
        assertNull(cache[large])
        assertSame(current,cache.preview(large))
        assertNull(cache[stale])
        assertNull(cache[future])
        cache.park(first.copy(generation = 2))
        assertNull(cache.preview(first))
        cache.park(null)
    }

    @Test fun switchingLargeCoversDoesNotDiscardRowsOrReuseAnUnrelatedPreview() = runBlocking {
        val cache = ArtworkCache(maxPixels = 2L * 400 * 400 + 10 * 10)
        val small = first.copy(target = 80)
        val detail = first.copy(target = 400, cropLimit = 900)
        val thumb = cache.load(small) { picture() }
        assertNull(cache[detail])
        assertSame(thumb, cache.preview(detail))
        assertNull(cache.preview(detail.copy(generation = 2)))
        assertNull(cache.preview(detail.copy(account = "elsewhere")))
        val big = cache.load(detail) { BufferedImage(400,400,BufferedImage.TYPE_INT_RGB).toComposeImageBitmap() }
        assertSame(thumb, cache[small])
        assertSame(big, cache[detail])
        for (i in 1..6) cache.load(detail.copy(cover = "cover-$i")) {
            BufferedImage(400,400,BufferedImage.TYPE_INT_RGB).toComposeImageBitmap()
        }
        assertNull(cache[detail])
        assertSame(thumb, cache[small])
        assertNotNull(cache[detail.copy(cover = "cover-5")])
        assertNotNull(cache[detail.copy(cover = "cover-6")])
        cache.trim()
        assertSame(thumb, cache[small])
        assertNull(cache[detail.copy(cover = "cover-6")])
        cache.clear()
        assertNull(cache.preview(detail))
    }

    @Test fun shareOnlyDirectUrlsBoundToTheSameAccountGenerationAndResolution() {
        assertEquals(first, song.copy(id = "2").artworkKey(1, 192))
        assertNotEquals(first, song.artworkKey(2, 192))
        assertNotEquals(first, song.artworkKey(1, 900))
        for (other in listOf(song.copy(sourceId = "q"), song.copy(installation = "new"),
            song.copy(accountId = ""), song.copy(cover = null), song.copy(cover = song.cover + "?new"))) {
            assertNotEquals(first, other.artworkKey(1, 192))
        }
        for (unbound in listOf(song.copy(installation = ""), song.copy(cover = null), song.copy(sourceId = "local"))) {
            assertNotEquals(unbound.artworkKey(1,192), unbound.copy(id = "2").artworkKey(1,192))
        }
    }

    @Test fun oneDecodeForSimultaneousCellsAndCancellationDoesNotPoisonNextRead() = runBlocking {
        val cache = ArtworkCache()
        val leader = launch(start = CoroutineStart.UNDISPATCHED) { cache.load(first) { awaitCancellation() } }
        var decodes = 0
        val rows = List(12) { async(start = CoroutineStart.UNDISPATCHED) {
            cache.load(first) { decodes++; yield(); picture() }
        } }
        leader.cancelAndJoin()
        val results = rows.awaitAll()
        assertEquals(1, decodes)
        assertTrue(results.all { it === cache[first] && it != null })
    }

    @Test fun leastRecentlyUsedPicturesRespectThePixelBudget() = runBlocking {
        val cache = ArtworkCache(maxPixels = 200)
        val second = first.copy(cover = "second")
        val third = first.copy(cover = "third")
        cache.load(first) { picture() }
        cache.load(second) { picture() }
        assertNotNull(cache[first])
        cache.load(third) { picture() }
        assertNotNull(cache[first])
        assertNull(cache[second])
        assertNotNull(cache[third])
        cache.clear()
        assertNull(cache[first])
    }

    @Test fun thumbnailJoinsLargerDecodeAndCanRecoverWhenItsLeaderLeaves() = runBlocking {
        val cache = ArtworkCache()
        val card = first.copy(target = 900)
        val row = first.copy(target = 96, cropLimit = 192)
        val loading = async(start = CoroutineStart.UNDISPATCHED) { cache.load(card) { yield(); picture() } }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            cache.load(row) { error("duplicate thumbnail decode") }
        }
        assertSame(loading.await(), waiting.await())
        cache.clear()
        val leaving = launch(start = CoroutineStart.UNDISPATCHED) { cache.load(card) { awaitCancellation() } }
        val visible = async(start = CoroutineStart.UNDISPATCHED) { cache.load(row) { picture() } }
        leaving.cancelAndJoin()
        assertNotNull(visible.await())
        assertNull(cache[card])
    }

    @Test fun sizesShareOneResidentWithoutDowngradingOrChargingPixelsTwice() = runBlocking {
        val cache = ArtworkCache(maxPixels = 200)
        val card = first.copy(target = 900)
        val other = first.copy(cover = "other")
        val preview = cache.load(first) { picture() }
        assertNull(cache[card])
        cache.load(other) { picture() }
        val large = cache.load(card) { picture() }
        assertNotSame(preview, large)
        assertSame(large, cache.load(first) { error("redundant decode") })
        assertNotNull(cache[other])
        cache.clear()
        val late = launch(start = CoroutineStart.UNDISPATCHED) { cache.load(first) { yield(); picture() } }
        val current = cache.load(card) { picture() }
        late.join()
        assertSame(current, cache[first])
        assertSame(current, cache[card])
    }

    @Test fun sessionObservesGenerationOnceAndReleasesOldImages() = runBlocking {
        val source = object : ArtworkSource {
            override val artworkGeneration = MutableStateFlow(1L)
            override fun artworkFailure(error: Exception) = error("unexpected failure")
        }
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val cache = ArtworkCache(source = source, scope = scope)
            cache.load(first) { picture() }
            yield()
            assertEquals(1, source.artworkGeneration.subscriptionCount.value)
            source.artworkGeneration.value = 2L
            yield()
            assertEquals(2L, cache.generation)
            assertNull(cache[first])
        } finally { scope.coroutineContext.job.cancelAndJoin() }
        assertEquals(0, source.artworkGeneration.subscriptionCount.value)
    }

    @Test fun rowSizingPreservesCardAndNonSquareResolution() {
        assertEquals(96, artworkTarget(1f, 48.dp))
        assertEquals(120, artworkTarget(1.25f, 48.dp))
        assertEquals(144, artworkTarget(1.5f, 48.dp))
        assertEquals(192, artworkTarget(2f, 48.dp))
        assertEquals(256, artworkTarget(3f, 48.dp))
        assertEquals(192, artworkTarget(1f, Dp.Unspecified))
        assertEquals(256, artworkTarget(1.5f, Dp.Unspecified))
        for (height in listOf(720, 200)) Surface.makeRasterN32Premul(720, height).use { surface ->
            surface.makeImageSnapshot().use { image ->
                for (format in listOf(EncodedImageFormat.JPEG, EncodedImageFormat.PNG, EncodedImageFormat.WEBP)) {
                    val bytes = image.encodeToData(format, 95)!!.use { it.bytes }
                    val thumb = assertNotNull(decode(bytes, 96, 192))
                    assertEquals(if (height == 720) 96 else 192, thumb.width)
                }
            }
        }
    }

    @Test fun pendingReadsAreSharedOnlyForTheSameSongAndGenerationAndAreNeverCached() = runBlocking {
        val cache = ArtworkCache()
        var reads = 0
        suspend fun fetch(): ByteArray { reads++; yield(); return byteArrayOf(1) }
        val requests = listOf(1L to song, 1L to song, 2L to song, 1L to song.copy(id = "2"))
        val results = requests.map { (generation, item) ->
            async(start = CoroutineStart.UNDISPATCHED) { cache.read(generation, item, ::fetch) }
        }.awaitAll()
        assertSame(results.first(), results[1])
        assertEquals(3, reads)
        cache.read(1, song, ::fetch)
        assertEquals(4, reads)
    }

    @Test fun cancelledReadCanBeRetriedAndLateImagesCannotRepopulateClearedCache() = runBlocking {
        val cache = ArtworkCache()
        val leader = launch(start = CoroutineStart.UNDISPATCHED) { cache.read(1, song) { awaitCancellation() } }
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { cache.read(1, song) { byteArrayOf(1) } }
        leader.cancelAndJoin()
        assertContentEquals(byteArrayOf(1), waiter.await())
        val stale = launch(start = CoroutineStart.UNDISPATCHED) { cache.load(first) { yield(); picture() } }
        cache.clear()
        val fresh = cache.load(first) { picture() }
        stale.join()
        assertSame(fresh, cache[first])
    }

    @Test fun thumbnailsFitTheExactBudgetWithoutUpscalingOrLosingWebpAlpha() {
        Surface.makeRasterN32Premul(1201, 601).use { surface ->
            surface.canvas.clear(0x802266cc.toInt())
            surface.makeImageSnapshot().use { image ->
                for (format in listOf(EncodedImageFormat.JPEG, EncodedImageFormat.PNG, EncodedImageFormat.WEBP)) {
                    val bytes = image.encodeToData(format, 95)!!.use { it.bytes }
                    val thumb = assertNotNull(decode(bytes, 900))
                    assertEquals(900, thumb.width)
                    assertEquals(450, thumb.height)
                    if (format == EncodedImageFormat.WEBP) {
                        val pixel = IntArray(1)
                        thumb.readPixels(pixel, width = 1, height = 1)
                        assertEquals(128, pixel[0] ushr 24)
                    }
                    assertEquals(1201, assertNotNull(decode(bytes, 1500)).width)
                }
            }
        }
    }

    @Test fun trimKeepsRecentCoversAndLeavesDisplayedPicturesUsable() = runBlocking {
        val cache = ArtworkCache(maxPixels = 400)
        val keys = List(4) { first.copy(cover = "art$it") }
        val displayed = keys.map { cache.load(it) { picture() } }
        assertSame(displayed.first(), cache[keys.first()])
        cache.trim()
        assertNotNull(cache[keys.first()])
        for (key in keys.drop(1)) assertNull(cache[key])
        assertTrue(displayed.all { it?.width == 10 })
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid PlatformMarkImage.kt.
package coda.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import coda.core.MarkAsset
import coda.lyrics.FastLruCache
import coda.online.artworkBitmap
import kotlinx.coroutines.*
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal class PlatformMarkImage(val bitmap: ImageBitmap, val tintable: Boolean)

internal object PlatformMarkImages {
    private const val MAX_BYTES = 1_048_576
    private val formats = setOf(EncodedImageFormat.PNG,EncodedImageFormat.JPEG,EncodedImageFormat.WEBP)
    private class Entry(val image: PlatformMarkImage?)
    private val cache = FastLruCache<MarkAsset,Entry>(32)
    // Repeated rows share one read, including when both files are invalid.
    private val reader = Dispatchers.IO.limitedParallelism(1)

    @Composable
    fun rememberImage(asset: MarkAsset): PlatformMarkImage? = key(asset) {
        val hit = remember(asset) { cache[asset] }
        if (hit != null) hit.image else produceState<PlatformMarkImage?>(null,asset) {
            value = withContext(reader) { load(asset) }
        }.value
    }

    internal fun load(asset: MarkAsset) = cache.getOrPut(asset) { Entry(decode(asset)) }.image

    // The gateway only supplies validated relative paths from approved
    // packages. Never pass plugin strings to a network or general URI loader.
    internal fun decode(asset: MarkAsset) = asset.files.firstNotNullOfOrNull { file ->
        try {
            if (file.canonicalFile != file || !Files.isRegularFile(file.toPath(),NOFOLLOW_LINKS) ||
                file.length() !in 1L..MAX_BYTES.toLong()) return@firstNotNullOfOrNull null
            val bytes = Files.newInputStream(file.toPath(),NOFOLLOW_LINKS).use { it.readNBytes(MAX_BYTES + 1) }
            if (bytes.size !in 1..MAX_BYTES) return@firstNotNullOfOrNull null
            val pixels = artworkBitmap(bytes,128,2048 * 2048,maxEdge = 2048,formats = formats)
            var retained = false
            try {
                val bitmap = pixels.asComposeImageBitmap()
                val colors = IntArray(bitmap.width * bitmap.height)
                bitmap.readPixels(colors)
                val first = colors.firstOrNull { it ushr 24 >= 32 } ?: return@firstNotNullOfOrNull null
                if (colors.all { it == first }) return@firstNotNullOfOrNull null
                val mask = colors.any { it ushr 24 < 32 } &&
                    colors.all { it ushr 24 < 32 || (it and 0xffffff) == (first and 0xffffff) }
                retained = true
                PlatformMarkImage(bitmap,mask)
            } finally { if (!retained) pixels.close() }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }
}

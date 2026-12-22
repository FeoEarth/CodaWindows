// SPDX-License-Identifier: AGPL-3.0-or-later
@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package coda.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.*
import coda.core.Song
import coda.online.ArtworkSource
import coda.online.artworkBitmap
import coda.plugins.PluginFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlin.math.ceil
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

private val permits = Semaphore(4)

// Tracks on an album often share the exact same URL. Don't merge unbound
// records: their cover may still have to be resolved from the track itself.
internal data class ArtworkKey(
    val generation: Long, val installation: String, val provider: String, val account: String,
    val owner: String?, val cover: String?, val target: Int, val cropLimit: Int = 0,
)

internal fun Song.artworkKey(generation: Long, target: Int, cropLimit: Int = 0): ArtworkKey {
    val direct = installation.isNotBlank() && !cover.isNullOrBlank() && sourceId != "local"
    return ArtworkKey(generation, installation, sourceId, accountId, if (direct) null else key, cover, target, cropLimit)
}

// Owned by a Session, on the Compose UI thread. A few large images should not
// displace the whole thumbnail collection or keep an old account's images alive.
internal class ArtworkCache(
    private val maxPixels: Long = 3L * 1024 * 1024,
    source: ArtworkSource? = null, scope: CoroutineScope? = null,
) {
    private class Resident(val target: Int, val picture: ImageBitmap, var access: Long)
    private val thumbnails = LinkedHashMap<ArtworkKey, Resident>(80, .75f, true)
    private val details = LinkedHashMap<ArtworkKey, Resident>(8, .75f, true)
    private val loaders = mutableMapOf<ArtworkKey, MutableMap<ArtworkKey, Mutex>>()
    private val reads = mutableMapOf<Pair<Long, Song>, CompletableDeferred<ByteArray?>>()
    private var pixels = 0L
    private var smallPixels = 0L
    private var access = 0L
    private val ImageBitmap.area get() = width.toLong() * height

    var generation by mutableLongStateOf(source?.artworkGeneration?.value ?: 0L)
        private set

    init {
        // One collector per session, including while no cells are mounted.
        if (source != null) requireNotNull(scope).launch {
            source.artworkGeneration.collect { next ->
                if (generation != next) {
                    clear()
                    generation = next
                }
            }
        }
    }

    // The two tiers share one budget. Prefer an adequate thumbnail so a
    // recycled row need not pin a 900 px player image. A larger decode can
    // still serve a first-time thumbnail without additional I/O.
    private val ArtworkKey.identity get() = copy(target = 0, cropLimit = 0)
    private fun ArtworkKey.requiredSize(image: ImageBitmap) =
        if (image.width == image.height) target else maxOf(target, cropLimit)

    operator fun get(key: ArtworkKey): ImageBitmap? {
        val id = key.identity
        fun sufficient(entry: Resident?) = entry != null && entry.target >= key.requiredSize(entry.picture)
        val result = thumbnails[id]?.takeIf(::sufficient) ?: details[id]?.takeIf(::sufficient) ?: return null
        result.access = ++access
        return result.picture
    }

    // While a detail view crosses a size threshold, keep its current cover
    // visible. The caller still requests a full decode for the new bounds.
    fun preview(key: ArtworkKey): ImageBitmap? {
        val id = key.identity
        return (details[id] ?: thumbnails[id])?.picture
    }

    // Different display sizes can share a pending file read, but never retain its
    // bytes after delivery. Offline availability and resolution depend on the song.
    suspend fun read(generation: Long, song: Song, fetch: suspend () -> ByteArray?): ByteArray? {
        val key = generation to song
        while (true) {
            val pending = reads[key] ?: break
            try {
                return pending.await()
            } catch (cancel: CancellationException) {
                currentCoroutineContext().ensureActive() // Only the leading cell disappeared.
            }
        }
        val result = CompletableDeferred<ByteArray?>()
        reads[key] = result
        try {
            return fetch().also { result.complete(it) }
        } catch (error: Throwable) {
            reads.remove(key, result)
            result.completeExceptionally(error)
            throw error
        } finally {
            reads.remove(key, result)
        }
    }

    suspend fun load(key: ArtworkKey, decode: suspend () -> ImageBitmap?): ImageBitmap? {
        get(key)?.let { return it }
        // Join a larger in-flight decode before acquiring a global permit.
        // A larger request arriving second can still share the pending read.
        val identity = key.identity
        val variants = loaders.getOrPut(identity) { mutableMapOf() }
        val leader = variants.keys.firstOrNull {
            it.target >= key.target && maxOf(it.target, it.cropLimit) >= maxOf(key.target, key.cropLimit)
        } ?: key
        val lock = variants.getOrPut(leader) { Mutex() }
        try {
            return lock.withLock {
                get(key) ?: decode()?.also {
                    currentCoroutineContext().ensureActive()
                    if (loaders[identity] === variants) put(key, it)
                }
            }
        } finally {
            if (!lock.isLocked) variants.remove(leader, lock)
            if (variants.isEmpty() && loaders[identity] === variants) loaders.remove(identity)
        }
    }

    private fun put(key: ArtworkKey, picture: ImageBitmap) {
        if (picture.area > maxPixels) return
        val identity = key.identity
        val size = key.requiredSize(picture)
        val small = maxOf(picture.width, picture.height) <= 256
        val tier = if (small) thumbnails else details
        if ((tier[identity]?.target ?: 0) >= size) return
        val delta = picture.area - (tier.put(identity, Resident(size, picture, ++access))?.picture?.area ?: 0L)
        pixels += delta
        if (small) smallPixels += delta
        evict(maxPixels)
    }

    // Visible cells own their own image references. Remove only the cache's
    // references, never close a bitmap that the render thread may still use.
    fun trim() = evict(maxPixels / 4)

    // Retain only the current account's small cover for the first frame.
    // Detach all in-flight insertions and never keep an entire player image.
    fun park(current: ArtworkKey?) {
        val key = current?.identity
        val saved = key?.let(thumbnails::get)
        clear()
        if (saved != null) {
            thumbnails[key] = saved
            pixels = saved.picture.area
            smallPixels = pixels
        }
    }

    private fun evict(budget: Long) {
        while (thumbnails.size + details.size > 100 || pixels > budget) {
            val thumbnail = thumbnails.entries.firstOrNull()
            val detail = details.entries.firstOrNull()
            // Allow either tier to borrow unused capacity. Keep a third for
            // recent rows when rapidly changing large covers.
            if (detail != null && (thumbnail == null || smallPixels <= budget / 3 ||
                    detail.value.access < thumbnail.value.access)) {
                pixels -= details.remove(detail.key)!!.picture.area
            } else {
                val area = thumbnails.remove(checkNotNull(thumbnail).key)!!.picture.area
                pixels -= area
                smallPixels -= area
            }
        }
    }

    fun clear() {
        reads.clear()
        loaders.clear()
        thumbnails.clear()
        details.clear()
        pixels = 0
        smallPixels = 0
    }
}

internal fun decode(bytes: ByteArray, target: Int, cropLimit: Int = 0): ImageBitmap? {
    if (target <= 0 || bytes.size !in 1..12_582_912) return null
    val webp = bytes.size >= 12 && bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP"
    val jpeg = bytes.size >= 2 && bytes[0] == (-1).toByte() && bytes[1] == 0xd8.toByte()
    if (webp || jpeg) {
        if (webp && bytes.size > 8_388_608) return null
        return artworkBitmap(bytes, target, if (webp) 16_000_000 else 25_000_000, cropLimit).asComposeImageBitmap()
    }
    return MemoryCacheImageInputStream(bytes.inputStream()).use { stream ->
        val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return null
        try {
            reader.input = stream
            val w = reader.getWidth(0)
            val h = reader.getHeight(0)
            if (w !in 1..8192 || h !in 1..8192 || w * h > 25_000_000) return null
            val limit = if (w == h) target else maxOf(target, cropLimit)
            val step = (maxOf(w, h) / limit).coerceAtLeast(1)
            val params = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
            val sampled = reader.read(0, params)
            val edge = maxOf(w, h)
            if (maxOf(sampled.width, sampled.height) <= limit) return sampled.toComposeImageBitmap()
            val scaled = BufferedImage(maxOf(1, w * limit / edge), maxOf(1, h * limit / edge),
                BufferedImage.TYPE_INT_ARGB)
            val graphics = scaled.createGraphics()
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                graphics.drawImage(sampled, 0, 0, scaled.width, scaled.height, null)
            } finally {
                graphics.dispose()
            }
            scaled.toComposeImageBitmap()
        } finally {
            reader.dispose()
        }
    }
}

// The title bar asks for 192 px and the largest in-app logo is 64 dp.
// Each consumer owns its painter state, but all share the immutable pixels.
private val appIcon by lazy {
    val bytes = checkNotNull(ArtworkCache::class.java.getResourceAsStream("/icon.png")).use { it.readBytes() }
    artworkBitmap(bytes, 256, 512 * 512).asComposeImageBitmap()
}

@Composable
internal fun appIconPainter() = remember { BitmapPainter(appIcon, filterQuality = FilterQuality.Medium) }

internal data class ArtworkImage(val picture: ImageBitmap?, val loading: Boolean, val failure: String?)

private val noArtwork = ArtworkImage(null, false, null)
private val loadingArtwork = ArtworkImage(null, true, null)

// A single state supplies both the cover and its reflection. A turn or change
// of selection does not discard the previous decode and start it again.
@Composable
internal fun Session.rememberArtwork(song: Song?, target: Int, cropLimit: Int = 0, miniPlayer: Boolean = false): ArtworkImage {
    if (song == null || song.sourceId == "local" && song.cover == null) return noArtwork
    if (releaseHiddenUi && !miniPlayer) return noArtwork
    val generation = art.generation
    val id = remember(song, generation, target, cropLimit) { song.artworkKey(generation, target, cropLimit) }
    // A hit does not need a producer coroutine. Remember the picture for the
    // lifetime of this cell even if other scrolling rows evict it from the LRU.
    val resident = remember(id) { art[id]?.let { ArtworkImage(it, false, null) } }
    if (resident != null) return resident
    return key(id) {
        val result = produceState(loadingArtwork) {
            try {
                val picture = art.load(id) {
                    val image = permits.withPermit {
                        art[id]?.let { return@withPermit it }
                        val bytes = art.read(generation, song) {
                            withContext(Dispatchers.IO) { app.cover(song) }
                        } ?: return@withPermit null
                        withContext(Dispatchers.IO) {
                            ensureActive()
                            try { requireNotNull(decode(bytes, target, cropLimit)) }
                            catch (error: Exception) { app.artworkFailure(error); throw error }
                        }
                    }
                    image.takeIf { generation == app.artworkGeneration.value }
                }
                value = if (picture == null) noArtwork else ArtworkImage(picture, false, null)
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) {
                val message = if ((error as? PluginFailure)?.code == "permission-denied") "封面加载被网络权限阻止" else "封面加载失败"
                value = ArtworkImage(null, false, message)
            }
        }.value
        if (result.loading && (cropLimit > 0 || target > 256))
            art.preview(id)?.let { ArtworkImage(it, true, null) } ?: result else result
    }
}

// Two source pixels per displayed pixel for small square rows. Never use
// the thumbnail ceiling to undersample a larger high-DPI playlist tile.
internal fun artworkTarget(density: Float, thumbnail: Dp): Int {
    val limit = if (density >= 1.5f) 256 else 192
    if (!thumbnail.isSpecified || thumbnail.value <= 0) return limit
    val pixels = thumbnail.value * density
    return if (pixels > limit) artworkTier(pixels) else ceil(pixels * 2).toInt().coerceIn(1, limit)
}

// Round UP to avoid repeated decodes during a resize. Detail pages get at
// least two source pixels per screen pixel, up to the full player budget.
internal fun detailArtworkTarget(density: Float, side: Dp): Int {
    if (!side.isSpecified || side.value <= 0) return 900
    return artworkTier(side.value * density * 2)
}

private fun artworkTier(needed: Float) = when {
    needed <= 256 -> 256
    needed <= 320 -> 320
    needed <= 400 -> 400
    needed <= 512 -> 512
    needed <= 640 -> 640
    needed <= 800 -> 800
    else -> 900
}

@Composable
internal fun Session.Cover(
    song: Song?, modifier: Modifier, large: Boolean = false, thumbnail: Dp = Dp.Unspecified,
    miniPlayer: Boolean = false,
) {
    val density = LocalDensity.current.density
    val target = if (large) detailArtworkTarget(density, thumbnail) else artworkTarget(density, thumbnail)
    // Non-square originals are cropped by the renderer. Retain the original
    // long-edge budget so panoramas never lose resolution on their short axis.
    val cropLimit = when {
        !thumbnail.isSpecified -> 0
        large -> 900
        else -> artworkTarget(density, Dp.Unspecified)
    }
    CoverContent(song, modifier, rememberArtwork(song, target, cropLimit, miniPlayer), large)
}

// Software Skia replays the whole display list for every change to the lyrics.
// Keep a single display-sized crop for the main cover, including the original
// mipmap filtering. Other cards and accelerated renderers take the direct path.
@Composable
private fun CachedPlayerCover(picture: ImageBitmap, modifier: Modifier) {
    val crop = remember(picture) {
        Modifier.drawWithCache {
            val bounds = size
            val target = bounds.toIntSize()
            if (target.width <= 0 || target.height <= 0) return@drawWithCache onDrawBehind {}
            val original = Size(picture.width.toFloat(), picture.height.toFloat())
            val scale = ContentScale.Crop.computeScaleFactor(original, bounds)
            val box = Size(original.width * scale.scaleX, original.height * scale.scaleY).toIntSize()
            val offset = Alignment.Center.align(box, target, layoutDirection)
            if (target.width > 900 || target.height > 900) return@drawWithCache onDrawBehind {
                drawImage(picture, dstOffset = offset, dstSize = box, filterQuality = FilterQuality.Medium)
            }
            val buffer = drawCachedBitmap(target.width, target.height) { canvas, _ ->
                CanvasDrawScope().draw(this, layoutDirection, canvas, bounds) {
                    drawImage(picture, dstOffset = offset, dstSize = box, filterQuality = FilterQuality.Medium)
                }
            }
            onDrawBehind { drawImage(buffer) }
        }
    }
    Spacer(modifier.then(crop))
}

@Composable
internal fun CoverContent(song: Song?, modifier: Modifier, artwork: ArtworkImage, large: Boolean, playerCover: Boolean = false) {
    val (picture, loading, failure) = artwork
    Box(modifier.clip(if (large) round else small).background(colors.surfaceVariant), Alignment.Center) {
        if (picture != null) {
            val fade = if (playerCover) {
                val motion = detailMotion
                val opacity = remember(picture) { Animatable(if (motion) 0f else 1f) }
                LaunchedEffect(opacity, motion) {
                    if (!motion) opacity.snapTo(1f)
                    else if (opacity.value != 1f) opacity.animateTo(1f, tween(250, easing = FastOutLinearInEasing))
                }
                if (motion) Modifier.graphicsLayer { alpha = opacity.value } else Modifier
            } else Modifier
            val area = Modifier.fillMaxSize().then(fade)
            if (playerCover && !LocalAccelerated.current) CachedPlayerCover(picture, area)
            else Image(picture, null, area, contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium)
        } else {
            val shade = colors.onSurfaceVariant
            val gradient = remember(shade) { Brush.linearGradient(listOf(shade.copy(.025f), shade.copy(.16f))) }
            Box(Modifier.fillMaxSize().background(gradient), Alignment.Center) {
                if (large) Canvas(Modifier.fillMaxSize(.74f)) {
                    val radius = size.minDimension / 2
                    repeat(8) { n ->
                        drawCircle(shade.copy(.13f), radius * (1f - .05f * n), style = Stroke(1.dp.toPx()))
                    }
                }
                val glyph = when (song?.kind) {
                    "PLAYLIST", "SHELF" -> R.LibraryMusic
                    "ALBUM" -> R.Album
                    "ARTIST", "COMMENT_AUTHOR", "ACCOUNT_AVATAR" -> R.Person
                    else -> R.MusicNote
                }
                when {
                    loading -> CircularProgressIndicator(Modifier.sizeIn(maxWidth = 22.dp,maxHeight = 22.dp)
                        .fillMaxSize(.55f), color = shade.copy(.6f), strokeWidth = 2.dp)
                    failure != null -> TooltipArea(tooltip = {
                        Surface(shape = small, color = colors.inverseSurface) {
                            Line(failure, Modifier.padding(8.dp), 12, colors.inverseOnSurface)
                        }
                    }) { Icon(R.ErrorOutline, failure, Modifier.fillMaxSize(if (large) .16f else .4f), shade.copy(.72f)) }
                    else -> Icon(glyph, "暂无封面", Modifier.fillMaxSize(if (large) .28f else .52f), shade.copy(.6f))
                }
            }
        }
    }
}

internal fun Session.clearThumbnails() { art.clear() }

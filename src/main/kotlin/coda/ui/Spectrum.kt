// SPDX-License-Identifier: AGPL-3.0-or-later
// Artwork flow from Wow-CaiCai/Coda 1e8deb6. Motion and spectrum from FeoEarth/CodaAndroid.
package coda.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.draw.scale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import coda.core.Playback
import coda.core.Song
import coda.playback.*
import java.awt.Frame
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.jetbrains.skia.*
import kotlin.math.roundToInt

/** Cover preprocessing happens once per image. Each frame binds just the motion and viewport. */
internal class ArtworkFlow(private var raster: ArtworkRaster? = null) : AutoCloseable {
    companion object {
        private val sharedEffect by lazy {
            RuntimeEffect.makeForShader(
                checkNotNull(ArtworkFlow::class.java.getResourceAsStream("/playback/ArtworkFlow.sksl")).bufferedReader().use { it.readText() }
            )
        }
    }

    private var builder: RuntimeShaderBuilder? = null
    private val paint = Paint()
    private var output: Surface? = null
    private var previous: Image? = null
    private var current: Image? = null
    private var blend = 1f
    val motion = FluidMotion()
    var dark = true
    var increasedContrast = false

    fun cover(bitmap: ImageBitmap) {
        val ratio = minOf(1f, 320f / maxOf(bitmap.width, bitmap.height))
        val width = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
        val height = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        val texture = Surface.makeRasterN32Premul(width, height).use { buffer ->
            Image.makeFromBitmap(bitmap.asSkiaBitmap()).use { image ->
                ImageFilter.makeBlur(14f, 14f, FilterTileMode.CLAMP).use { filter ->
                    Paint().use { p ->
                        p.imageFilter = filter
                        buffer.canvas.drawImageRect(image, Rect.makeWH(width.toFloat(), height.toFloat()), p)
                    }
                }
            }
            buffer.makeImageSnapshot()
        }
        previous?.close()
        previous = current
        current = texture
        blend = if (previous == null) 1f else 0f
        builder?.let { bind(it,texture) }
    }

    private fun bind(target: RuntimeShaderBuilder, texture: Image) {
        target.bindImage("artwork", "imageSize", texture)
        target.bindImage("prior", "oldSize", previous ?: texture)
    }

    private fun RuntimeShaderBuilder.bindImage(key: String, dimensions: String, image: Image) {
        image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR, null).use {
            child(key, it)
        }
        uniform(dimensions, image.width.toFloat(), image.height.toFloat())
    }

    private fun advance(dt: Float): Float {
        blend = (blend + dt / .6f).coerceAtMost(1f)
        if (blend == 1f && previous != null) {
            // Release both the old SkImage and the builder’s shader reference.
            builder?.bindImage("prior", "oldSize", checkNotNull(current))
            previous?.close()
            previous = null
        }
        return blend * blend * (3 - 2 * blend)
    }

    fun shader(width: Int, height: Int, dt: Float): Shader {
        return makeShader(width, height, advance(dt))
    }

    private fun makeShader(width: Int, height: Int, mix: Float): Shader {
        val target = builder ?: RuntimeShaderBuilder(sharedEffect).also {
            builder = it
            bind(it, checkNotNull(current))
        }
        with(target) {
            uniform("size", width.toFloat(), height.toFloat())
            uniform("blend", mix)
            uniform("darkness", if (dark) 1f else 0f)
            uniform("contrast", if (increasedContrast) 1f else 0f)
            uniform("time", motion.time.toFloat())
            uniform("energy", motion.energy)
            uniform("pulse", motion.pulse)
            uniform("melody", motion.melody)
            uniform("melodyPulse", motion.melodyPulse)
            uniform("detail", motion.detail)
            val bands = motion.bands
            uniform("bandsLow", bands[0], bands[1], bands[2], bands[3])
            uniform("bandsHigh", bands[4], bands[5])
            return makeShader()
        }
    }

    fun draw(width: Int, height: Int, dt: Float): Image {
        val mix = advance(dt)
        raster?.let {
            // Older development libraries may lack the CPU entry point.
            val frame = try {
                it.draw(width, height, checkNotNull(current), previous, mix, motion, dark, increasedContrast)
            } catch (_: UnsatisfiedLinkError) { null }
            if (frame != null) return frame
            raster = null
        }
        if (output?.width != width || output?.height != height) {
            output?.close()
            output = Surface.makeRasterN32Premul(width, height)
        }
        val target = checkNotNull(output)
        makeShader(width, height, mix).use {
            paint.shader = it
            target.canvas.drawRect(Rect.makeWH(width.toFloat(), height.toFloat()), paint)
        }
        return target.makeImageSnapshot()
    }

    override fun close() {
        paint.close()
        output?.close()
        builder?.close()
        current?.close()
        previous?.close()
    }
}

// Immutable shaders are recorded directly into Compose's canvas. The raster worker
// never touches this paint or a canvas owned by the window.
private class ArtworkLayer : AutoCloseable {
    private val paint = Paint()
    private var shaderSize = IntSize.Zero
    val ready by derivedStateOf { image != null || shader != null }
    var image by mutableStateOf<Image?>(null)
        private set
    var shader by mutableStateOf<Shader?>(null)
        private set

    fun replace(next: Image? = null, effect: Shader? = null, viewport: IntSize = IntSize.Zero) {
        image?.close()
        shader?.close()
        image = next
        shader = effect
        shaderSize = viewport
        paint.shader = effect
    }

    fun draw(canvas: org.jetbrains.skia.Canvas, bounds: Rect) {
        if (shader != null) {
            val w = shaderSize.width.toFloat()
            val h = shaderSize.height.toFloat()
            if (w == bounds.width && h == bounds.height) canvas.drawRect(bounds, paint)
            else {
                // A resize can reach the canvas before the next animation tick.
                canvas.save()
                try {
                    canvas.scale(bounds.width / w, bounds.height / h)
                    canvas.drawRect(Rect.makeWH(w, h), paint)
                } finally { canvas.restore() }
            }
        } else image?.let {
            canvas.drawImageRect(it, Rect.makeWH(it.width.toFloat(), it.height.toFloat()),
                bounds, SamplingMode.LINEAR, null, false)
        }
    }

    override fun close() {
        paint.close()
        image?.close()
        shader?.close()
    }
}

// NowPlayingFluidBackground.layoutSurface uses 960 / 640 on Mac. The Windows
// high-quality option additionally allows native resolution on accelerated renderers.
internal fun fluidViewport(bounds: IntSize, quality: FluidQuality, accelerated: Boolean): IntSize {
    val limit = when {
        !accelerated -> quality.width
        quality == FluidQuality.High -> return bounds
        quality == FluidQuality.Low -> 640
        quality == FluidQuality.Balanced -> 800
        else -> 960
    }
    val largest = maxOf(bounds.width, bounds.height)
    if (largest <= limit) return bounds
    val fit = limit.toFloat() / largest
    return IntSize((bounds.width * fit).roundToInt().coerceAtLeast(1), (bounds.height * fit).roundToInt().coerceAtLeast(1))
}

private fun Modifier.fluidLayer(quality: FluidQuality) = layout { measurable, constraints ->
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    val target = fluidViewport(IntSize(width, height), quality, true)
    val layer = measurable.measure(Constraints.fixed(target.width, target.height))
    layout(width, height) {
        if (target.width == width && target.height == height) layer.place(0, 0)
        else layer.placeWithLayer(0, 0) {
            transformOrigin = TransformOrigin(0f, 0f)
            scaleX = width.toFloat() / target.width
            scaleY = height.toFloat() / target.height
            compositingStrategy = CompositingStrategy.Offscreen
        }
    }
}

// Coalesce background, rail, word reveal and queue meter invalidations. Only
// the full player observes these samples. Audio and line selection use the source clock.
internal class PlayerFrames {
    val glassBudget = GlassFrameBudget()
    var sample by mutableStateOf<MutableState<Playback>?>(null)
        private set

    fun publish(playback: Playback?) {
        val frame = sample
        when {
            playback == null -> sample = null
            frame == null -> sample = mutableStateOf(playback)
            else -> frame.value = playback
        }
    }
}

internal val LocalPlayerFrame = compositionLocalOf<State<Playback>?> { null }

// Include the cost of scaling the raster image and presenting the whole window.
// The SkSL worker alone can finish quickly while the UI thread is falling behind.
internal fun fluidIntervalMs(mode: FluidQuality, direct: Boolean, bounds: IntSize, costMs: Long): Long {
    if (mode == FluidQuality.Off) return 0L
    if (mode == FluidQuality.Low && !direct) return 200L
    if (mode != FluidQuality.Auto) return 1000L / mode.fps
    val minimum = when {
        direct -> 33L
        bounds.width.toLong() * bounds.height >= 2_000_000L -> 90L
        else -> 67L
    }
    return (costMs * 4).coerceIn(minimum, if (direct) 67L else 100L)
}

// Software Skia otherwise shades millions of pixels again for every lyric
// or progress update. A vertical strip has identical columns. For a full
// backdrop, rasterize both smooth gradients once in the window's coordinates.
@Composable
internal fun PlayerGradient(modifier: Modifier, shade: Brush, ground: Brush? = null) {
    if (LocalAccelerated.current) {
        val base = if (ground == null) modifier else modifier.background(ground)
        Spacer(base.background(shade))
        return
    }
    val cached = remember(shade, ground) {
        Modifier.drawWithCache {
            val width = size.width.roundToInt()
            val height = size.height.roundToInt()
            if (width <= 0 || height <= 0) return@drawWithCache onDrawBehind {}
            val w = if (ground == null) 1 else minOf(width, 256)
            val h = if (ground == null) height else minOf(height, 256)
            val target = IntSize(width, height)
            val bounds = size
            val buffer = drawCachedBitmap(w, h, hasAlpha = ground == null) { canvas, _ ->
                CanvasDrawScope().draw(this, layoutDirection, canvas, bounds) {
                    scale(w / bounds.width, h / bounds.height, Offset.Zero) {
                        if (ground != null) drawRect(ground)
                        drawRect(shade)
                    }
                }
            }
            val sampling = if (ground == null) FilterQuality.None else FilterQuality.Low
            onDrawBehind { drawImage(buffer, dstSize = target, filterQuality = sampling) }
        }
    }
    Spacer(modifier.then(cached))
}

@Composable
internal fun StaticPlayerBackground() {
    PlayerGradient(Modifier.fillMaxSize(),
        Brush.verticalGradient(listOf(Color.Black.copy(.24f), Color.Black.copy(.22f))),
        Brush.linearGradient(listOf(Color(0xFF344047), Color(0xFF252430), Color(0xFF3B354A))))
}

@Composable
internal fun Session.FluidBackground(
    song: Song, artwork: ArtworkImage, dark: Boolean, frames: PlayerFrames, modifier: Modifier = Modifier.fillMaxSize(),
) {
    if (!artwork.loading && artwork.picture == null) return StaticPlayerBackground()
    val engine = player
    val quality = graphics.quality
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val accelerated = LocalAccelerated.current
    var rasterOnly by remember(accelerated) { mutableStateOf(false) }
    val direct = accelerated && !rasterOnly
    val lensBudget by rememberUpdatedState(if (direct && LocalGlassTier.current == GlassTier.Full) frames.glassBudget else null)
    DisposableEffect(lensBudget) {
        val active = lensBudget
        onDispose { active?.reset() }
    }
    // A bound cover must retire with its source even when playback continues.
    val generation = if (song.sourceId == "local") 0L else art.generation
    var fallback by remember(direct, generation) { mutableStateOf(false) }
    if (fallback) {
        StaticPlayerBackground()
        CoverContent(song, modifier.scale(1.2f).alpha(.29f).blur(60.dp), artwork, large = false)
        return
    }
    val currentQuality by rememberUpdatedState(quality)
    val picture by rememberUpdatedState(artwork.picture)
    val darkArtwork by rememberUpdatedState(dark)
    val contrast by rememberUpdatedState(highContrast)
    val layer = remember(direct, generation) { ArtworkLayer() }
    if (!layer.ready) StaticPlayerBackground()
    DisposableEffect(layer) { onDispose { frames.publish(null); layer.close() } }
    LaunchedEffect(engine, layer) {
        var spectrum: SpectrumReader? = null
        fun listen(enable: Boolean) {
            if (enable == (spectrum != null)) return
            spectrum?.close()
            spectrum = if (enable) engine.openSpectrum() else null
        }
        try {
            snapshotFlow { picture }.first { it != null }
            val bandLevels = FloatArray(PLAYBACK_BANDS)
            ArtworkFlow(ArtworkRaster.create()).use { flow ->
                var last: ImageBitmap? = null
                var size = IntSize.Zero
                var lastTime = System.nanoTime()
                var applied: FluidQuality? = null
                var scheduled = 0L
                var costMs = 0L
                while (isActive) {
                    val bounds = viewport
                    val cover = picture
                    if (!window.isShowing || ((window as? Frame)?.extendedState ?: 0) and Frame.ICONIFIED != 0 ||
                        bounds.width == 0 || bounds.height == 0) {
                        listen(false)
                        lensBudget?.reset()
                        scheduled = 0L
                        costMs = 0L
                        delay(200)
                        continue
                    }
                    if (cover == null) {
                        last = null
                        frames.publish(null)
                        lensBudget?.reset()
                        listen(false)
                        snapshotFlow { picture }.first { it != null }
                        continue
                    }
                    if (last !== cover) {
                        listen(false)
                        withContext(Dispatchers.Default) { flow.cover(cover) }
                        last = cover
                        size = IntSize.Zero
                        if (picture !== cover) continue
                    }
                    // Preserve the cover, transition and flow clock across quality changes.
                    val mode = currentQuality
                    if (applied != mode) {
                        applied = mode
                        scheduled = 0L
                        costMs = 0L
                        size = IntSize.Zero
                    }
                    val p = playerDisplay
                    // Stop motion only. Keep the selected quality, just as
                    // when paused, including the still frame on a cover change.
                    val active = p.playing && !p.loading && mode.fps > 0 && !activity.quiet
                    listen(active)
                    if (!active) flow.motion.silence()
                    val now = System.nanoTime()
                    val lateMs = if (scheduled == 0L) 0L else ((now - scheduled) / 1_000_000L).coerceIn(0, 100)
                    val dt = ((now - lastTime) / 1e9f).coerceIn(.001f, .2f)
                    lastTime = now
                    val peaks = spectrum?.takePeaks(now, p.currentId)
                    val hasLevels = spectrum?.levelsInto(now, p.currentId, bandLevels) == true
                    // FluidMotion integrates at most 100 ms per step. Slower raster
                    // frames still need to advance in real time without replaying peaks.
                    val levels = if (hasLevels) bandLevels else null
                    flow.motion.advance(dt, levels, peaks?.bass ?: 0f, peaks?.melody ?: 0f, active)
                    if (dt > .1f) flow.motion.advance(dt - .1f, levels, flowing = active)
                    size = bounds
                    flow.dark = darkArtwork
                    flow.increasedContrast = contrast
                    val step = if (active) dt else 1f
                    // A recorded runtime shader can be evaluated again on every
                    // window repaint, even with a stopped clock. Cache a still
                    // raster for pause/static so scrubbing only blits the image.
                    if (direct && active) {
                        layer.replace(effect = flow.shader(bounds.width, bounds.height, step), viewport = bounds)
                    } else {
                        val (w, h) = fluidViewport(bounds, mode, false)
                        var pending: Image? = null
                        try {
                            withContext(Dispatchers.Default) { pending = flow.draw(w, h, step) }
                            layer.replace(next = pending)
                            pending = null
                        } finally { pending?.close() }
                    }
                    frames.publish(if (active && mode != FluidQuality.High) engine.state.value else null)
                    if (!active) {
                        // One still frame on pause/resize. No polling or frequency
                        // analysis until a visible input actually changes.
                        scheduled = 0L
                        lensBudget?.reset()
                        costMs = 0L
                        snapshotFlow {
                            viewport != size || picture !== last || currentQuality != mode ||
                                darkArtwork != flow.dark || contrast != flow.increasedContrast ||
                                mode.fps > 0 && !activity.quiet && playerDisplay.playing && !playerDisplay.loading
                        }.first { it }
                        continue
                    }
                    val elapsed = (System.nanoTime() - now) / 1_000_000L
                    costMs = (costMs * 3 + elapsed + lateMs) / 4
                    lensBudget?.sample(costMs, now)
                    val interval = fluidIntervalMs(mode, direct, bounds, costMs)
                    scheduled = now + interval * 1_000_000L
                    delay((interval - elapsed).coerceAtLeast(1))
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (direct) {
                rasterOnly = true
                return@LaunchedEffect
            }
            layer.replace()
            fallback = true
            notify("流动背景不可用，已使用静态背景")
        } finally { listen(false) }
    }
    val moving = quality.fps > 0 && playerDisplay.playing && !playerDisplay.loading && !activity.quiet
    val target = if (direct && moving) modifier.fluidLayer(quality) else modifier
    Canvas(target.onSizeChanged { viewport = it }) {
        drawIntoCanvas { canvas ->
            try {
                layer.draw(canvas.skiaCanvas, Rect.makeWH(size.width, size.height))
            } catch (failure: Exception) {
                if (!direct) throw failure
                rasterOnly = true
            }
        }
    }
}

/** Small PCM meter stays live even without artwork or with the shader disabled.
 * Read the shared levels only. Peaks are consumed exclusively by ArtworkFlow. */
@Composable
internal fun Session.PlaybackMeter(p: coda.core.Playback, tint: androidx.compose.ui.graphics.Color) {
    if (background) return
    val quiet = activity.quiet
    val engine = player
    val clock = LocalPlayerFrame.current
    val interval = if (graphics.accelerated && graphics.quality != FluidQuality.Low) 50L else 100L
    val bands = remember(p.currentId) { FloatArray(PLAYBACK_BANDS) }
    var hasBands by remember(p.currentId) { mutableStateOf(false) }
    var sampleTick by remember(p.currentId) { mutableIntStateOf(0) }
    LaunchedEffect(engine,p.currentId,p.playing,p.loading,interval,clock,quiet) {
        hasBands = false
        if (quiet || !p.playing || p.loading) return@LaunchedEffect
        var spectrum: SpectrumReader? = null
        try {
            while (isActive) {
                val visible = window.isShowing && ((window as? Frame)?.extendedState ?: 0) and Frame.ICONIFIED == 0
                if (visible && spectrum == null) spectrum = engine.openSpectrum()
                else if (!visible) {
                    spectrum?.close()
                    spectrum = null
                }
                hasBands = spectrum?.levelsInto(System.nanoTime(), p.currentId, bands) == true
                sampleTick++
                if (clock != null && visible) {
                    val previous = clock.value
                    snapshotFlow { clock.value }.first { it !== previous }
                } else delay(if (visible) interval else 250)
            }
        } finally {
            spectrum?.close()
            hasBands = false
        }
    }
    Canvas(Modifier.size(17.dp,11.dp)) {
        sampleTick
        val step = size.width / PLAYBACK_BANDS
        repeat(PLAYBACK_BANDS) { i ->
            val x = (i + .5f) * step
            val amplitude = if (hasBands || quiet && p.playing && !p.loading) bands[i].coerceIn(0f, 1f) else 0f
            val h = (size.height - step) * amplitude / 2f
            drawLine(tint,androidx.compose.ui.geometry.Offset(x,center.y-h),
                androidx.compose.ui.geometry.Offset(x,center.y+h),step * .62f,androidx.compose.ui.graphics.StrokeCap.Round)
        }
    }
}

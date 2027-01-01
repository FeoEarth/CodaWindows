// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.graphics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.window.*
import androidx.compose.foundation.window.WindowDraggableArea
import coda.core.*
import coda.lyrics.*
import kotlin.math.abs

private val lyricFonts = lazy {
    runCatching { java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment()
        .getAvailableFontFamilyNames(java.util.Locale.ENGLISH).filterNot { it.startsWith("@") }.sorted() }
        .getOrDefault(emptyList())
}

@Composable
internal fun availableLyricFonts(): List<String>? {
    if (lyricFonts.isInitialized()) return lyricFonts.value
    val fonts by produceState<List<String>?>(null) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { lyricFonts.value }
    }
    return fonts
}

@Composable
@OptIn(ExperimentalTextApi::class)
private fun Session.lyricFamily(): FontFamily {
    val name = lyricFont
    if (name.isBlank()) return uiFamily
    val fonts = availableLyricFonts() ?: return uiFamily
    return remember(name, fonts) {
        if (fonts.binarySearch(name) >= 0) FontFamily(name) else uiFamily
    }
}

@Composable
private fun Transcript.viewport() = remember(lines) { viewport }

// Software artwork can run at just 5 Hz in Low, or slow down under load in Auto.
// Fill in long gaps only for the active glyph mask. The backdrop, rail and
// queue keep their shared clock and the other modes need no extra collector.
internal fun karaokeSampleMs(accelerated: Boolean, quality: FluidQuality): Int? = when {
    accelerated -> null
    quality == FluidQuality.Low -> 100
    quality == FluidQuality.Auto -> 80
    else -> null
}

// An extra sample is valid only until the backdrop publishes its next frame.
// Comparing positions alone could resurrect a stale highlight after a seek.
internal class KaraokeSample(val frame: Playback, val sample: Playback) {
    fun visible(base: Playback) = if (frame === base) sample else base
}

internal fun Flow<Playback>.karaokeSamples(interval: Int, frame: () -> Playback) =
    map { KaraokeSample(frame(), it) }.distinctUntilChanged { previous, next ->
        sameProgressInterval(previous.visible(next.frame), next.sample, interval)
    }

// Frame interpolation affects paint only. Line selection and seeking use the actual media position.
@Composable
private fun Session.paintSeconds(offset: Long): State<Double> {
    val stream = player.state
    LocalPlayerFrame.current?.let { frame ->
        val interval = karaokeSampleMs(graphics.accelerated, graphics.quality)
        if (interval != null) {
            val samples = remember(stream, frame, interval) { stream.karaokeSamples(interval) { frame.value } }
            val extra = samples.collectAsState(null)
            return remember(frame, extra, offset) {
                derivedStateOf {
                    val base = frame.value
                    val current = extra.value?.visible(base) ?: base
                    (current.positionMs + offset) / 1000.0
                }
            }
        }
        return remember(frame, offset) { derivedStateOf { (frame.value.positionMs + offset) / 1000.0 } }
    }
    val seconds = remember(stream, offset) { mutableDoubleStateOf((stream.value.positionMs + offset) / 1000.0) }
    // Only the reveal mask observes this clock. Keep one job across media samples,
    // and suspend on the state flow after a pause or a stalled output clock.
    val interval = when {
        !graphics.accelerated && graphics.quality != FluidQuality.High -> 50L
        graphics.quality == FluidQuality.Low -> 65L
        else -> 0L
    }
    LaunchedEffect(stream, offset, interval) {
        var clock = LyricPlaybackClock()
        while (isActive) {
            val p = stream.value
            val now = System.nanoTime()
            val running = p.playing && !p.loading
            val position = p.positionMs / 1000.0
            clock = clock.resample(position, if (running) 1.0 else 0.0, p.durationMs / 1000.0, now,
                discontinuity = abs(position - clock.position(now)) > .35, resource = p.currentId)
            seconds.doubleValue = clock.position(now) + offset / 1000.0
            fun changed(next: Playback) = next.positionMs != p.positionMs || next.currentId != p.currentId ||
                next.playing != p.playing || next.loading != p.loading || next.durationMs != p.durationMs
            if (running && interval > 0) {
                delay(interval)
                continue
            }
            val deadline = now + 160_000_000L
            if (running) while (!changed(stream.value) && System.nanoTime() < deadline) {
                withFrameNanos {
                    seconds.doubleValue = clock.position(minOf(System.nanoTime(), deadline)) + offset / 1000.0
                }
            }
            if (!changed(stream.value)) stream.first { changed(it) }
        }
    }
    return seconds
}

private data class Cell(val timing: KaraokeGlyphTiming, val bounds: androidx.compose.ui.geometry.Rect, val rtl: Boolean)

// Only unfocused software-rendered lyrics need a reusable blur. Rasterize
// the measured text once, retaining layout, semantics and the original shape.
private fun blurredVerse(radius: Float, shaped: TextLayoutResult?, color: Color): Modifier {
    if (radius == 0f || shaped == null) return Modifier
    if (shaped.size.width.toLong() * shaped.size.height > 512 * 1024) {
        return Modifier.blur(radius.dp, BlurredEdgeTreatment.Unbounded)
    }
    return Modifier.drawWithCache {
        val sigma = radius.dp.toPx()
        val inset = kotlin.math.ceil(3 * sigma).toInt()
        val w = shaped.size.width + inset * 2
        val h = shaped.size.height + inset * 2
        val padding = Offset(inset.toFloat(), inset.toFloat())
        val buffer = drawCachedBitmap(w, h) { canvas, native ->
            org.jetbrains.skia.ImageFilter.makeBlur(sigma, sigma, org.jetbrains.skia.FilterTileMode.DECAL).use { effect ->
                org.jetbrains.skia.Paint().use { paint ->
                    paint.imageFilter = effect
                    native.saveLayer(0f, 0f, w.toFloat(), h.toFloat(), paint)
                    try {
                        CanvasDrawScope().draw(this, layoutDirection, canvas, size) { drawText(shaped, color, padding) }
                    } finally { native.restore() }
                }
            }
        }
        onDrawWithContent { drawImage(buffer, topLeft = -padding) }
    }
}

@Composable
private fun Verse(
    text: String, line: LyricLine?, seconds: State<Double>, size: Float, color: Color, family: FontFamily,
    align: TextAlign, reading: Boolean = false, smaller: Boolean = false, overlay: Boolean = false, highlight: Boolean = true,
    softRadius: Float = 0f,
) {
    val glyphs = remember(line, text, reading, highlight) {
        if (!highlight || line == null || text.length > 4096) emptyList() else {
            val timed = if (reading) line.copy(text = text, syllables = line.romanizationSyllables) else line
            KaraokeTiming.glyphs(timed, reading)
        }
    }
    var layout by remember(text) { mutableStateOf<TextLayoutResult?>(null) }
    // Keep the same measured paragraph on either side of a focus change.
    // Construct the per-glyph mask only for active voices.
    val reveal = if (line == null) Modifier else Modifier.drawWithCache {
        if (glyphs.isEmpty()) return@drawWithCache onDrawWithContent { drawContent() }
        val shaped = layout
        val cells = if (shaped == null) emptyList() else glyphs.mapNotNull { glyph ->
            val at = glyph.start
            if (at >= shaped.getLineEnd(shaped.lineCount - 1, visibleEnd = true)) return@mapNotNull null
            var box = shaped.getBoundingBox(at)
            for (i in at + 1 until glyph.end) {
                val part = shaped.getBoundingBox(i)
                box = androidx.compose.ui.geometry.Rect(minOf(box.left, part.left), minOf(box.top, part.top),
                    maxOf(box.right, part.right), maxOf(box.bottom, part.bottom))
            }
            Cell(glyph, box, shaped.getBidiRunDirection(at) == ResolvedTextDirection.Rtl)
        }
        val path = Path()
        val phase = MutableKaraokeGlyphPhase()
        onDrawWithContent {
            drawContent()
            if (shaped == null) return@onDrawWithContent
            val now = seconds.value
            path.reset()
            var revealed = false
            for (cell in cells) {
                cell.timing.evaluatePhase(now, false, phase)
                if (phase.reveal <= 0f) continue
                val b = cell.bounds
                val width = b.width * phase.reveal
                val left = if (cell.rtl) b.right - width else b.left
                val right = left + width
                if (phase.isGlowing) {
                    clipRect(left, b.top, right, b.bottom) {
                        val tint = lerp(color, Color(0xFFFFBFC2), phase.glow)
                        val rise = b.height * (.026f * phase.lift + .04f * phase.emphasis)
                        translate(top = -rise) {
                            drawText(shaped, tint, shadow = Shadow(tint.copy(alpha = phase.glow), blurRadius = 5f))
                        }
                    }
                } else {
                    path.addRect(androidx.compose.ui.geometry.Rect(left, b.top, right, b.bottom))
                    revealed = true
                }
            }
            if (revealed) clipPath(path) { drawText(shaped, color) }
        }
    }
    val soft = if (softRadius > 0f) remember(softRadius, layout, color) { blurredVerse(softRadius, layout, color) } else Modifier
    Text(text, Modifier.fillMaxWidth().then(soft).then(reveal),
        color = if (glyphs.isEmpty()) color else color.copy(alpha = color.alpha * if (overlay) .43f else .28f),
        style = TextStyle(shadow = if (overlay) Shadow(Color.Black, blurRadius = 4f) else null),
        fontFamily = family, fontSize = size.sp, textAlign = align,
        fontWeight = if (smaller) FontWeight.Normal else FontWeight.Bold,
        lineHeight = (size * if (overlay) 1.23f else 1.34f).sp, maxLines = if (overlay) 1 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis, onTextLayout = { layout = it })
}

private fun Transcript.message() = when {
    loading -> "正在查找歌词…"
    instrumental -> "纯音乐，请欣赏"
    error != null -> error
    else -> "暂无歌词"
}

// AppleMusicLyricsColumn (Coda 0.1.7) aligns the same fraction of the measured
// row and the viewport. LazyListItemInfo offsets exclude the leading padding.
private const val lyricAnchor = .36f
internal fun lyricScrollDelta(height: Int, padding: Int, offset: Int, rowHeight: Int, anchor: Float = lyricAnchor): Float =
    padding + offset - (height - rowHeight) * anchor

internal fun lyricOpacityAt(distance: Int, active: Boolean, browsing: Boolean): Float = when {
    active -> 1f
    browsing -> .72f
    distance < 0 -> .30f
    else -> maxOf(.30f, .58f - distance * .055f)
}

// AppleMusicLyricsColumn grows from 36 pt at 600 pt to 48 pt. Respect
// a user-selected base size and fit small side panels without reflow jitter.
internal fun lyricPointSize(width: Float, setting: Int): Float {
    val automatic = (36 + (width - 600) * .035f).coerceIn(36f, 48f)
    val preferred = if (setting == 36) automatic else setting.toFloat()
    return minOf(preferred, (width / 10).coerceAtLeast(16f)).roundToInt().toFloat()
}

internal fun lyricBlurAt(distance: Int, focused: Boolean, browsing: Boolean): Float =
    if (focused || browsing) 0f else minOf(3.5f, abs(distance) * .65f)

internal fun lyricRowBlur(
    distance: Int, focused: Boolean, browsing: Boolean, enabled: Boolean, software: Boolean,
): Float = if (!enabled) 0f else minOf(if (software) 1.3f else 3.5f, lyricBlurAt(distance, focused, browsing))

internal fun lyricBlurStep(blurDp: Float): Int =
    if (blurDp > 0f) (blurDp * 10f).roundToInt().coerceAtLeast(0) else 0

private fun Modifier.lyricMask(enabled: Boolean) = if (!enabled) this else graphicsLayer {
    compositingStrategy = CompositingStrategy.Offscreen
}.drawWithCache {
    // The opaque middle needs no destination mask.
    val strip = size.copy(height = size.height * .10f)
    val bottom = Offset(0f, size.height - strip.height)
    val topFade = Brush.verticalGradient(listOf(Color.Transparent, Color.Black), endY = strip.height)
    val bottomFade = Brush.verticalGradient(listOf(Color.Black, Color.Transparent), startY = bottom.y, endY = size.height)
    onDrawWithContent {
        drawContent()
        drawRect(topFade, size = strip, blendMode = BlendMode.DstIn)
        drawRect(bottomFade, topLeft = bottom, size = strip, blendMode = BlendMode.DstIn)
    }
}

// A new press on the same line restarts the confirmation interval.
private class LyricPress(val index: Int)

private class LyricFrame(
    val transcript: Transcript, val viewport: LyricViewport, val cursor: LyricPlaybackPosition, val seconds: State<Double>,
)

// Both windows sample the player and resolve offset, overlapping voices and timing in the same order.
@Composable
private fun Session.lyricFrame(playback: Playback, transcript: Transcript): LyricFrame {
    val t = if (transcript.songKey == playback.song?.key) transcript else Transcript()
    val viewport = t.viewport()
    val cursor = cursor(viewport, t.offsetMs)
    val animate = karaoke && cursor.active.any { viewport.rows[it].hasRenderableTiming }
    val seconds = if (animate && !background) paintSeconds(t.offsetMs)
        else remember { mutableDoubleStateOf(0.0) }
    return remember(t, viewport, cursor, seconds) { LyricFrame(t, viewport, cursor, seconds) }
}

@Composable
private fun Session.annotation(line: LyricLine?): String? = remember(line, phonetic, furigana) {
    when {
        line == null -> null
        furigana -> LyricReadings.furigana(line.text)
        phonetic -> line.romanization?.takeIf { it.isNotBlank() }
        else -> null
    }
}

@Composable
internal fun Session.LyricPane(playback: Playback, split: Boolean = false) {
    // Lyrics have their own size control. Keep window zoom and the OS text scale.
    val density = androidx.compose.ui.platform.LocalDensity.current
    val font = LocalDisplayScale.current.font
    val lyrics = remember(density, font) {
        if (font == 100) density else Density(density.density, density.fontScale / (font / 100f))
    }
    CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides lyrics) {
        LyricPaneContent(playback, split)
    }
}

@Composable
private fun Session.LyricPaneContent(playback: Playback, split: Boolean) {
    // Timed rows will follow the live position when the main window returns.
    // Leave a manually scrolled plain-text transcript in place. The desktop
    // overlay owns its own cursor and reveal clock.
    val transcript by app.lyrics.state.collectAsState()
    if (releaseHiddenUi && transcript.lines.isNotEmpty()) return
    val frame = lyricFrame(playback, transcript)
    val t = frame.transcript
    val lines = frame.viewport.rows
    val active = frame.cursor.focus.coerceAtLeast(0)
    val voices = frame.cursor.active
    val family = lyricFamily()
    val state = key(playback.currentId, playback.selection,t.songKey) { rememberLazyListState() }
    // Apple's increased contrast treatment matches browsing: crisp rows at 72% opacity.
    val contrast = highContrast
    val software = !LocalAccelerated.current
    val quality = graphics.quality
    val economical = quality == FluidQuality.Low
    val allowBlur = !contrast && graphics.glass.playerBackground && full && !economical && quality != FluidQuality.Off
    var browsing by remember(state, lines) { mutableStateOf(false) }
    var press by remember(state, lines) { mutableStateOf<LyricPress?>(null) }
    LaunchedEffect(press) {
        if (press != null) {
            delay(380)
            press = null
        }
    }
    val input = remember(state, lines) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    press = null
                    browsing = true
                }
                return Offset.Zero
            }
        }
    }
    val movement = remember(state, lines) { LyricScroll() }
    val dragging by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(state, browsing, dragging) {
        if (browsing && !dragging) {
            // Include wheel momentum. Programmatic scrolling cannot start this timer.
            snapshotFlow { state.isScrollInProgress }.collectLatest { moving ->
                if (!moving) {
                    delay(3000)
                    browsing = false
                }
            }
        }
    }
    Column {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val side = !full
            val anchor = if (side) .5f else lyricAnchor
            val base = if (side) 16f else lyricPointSize(maxWidth.value, lyricSize)
            val blurEnabled = !side && allowBlur
            if (lines.isEmpty()) {
                val plain = t.plain?.takeIf(String::isNotBlank)
                key(t.songKey, plain) {
                    val scroll = rememberScrollState()
                    if (plain != null) {
                        Text(plain, Modifier.fillMaxWidth().verticalScroll(scroll).padding(8.dp),
                            fontFamily = family, fontSize = base.sp, lineHeight = (base * 1.48f).sp, color = Color.White.copy(.8f))
                        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                    } else {
                        Column(Modifier.align(Alignment.Center).verticalScroll(scroll).padding(4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (t.loading) CircularProgressIndicator(Modifier.size(20.dp), color = Color.White.copy(.68f), strokeWidth = 2.dp)
                            else Icon(if (t.instrumental) R.MusicNote else R.Lyrics, null,
                                Modifier.size(28.dp), Color.White.copy(.46f))
                            Text(if (playback.song == null) "未在播放" else t.message().orEmpty(),
                                fontSize = 15.sp, lineHeight = 21.sp, color = Color.White.copy(.72f), textAlign = TextAlign.Center)
                            if (t.error != null && !t.loading) Pill("重新获取", R.Refresh) { app.lyrics.reload() }
                            if (playback.song != null && !t.loading) Pill("手动搜索歌词",R.Search) { openLyricSearch() }
                        }
                    }
                }
            } else {
                val follow = press?.index ?: active
                val extra = when {
                    side -> 0.dp
                    software && quality != FluidQuality.High -> 144.dp
                    else -> 320.dp
                }
                val currentDensity = androidx.compose.ui.platform.LocalDensity.current
                val overscan = with(currentDensity) { extra.roundToPx() }
                val blurEffects = remember(currentDensity.density) { HashMap<Int, BlurEffect>() }
                LaunchedEffect(movement, follow, browsing, constraints, family, base, phonetic, furigana, translation,
                    t.offsetMs, overscan, background) {
                    if (browsing || background) movement.stop() else {
                        val now = player.state.value
                        val remaining = frame.viewport.timeline.timeUntilFollowingLine(follow,
                            (now.positionMs + t.offsetMs) / 1000.0, if (now.playing) 1.0 else 0.0)
                        movement.follow(state, lines, follow, overscan, anchor, remaining, software)
                    }
                }
                LazyColumn(Modifier.fillMaxSize().clipToBounds().lyricMask(!economical).lyricOverscan(overscan).nestedScroll(input), state,
                    verticalArrangement = Arrangement.spacedBy((25 * base / 36).dp),
                    contentPadding = PaddingValues(top = maxHeight * anchor + extra, bottom = maxHeight * (1 - anchor))) {
                    itemsIndexed(lines, key = { index, line -> "${line.time}:$index" },
                        contentType = { _, line -> line.background }) { index, line ->
                        val focused = index in voices
                        val confirmed = press?.index == index
                        val bright = focused || confirmed
                        val manualScroll = browsing || dragging
                        val opacity = if (side && !bright && !manualScroll && !contrast) .62f
                            else lyricOpacityAt(index - follow, bright, manualScroll || contrast)
                        val transition = if (economical) tween<Float>(180) else spring(.9f, 100f)
                        val fade = animateFloatAsState(opacity, if (confirmed) tween(0) else transition)
                        val flipped = line.agent?.flipped == true
                        val align = if (flipped) TextAlign.Right else TextAlign.Left
                        // Stable font metrics keep long lines from rewrapping on each beat.
                        val size = if (line.background) maxOf(12f, (base * .62f).roundToInt().toFloat()) else base
                        val scale = animateFloatAsState(if (bright || manualScroll) 1f else .98f, transition)
                        // Keep depth blur across automatic line changes and ease radius changes in the layer.
                        val targetBlur = lyricRowBlur(index - follow, bright, manualScroll, blurEnabled, software)
                        val blurMotion = detailMotion
                        val blur = if (software) rememberUpdatedState(targetBlur) else animateFloatAsState(
                            targetBlur,
                            when {
                                !blurMotion -> snap()
                                confirmed -> tween(120, easing = FastOutSlowInEasing)
                                manualScroll -> tween(220, easing = FastOutSlowInEasing)
                                else -> tween(320, easing = FastOutSlowInEasing)
                            },
                            visibilityThreshold = .05f,
                        )
                        val softRadius = if (software && targetBlur > 0f) (targetBlur * 2f).roundToInt() * .5f else 0f
                        Column(Modifier.fillMaxWidth().graphicsLayer {
                            // Opacity must apply to the blurred result as one layer.
                            // Modulating individual draws leaves nested Skia text layers bright.
                            compositingStrategy = CompositingStrategy.Auto
                            translationY = movement.offset(index)
                            alpha = fade.value
                            scaleX = scale.value
                            scaleY = scale.value
                            transformOrigin = TransformOrigin(if (flipped) 1f else 0f, .5f)
                            renderEffect = if (!software) {
                                val step = lyricBlurStep(blur.value)
                                if (step > 0) {
                                    val px = (step * .1f).dp.toPx()
                                    blurEffects.getOrPut(step) { BlurEffect(px, px, TileMode.Clamp) }
                                } else null
                            } else null
                        }
                            .semantics { selected = focused }.clip(small)
                            .background(if (confirmed) Color.White.copy(.12f) else Color.Transparent)
                            .action {
                                val now = player.state.value
                                val item = playback.currentId
                                if (item != null && now.currentId == item && now.selection == playback.selection &&
                                    app.lyrics.state.value == t) {
                                    press = LyricPress(index)
                                    browsing = false
                                    player.seekFor(item, (line.time - t.offsetMs).coerceAtLeast(0))
                                }
                            }.padding(horizontal = if (side) 8.dp else 0.dp)) {
                            val timed = line.takeIf { karaoke && it.hasRenderableTiming }
                            val hint = Color.White.copy(when {
                                bright -> .76f
                                side -> .60f
                                contrast -> .76f
                                else -> .55f
                            })
                            annotation(line)?.let {
                                Verse(it, timed.takeUnless { furigana }, frame.seconds, if (side) 12f else minOf(16f, base),
                                    hint, family, align, reading = true, highlight = focused, softRadius = softRadius)
                                Spacer(Modifier.height(5.dp))
                            }
                            Verse(line.text, timed, frame.seconds, size,
                                Color.White.copy(if (line.background) .78f else 1f), family, align, smaller = side, highlight = focused, softRadius = softRadius)
                            if (translation) line.translation?.takeIf { it.isNotBlank() }?.let {
                                Spacer(Modifier.height(if (side) 3.dp else 7.dp))
                                Verse(it, null, frame.seconds, if (side) 12f else minOf(20f, base), hint, family, align, smaller = side, softRadius = softRadius)
                                Spacer(Modifier.height(4.dp))
                            }
                        }
                    }
                }
            }
        }
        if (full && split && !browsing) SplitAnnotations(t)
        else if (!full || lines.isNotEmpty() || t.lines.isNotEmpty()) {
            LyricTools(t, playback.song != null, lines.isNotEmpty(), browsing) { browsing = false }
        }
    }
}

// The Mac split footer reserves a 44 pt row even when neither stream is present.
internal class LyricAnnotations(lines: List<LyricLine>) {
    val romaji = lines.any { !it.romanization.isNullOrBlank() }
    val translation = lines.any { !it.translation.isNullOrBlank() }
}

// Lucide letters and languages, from Coda 0.1.7's LyricsRomaji and
// LyricsLanguages templates. ISC, see licenses/Lucide-LICENSE.
private fun annotationIcon(name: String, draw: PathBuilder.() -> Unit) =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(stroke = SolidColor(Color.Black), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) { draw() }
    }.build()

private val romajiIcon = annotationIcon("Letters") {
    moveTo(15f, 8f)
    horizontalLineTo(9f)
    moveTo(21f, 15.354f)
    arcTo(4f, 4f, 0f, true, false, 21f, 20.646f)
    moveTo(3f, 18f)
    horizontalLineTo(7f)
    arcTo(2f, 2f, 0f, false, true, 7f, 22f)
    horizontalLineTo(3.5f)
    arcTo(.5f, .5f, 0f, false, true, 3f, 21.5f)
    verticalLineTo(14.5f)
    arcTo(.5f, .5f, 0f, false, true, 3.5f, 14f)
    horizontalLineTo(6f)
    arcTo(2f, 2f, 0f, false, true, 6f, 18f)
    moveTo(8f, 10f)
    lineTo(11.453f, 2.352f)
    arcTo(.6f, .6f, 0f, false, true, 12.547f, 2.352f)
    lineTo(16f, 10f)
}

private val languagesIcon = annotationIcon("Languages") {
    moveTo(5f, 8f)
    lineTo(11f, 14f)
    moveTo(4f, 14f)
    lineTo(10f, 8f)
    lineTo(12f, 5f)
    moveTo(2f, 5f)
    horizontalLineTo(14f)
    moveTo(7f, 2f)
    horizontalLineTo(8f)
    moveTo(22f, 22f)
    lineTo(17f, 12f)
    lineTo(12f, 22f)
    moveTo(14f, 18f)
    horizontalLineTo(20f)
}

@Composable
private fun Session.SplitAnnotations(t: Transcript) {
    val available = remember(t.lines) { LyricAnnotations(t.lines) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp).height(44.dp), Arrangement.spacedBy(8.dp, Alignment.End)) {
        if (available.romaji) PanelButton(romajiIcon, "罗马音", phonetic, enabled = true, compact = false) {
            setAnnotation(if (phonetic) "off" else "romaji")
        }
        if (available.translation) PanelButton(languagesIcon, "歌词翻译", translation, enabled = true, compact = false) {
            setTranslation(!translation)
        }
    }
}

@Composable
private fun Session.LyricTools(t: Transcript, song: Boolean, synced: Boolean, browsing: Boolean, resume: () -> Unit) {
    val target by app.lyrics.target.collectAsState()
    val status = remember(t,target) { t.status(target) }
    var menu by remember(target,t.songKey) { mutableStateOf("") }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (browsing) {
            Glyph(R.MyLocation, "恢复自动跟随", active = true, onClick = resume)
            Line("回到当前句", Modifier.weight(1f).action(resume), 13)
        } else {
            Box(Modifier.weight(1f)) {
                Row(Modifier.fillMaxWidth().clip(small)
                    .then(if (song) Modifier.action { menu = "source" } else Modifier),
                    verticalAlignment = Alignment.CenterVertically) {
                    Glyph(R.Language,"歌词来源 · $status",enabled = song) { menu = "source" }
                    Caption(if (song) status else "歌词来源",Modifier.weight(1f))
                    Icon(R.ExpandMore,null,Modifier.size(16.dp))
                }
                CodaMenu(menu == "source",{ menu = "" }, Modifier.widthIn(max = 320.dp).heightIn(max = 400.dp)) {
                    LyricSourceOptions { menu = "" }
                }
            }
        }
        Glyph(R.Translate, "显示翻译", translation) { setTranslation(!translation) }
        Box {
            Glyph(R.Subtitles, "歌词注释与逐字高亮", phonetic || furigana) { menu = "reading" }
            CodaMenu(menu == "reading", { menu = "" }) {
                fun change(value: String) { setAnnotation(value); menu = "" }
                Menu("无注释", if (!phonetic && !furigana) R.Check else null) { change("off") }
                Menu("罗马音", if (phonetic) R.Check else null) { change("romaji") }
                Menu("日语汉字读音", if (furigana) R.Check else null) { change("furigana") }
                HorizontalDivider()
                Menu("逐字高亮", if (karaoke) R.Check else null) {
                    karaoke = !karaoke
                    prefs.putBoolean("ui.karaoke", karaoke)
                    menu = ""
                }
            }
        }
        Box {
            Glyph(R.Timer, "校正歌词时间", t.offsetMs != 0L, synced) { menu = "offset" }
            CodaMenu(menu == "offset", { menu = "" }) {
                LyricTimingControls(t)
            }
        }
        Glyph(R.Search, "手动搜索歌词", enabled = song) { openLyricSearch() }
    }
}

@Composable
internal fun Session.LyricTimingControls(t: Transcript) {
    val store = app.lyrics
    val binding = store.target.collectAsState().value
    fun change(delta: Long?) {
        val now = app.lyrics.state.value
        if (binding != null && binding.item.song.key == t.songKey && now.songKey == t.songKey)
            store.offset(binding, if (delta == null) 0 else now.offsetMs + delta)
    }
    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(R.Remove, "歌词延后 0.2 秒",enabled = t.offsetMs > -60_000) { change(-200) }
        Text("${t.offsetMs} ms", Modifier.width(96.dp), textAlign = TextAlign.Center, fontSize = 13.sp)
        Glyph(R.Add, "歌词提前 0.2 秒",enabled = t.offsetMs < 60_000) { change(200) }
    }
    Menu("重置时间校正", R.Refresh, t.offsetMs != 0L) { change(null) }
}

internal fun Session.setTranslation(value: Boolean) {
    translation = value
    prefs.putBoolean("showLyricsTranslation", value)
}

@Composable
internal fun Session.LyricsWindow() {
    val initial = remember { companionBounds("lyrics", lyricCenter) }
    val state = rememberWindowState(
        position = initial?.let { WindowPosition(it.x.dp, it.y.dp) } ?: WindowPosition(Alignment.BottomCenter),
        width = (initial?.width ?: 780).dp,
        height = (initial?.height ?: defaultLyricHeight(overlaySize, lyricDouble)).dp,
    )
    val keyboard = lyricToolFocus && !lyricLock
    DisposableEffect(Unit) { onDispose { lyricToolFocus = false } }
    Window({ overlay = false }, state, title = "Coda · 桌面歌词", alwaysOnTop = true, undecorated = true,
        transparent = true, focusable = keyboard, resizable = !lyricLock, onPreviewKeyEvent = { event ->
            if (event.key == Key.Escape && event.type == KeyEventType.KeyDown) {
                lyricToolFocus = false
                this@LyricsWindow.window.requestFocus()
                true
            } else false
        }) {
        if (keyboard) {
            window.FocusMainLayer()
            DisposableEffect(window) {
                val listener = object : java.awt.event.WindowAdapter() {
                    override fun windowLostFocus(e: java.awt.event.WindowEvent) { lyricToolFocus = false }
                }
                window.addWindowFocusListener(listener)
                onDispose { window.removeWindowFocusListener(listener) }
            }
            LaunchedEffect(window) { (window.mainLayer() ?: window).requestFocus() }
        }
        activity.CompanionWindow(window)
        RestoreBounds("lyrics", window, lyricCenter)
        LaunchedEffect(lyricLock, window) {
            window.minimumSize = java.awt.Dimension(300, 88)
            if (!passThrough(window, lyricLock) && lyricLock) notify("已锁定位置，此环境不支持鼠标穿透")
        }
        val content: @Composable () -> Unit = {
            MaterialTheme(colorScheme = night) {
                Surface(Modifier.fillMaxSize().padding(5.dp), shape = round,
                    color = Color(0xFF101017).copy(lyricOpacity / 100f), contentColor = Color.White) {
                    OverlayContent()
                }
            }
        }
        if (lyricLock) content() else WindowDraggableArea(Modifier.fillMaxSize()) { content() }
    }
}

internal fun Flow<Playback>.overlayPositions(timeline: LyricPlaybackTimeline, offset: Long) =
    map { timeline.position((it.positionMs + offset) / 1000.0) }.distinctUntilChanged()

@Composable
private fun Session.cursor(viewport: LyricViewport, offset: Long): LyricPlaybackPosition = key(viewport, offset) {
    val positions = remember { player.state.overlayPositions(viewport.timeline, offset) }
    positions.collectAsState(remember { viewport.timeline.position((player.state.value.positionMs + offset) / 1000.0) }).value
}

@Composable
private fun Session.OverlayContent() {
    val song by remember(player) { player.contentChanges.distinctSongs() }.collectAsState(player.state.value.song)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(Modifier.fillMaxSize().hoverable(hover, enabled = !lyricLock).padding(horizontal = 11.dp), Alignment.Center) {
        val tools = !lyricLock && (hovered || lyricToolFocus)
        OverlayLyrics(song, tools)
        if (tools) {
            val first = remember { FocusRequester() }
            LaunchedEffect(lyricToolFocus) { if (lyricToolFocus) first.requestFocus() }
            Row(Modifier.align(Alignment.TopCenter).focusRequester(first).focusGroup()
                .background(Color(0xED101017), round).padding(horizontal = 4.dp)) {
                val state by remember(player) {
                    player.contentChanges.map { it.playing to (it.radioSource == null) }.distinctUntilChanged()
                }.collectAsState(player.state.value.let { it.playing to (it.radioSource == null) })
                Glyph(R.FastRewind, "上一首", enabled = song != null && state.second) { player.previous() }
                Glyph(if (state.first) R.Pause else R.PlayArrow, "播放或暂停", enabled = song != null) { player.toggle() }
                Glyph(R.FastForward, "下一首", enabled = song != null) { player.next() }
                Glyph(R.Remove, "缩小字号", enabled = overlaySize > 14) { changeOverlaySize(overlaySize - 2) }
                Glyph(R.Add, "放大字号", enabled = overlaySize < 64) { changeOverlaySize(overlaySize + 2) }
                Glyph(R.Lock, "锁定位置，可从系统托盘或歌词设置解锁") { lockLyrics(true) }
                Glyph(R.Close, "关闭桌面歌词") { overlay = false }
            }
        }
    }
}

@Composable
private fun Session.OverlayLyrics(song: Song?, tools: Boolean) {
    val transcript by app.lyrics.state.collectAsState()
    val t = if (transcript.songKey == song?.key) transcript else Transcript()
    val viewport = t.viewport()
    val rows = viewport.rows
    val cursor = cursor(viewport, t.offsetMs)
    val primary = cursor.focus.takeIf { it in cursor.active && !rows[it].background }
        ?: cursor.active.lastOrNull { !rows[it].background } ?: cursor.active.lastOrNull()
    val line = primary?.let { rows[it] }
    val overlap = cursor.active.lastOrNull { it != primary }?.let { rows[it] }
    // Plain and line-timed text only changes at a timeline boundary.
    val animated = karaoke && (line?.hasRenderableTiming == true || overlap?.hasRenderableTiming == true)
    val seconds = if (animated) paintSeconds(t.offsetMs)
        else remember { mutableDoubleStateOf(0.0) }
    val family = lyricFamily()
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val title = line?.text ?: t.plain?.lineSequence()?.firstOrNull()
            ?: song?.title ?: t.message()
        val translated = line?.translation?.takeIf { translation && it.isNotBlank() }
        val reading = annotation(line)
        val readAlong = overlap == null && reading != null && !furigana
        val second = overlap?.text ?: reading ?: translated ?: rows.getOrNull((primary ?: -1) + 1)?.text
        val double = lyricDouble && second != null
        val measured = rememberTextMeasurer()
        // Preserve centered text when there is room above it. Only move or
        // shrink the lines if they would overlap the 34dp toolbar.
        val lines = if (double) 2.4f else 1.4f
        val inset = if (tools) (72f + overlaySize * lines - maxHeight.value).coerceIn(0f, 36f) else 0f
        val size = remember(title, second, double, maxWidth, maxHeight, overlaySize, family, inset) {
            val font = TextStyle(fontFamily = family, fontSize = overlaySize.sp, fontWeight = FontWeight.Bold)
            val pixels = maxOf(1, measured.measure(AnnotatedString(title), font, maxLines = 1).size.width,
                if (double) measured.measure(AnnotatedString(second.orEmpty()),
                    font.copy(fontSize = (overlaySize * .71f).sp), maxLines = 1).size.width else 0)
            val scale = constraints.maxWidth.toFloat() / pixels
            minOf(overlaySize.toFloat(), overlaySize * scale, (maxHeight.value - inset) / lines)
                .coerceAtLeast(13f)
        }
        Column(Modifier.padding(top = inset.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Verse(title, line.takeIf { karaoke }, seconds, size, Color.White, family, TextAlign.Center,
                overlay = true)
            if (double) Verse(second.orEmpty(), (if (readAlong) line else overlap).takeIf { karaoke },
                seconds, size * .71f, Color.White.copy(.83f), family, TextAlign.Center,
                reading = readAlong, smaller = true, overlay = true)
        }
    }
}

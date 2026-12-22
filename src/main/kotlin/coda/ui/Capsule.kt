// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Wow-CaiCai/Coda v0.1.7 PlayerBar.swift and NowPlayingSplitGeometry.swift.
package coda.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal class CapsulePlan(width: Float) {
    val split = width >= 420
    val inset = when { split -> 14; width >= 310 -> 12; else -> 8 }
    val hit = if (width < 550) 30 else 32
    // The 320 dp window has only 296 dp after the two chrome insets.
    val more = width >= 255
    val previous = width >= 255
    val cover = width >= 215
    val favorite = width >= 310
    val panels = width >= 480
    val order = width >= 520
    // One lyrics target beside the queue. Give the two pairs of controls
    // more room on wide bars without shortening the track title.
    val utilityHit = if (width >= 600) 36 else hit
    // On smaller bars share the existing six dp between the two gaps.
    val utilityGap = when { !split -> 8; panels && width < 600 -> 3; else -> 6 }
}

// NowPlayingView.compactLayout. Shrink the upper artwork region first, then
// move the slider into a popover. Do not compress the transport hit targets.
internal class CompactPlayerPlan(width: Float, height: Float, panel: Boolean) {
    // Keep at least 288 dp for the desktop actions at the minimum window width.
    val width = minOf(width - 32, maxOf(288f, width - 64)).coerceIn(0f, 420f)
    val short = height < 500
    val scale = minOf(if (short) .82f else ((height - 350f) / 420f).coerceIn(.9f, 1f), (this.width / 388f).coerceAtLeast(.82f))
    val sliderScale = if (short) scale else (this.width / 356).coerceIn(.95f, 1.15f)
    val top = 34
    val bottom = if (short) 4 else 16
    val metadata = if (short) 48 else if (panel) 72 else 60
    val progress = if (short) 40 else (52 * sliderScale).roundToInt()
    val transport = if (short) 46 else 64
    val footer = if (short) 36 else 44
    val volume = if (short) 0 else (32 * sliderScale).roundToInt()
    val gap = if (short) 0 else 8
    val reserved = top + bottom + metadata + progress + transport + footer + volume + gap * 5
    val available = (height - reserved).coerceAtLeast(0f)
    val cover = minOf(this.width, available, (height - 420).coerceAtLeast(144f))
    val inlineCover = panel || cover < 80
    // The editor and scrollable playlist list share what remains below search.
    // 320 dp still fits the name, privacy toggle and at least one destination.
    val expandFavorites = available < 320
    val heightNeeded = reserved + if (panel) 112 else 0
}

internal fun useSplitPlayer(width: Float, height: Float) = width >= 1180 && height >= 450

/** Dp coordinates. Solve the cover and controls together, then distribute surplus. */
internal class SplitColumnPlan(width: Float, height: Float) {
    val half = ((width - 44) / 2).coerceAtLeast(0f)
    val content = (height - 53).coerceAtLeast(0f)
    val cover: Float
    // The same width as the artwork until it can no longer fit the desktop
    // device/volume controls and the three 44 dp panel buttons.
    val controls: Float
    val scale: Float
    val inset: Float
    val volume: Boolean
    val gapScale: Float
    val topPadding: Float

    init {
        val preferred = (.05f * width).coerceIn(24f, 72f)
        val minimum = minOf(preferred, maxOf(32f, width * .03f))
        fun gaps(show: Boolean) = if (show) 81f else 56f
        fun stack(s: Float, show: Boolean) = (172 + gaps(show) + if (show) 32 else 0) * s + 60
        fun extent(s: Float, show: Boolean): Float {
            val limit = content - stack(s, show)
            val initial = minOf(half - preferred * 2, limit)
            val growth = (limit - initial - 40).coerceAtLeast(0f)
            return minOf(half - minimum * 2, limit, initial + growth).coerceAtLeast(0f)
        }
        fun solve(show: Boolean): Float {
            var s = 1f
            repeat(8) { s = (extent(s, show) / 420).coerceIn(.9f, 1.2f) }
            return s
        }
        val initial = solve(true)
        volume = extent(initial, true) >= 260
        scale = if (volume) initial else solve(false)
        cover = extent(scale, volume)
        controls = maxOf(cover, minOf(half, 224f))
        inset = minOf(half * .5f, maxOf(minimum, (half - cover) * .5f))
        val surplus = (content - cover - stack(scale, volume)).coerceAtLeast(0f)
        val growth = minOf(surplus * .35f, gaps(volume) * scale * .5f)
        gapScale = scale + growth / gaps(volume)
        topPadding = (surplus - growth) * .5f
    }
}

// DesktopNowPlayingPresentation.dragEnded, using dp for all distances.
internal fun dismissPlayer(height: Float, translation: Float, predicted: Float) =
    translation > minOf(160f, height * .22f) || (translation > 24 && predicted > height * .4f)

// Components.swift PlayerSlider.fraction. The same point must drive input,
// thumb and fill, including the last half-stroke at either end of the rail.
internal fun railFraction(distance: Float, length: Float): Float? =
    if (length.isFinite() && length > 0 && distance.isFinite()) (distance / length).coerceIn(0f, 1f) else null

/** Screen readers hear percent steps. The drawn fill still uses the exact fraction. */
internal fun announcedRailPercent(fraction: Float) =
    if (fraction.isFinite()) (fraction.coerceIn(0f, 1f) * 100).roundToInt() else 0

internal fun railKeyTarget(key: Key, value: Float, step: Float): Float? = when (key) {
    Key.MoveHome -> 0f
    Key.MoveEnd -> 1f
    Key.DirectionUp, Key.DirectionRight -> (value + step).coerceIn(0f, 1f)
    Key.DirectionDown, Key.DirectionLeft -> (value - step).coerceIn(0f, 1f)
    else -> null
}

/** Thin scrubber with a larger hit region. Hold the drag preview until pointer up. */
@Composable
internal fun PlayerRail(
    fraction: () -> Float, modifier: Modifier, label: String, thickness: Float,
    enabled: Boolean, live: Boolean = false, immersive: Boolean = false, vertical: Boolean = false, capsule: Boolean = false,
    keyStep: Float = .04f, onPreview: (Float?) -> Unit = {}, commit: (Float) -> Unit,
) {
    var tracking by remember { mutableStateOf<Float?>(null) }
    var held by remember { mutableStateOf<Key?>(null) }
    var focused by remember { mutableStateOf(false) }
    val dragging by remember { derivedStateOf { tracking != null } }
    val apply by rememberUpdatedState(commit)
    val preview by rememberUpdatedState(onPreview)
    val tint = LocalContentColor.current
    // The playback clock is a drawing input. Keep it out of composition and
    // still expose the latest precise fraction to assistive technology.
    fun position() = (tracking ?: fraction()).coerceIn(0f, 1f)
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    fun reset() {
        held = null
        tracking = null
        preview(null)
    }
    // A held arrow previews repeated seek steps. Reload the decoder once on
    // release. Volume is inexpensive and follows each step as the user listens.
    val input = if (!enabled) Modifier else hand.hoverable(interaction)
        .onFocusChanged {
            focused = it.isFocused
            if (!focused && held != null) reset()
        }
        .onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyUp && held == event.key) {
                if (!live) tracking?.let(apply)
                reset()
                return@onPreviewKeyEvent true
            }
            if (event.type != KeyEventType.KeyDown || event.isCtrlPressed || event.isAltPressed ||
                event.isMetaPressed || event.isShiftPressed || tracking != null && held == null) return@onPreviewKeyEvent false
            val target = railKeyTarget(event.key, position(), keyStep) ?: return@onPreviewKeyEvent false
            held = event.key
            tracking = target
            preview(target)
            if (live) apply(target)
            true
        }.focusable().pointerInput(live, vertical) {
        fun fractionAt(point: Offset) = if (vertical) railFraction(size.height - point.y, size.height.toFloat())
            else railFraction(point.x, size.width.toFloat())
        try {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
                if (held != null) reset()
                down.consume()
                var point = down.position
                while (true) {
                    val value = fractionAt(point) ?: break
                    tracking = value
                    preview(value)
                    if (live) apply(value)
                    val move = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (move.isConsumed) break
                    point = move.position
                    move.consume()
                    if (!move.pressed) {
                        fractionAt(point)?.let(apply)
                        break
                    }
                }
                reset()
            }
        } finally {
            reset()
        }
    }
    val highlighted = hover || focused || dragging
    val rail by detailProgress(if (capsule && highlighted) 4f else thickness, 150)
    val pull by detailProgress(if (dragging && detailMotion) 1f else 0f, if (dragging) 85 else 160)
    val lens = if (enabled && highlighted && LocalGlassTier.current != GlassTier.Off &&
        LocalInputSession.current?.graphics?.glass?.reduceTransparency != true) remember { RailLens() } else null
    val currentFraction = rememberUpdatedState(fraction)
    val announced by remember {
        derivedStateOf {
            announcedRailPercent(tracking ?: currentFraction.value())
        }
    }
    // The clock is read while drawing. A layer keeps that 30 Hz invalidation
    // from repainting the glass blur or the fluid background behind this rail.
    Canvas(modifier.graphicsLayer { clip = false }.then(input).semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(announced / 100f, 0f..1f)
        if (enabled) setProgress {
            if (!it.isFinite()) false else { apply(it.coerceIn(0f, 1f)); true }
        } else disabled()
    }) {
        val position = position()
        val length = if (vertical) size.height else size.width
        val stroke = rail.dp.toPx().coerceAtMost(length)
        if (stroke <= 0f) return@Canvas
        fun segment(extent: Float, color: Color) {
            val start = if (vertical) Offset(center.x - stroke / 2, length - extent) else Offset(0f, center.y - stroke / 2)
            val dimensions = if (vertical) Size(stroke, extent) else Size(extent, stroke)
            drawRoundRect(color, start, dimensions, CornerRadius(stroke / 2))
        }
        segment(length, tint.copy(alpha = if (!enabled) .06f else if (capsule) .14f else if (immersive) .25f else .2f))
        val filled = position * length
        if (filled > 0f) segment(filled, tint.copy(alpha = if (immersive || highlighted) 1f else .77f))
        if (enabled && highlighted && (!capsule || focused || dragging && lens != null)) {
            val point = if (vertical) Offset(center.x, length - filled) else Offset(filled, center.y)
            val r = if (capsule) 4.dp.toPx() else (5.5f + pull).dp.toPx()
            if (lens != null) lens.draw(this, point, r, pull, vertical)
            else {
                drawCircle(Color.Black.copy(.2f), r + .7.dp.toPx(), point + Offset(0f, 1.dp.toPx()))
                drawCircle(if (capsule) tint else Color.White, r, point)
            }
        }
    }
}

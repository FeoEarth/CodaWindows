// SPDX-License-Identifier: AGPL-3.0-or-later
// Ported from Coda 0.1.7 CoverFlowView.swift, CoverFlowFlip.swift, and CoverFlowPlayback.swift.
// FeoEarth/CodaAndroid. Desktop viewport and Skia camera distance adaptation.
package coda.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

@Immutable
internal data class CoverFlowGeometry(
    val widthPx: Float,
    val heightPx: Float,
    val density: Float = 1f,
    val leftInsetPx: Float = 0f,
    val rightInsetPx: Float = 0f,
) {
    val contentWidthPx: Float = max(0f, widthPx - leftInsetPx - rightInsetPx)
    val side: Float = min(
        min(400f * density, contentWidthPx),
        max(60f * density, min(heightPx * 0.66f, contentWidthPx * 0.46f)),
    )
    val centerX: Float = leftInsetPx + contentWidthPx / 2f
    val centerOffsetX: Float = centerX - widthPx / 2f
    val centerY: Float = max(side / 2f + 8f * density, heightPx * 0.46f)
    val reach: Int = if (side <= 0f) 2 else {
        val slots = (contentWidthPx / 2f / side - FIRST_GAP) / STEP
        max(2, ceil(slots).toInt() + 2)
    }
    val cardHeight: Float get() = side + density + side * REFLECTION_RATIO
    val pivotY: Float get() = (side / 2f) / cardHeight

    /** The finger's horizontal travel (in px) that moves the row by one cover. */
    val dragStep: Float get() = max(1f, side * 0.42f)

    /** Horizontal offset from [centerX] for a cover at signed slot [distance] from center. */
    fun x(distance: Float): Float {
        val near = distance.coerceIn(-1f, 1f)
        return (near * FIRST_GAP + (distance - near) * STEP) * side
    }

    /** Floor-colored shade opacity applied to side covers as they recede. */
    fun dimming(distance: Float): Float {
        val d = abs(distance)
        return min(0.6f, min(1f, d) * 0.16f + max(0f, d - 1f) * 0.05f)
    }

    /** How far a flip pushes the neighbours of the centered cover aside. */
    fun spread(distance: Float, flip: Float): Float =
        distance.coerceIn(-1f, 1f) * abs(flip) * side * 0.7f

    /**
     * 3D pose of a cover at [distance] slots from center, with optional [flip] progress
     * (`±1` is edge-on, `±2` is its back face).
     *
     * Skiko RenderNode projects at 72 pixels per camera unit. The slot size
     * already includes display density. Preserve the same skew at every DPI.
     */
    fun pose(distance: Float, flip: Float = 0f): CoverFlowPose {
        val near = distance.coerceIn(-1f, 1f)
        val centered = 1f - abs(near)
        val lift = 1f + 0.12f * abs(sin(flip * PI / 2.0)).toFloat() * centered
        val scale = (1f - abs(near) * (1f - SIDE_SCALE)) * lift
        val rotationY = (flip * centered) * 90f - near * SIDE_ANGLE
        val cameraDistance = max(1f, side / (72f * PERSPECTIVE))
        return CoverFlowPose(
            rotationY = rotationY,
            scale = scale,
            cameraDistance = cameraDistance,
        )
    }

    /** Inclusive index range of covers worth composing and drawing around [position]. */
    fun visibleRange(position: Float, count: Int): IntRange {
        if (count <= 0) return IntRange.EMPTY
        val middle = position.roundToInt().coerceIn(0, count - 1)
        val start = max(0, middle - reach)
        val end = min(count - 1, middle + reach)
        return start..end
    }

    companion object {
        const val REFLECTION_RATIO = 0.42f
        const val SIDE_ANGLE = 66f
        const val SIDE_SCALE = 0.9f
        const val FIRST_GAP = 0.62f
        const val STEP = 0.25f
        const val PERSPECTIVE = 0.24f

        fun forViewport(
            widthPx: Float,
            heightPx: Float,
            bottomInsetPx: Float,
            density: Float = 1f,
            leftInsetPx: Float = 0f,
            rightInsetPx: Float = 0f,
        ) = CoverFlowGeometry(
            widthPx = widthPx,
            heightPx = max(1f, heightPx - bottomInsetPx),
            density = density,
            leftInsetPx = leftInsetPx,
            rightInsetPx = rightInsetPx,
        )
    }
}

@Immutable
internal data class CoverFlowPose(
    val rotationY: Float,
    val scale: Float,
    val cameraDistance: Float,
)

/**
 * Shared floor shading and caption ink tokens (`CoverFlowReflection` & `CoverFlowCaption`).
 */
internal object CoverFlowReflection {
    val stops: List<Pair<Float, Float>> = listOf(
        0.0f to 0.55f,
        0.55f to 0.90f,
        1.0f to 1.0f,
    )

    fun floorColor(dark: Boolean): Color = if (dark) Color.Black else Color.White

    fun placeholderColor(dark: Boolean): Color = if (dark) Color(0xFF242424) else Color(0xFFE0E0E0)

    fun titleColor(dark: Boolean): Color = if (dark) Color.White else Color.Black

    fun subtitleColor(dark: Boolean): Color = if (dark) Color(0xFFA6A6A6) else Color(0xFF666666)

    fun placeholderIconColor(dark: Boolean): Color =
        (if (dark) Color.White else Color.Black).copy(alpha = 0.25f)
}

/**
 * Hysteresis detector telling when a cover passes center (`CoverFlowTicker` in `CoverFlowView.swift`).
 * Prevents repeated haptic clicks when a finger rests between two covers.
 */
internal class CoverFlowTicker(initialIndex: Int = 0) {
    var index: Int = initialIndex

    fun passes(position: Float, count: Int): Boolean {
        if (count <= 0 || abs(position - index.toFloat()) <= 0.55f) return false
        val next = position.roundToInt().coerceIn(0, count - 1)
        if (next == index) return false
        index = next
        return true
    }
}

/**
 * Critically damped spring & rubber-band physics from `CoverFlowView.swift` and
 * asymmetric flip easing from `CoverFlowFlip.swift`.
 */
internal object CoverFlowPhysics {
    const val RUBBER_BAND_FACTOR = 0.25f
    const val COAST_LOOKAHEAD_SECONDS = 0.22f
    const val HAPTIC_MIN_INTERVAL_MS = 35L

    /** Past either end of the row, the covers follow reluctantly (`0.25x`). */
    fun rubberBand(next: Float, count: Int): Float {
        val last = max(0, count - 1).toFloat()
        val bounded = next.coerceIn(0f, last)
        return bounded + (next - bounded) * RUBBER_BAND_FACTOR
    }

    /** Target slot index reached by coasting from [from] at [velocitySlotsPerSec]. */
    fun settleTarget(from: Float, velocitySlotsPerSec: Float, count: Int): Float {
        val last = max(0, count - 1).toFloat()
        return (from + velocitySlotsPerSec * COAST_LOOKAHEAD_SECONDS).roundToInt().toFloat().coerceIn(0f, last)
    }

    /**
     * Critically damped spring natural frequency: slower (`7 rad/s`) for long jumps (`> 4` covers),
     * snappier (`10 rad/s`) for nearby covers.
     */
    fun springStiffness(distance: Float): Float {
        val frequency = if (abs(distance) > 4f) 7f else 10f
        return frequency * frequency
    }

    /** Clamped initial velocity for a critically damped spring so it never overshoots. */
    fun clampedInitialVelocity(velocitySlotsPerSec: Float, distance: Float): Float {
        if (distance == 0f) return 0f
        val frequency = if (abs(distance) > 4f) 7f else 10f
        val limit = frequency * abs(distance)
        return velocitySlotsPerSec.coerceIn(-limit, limit)
    }

    /**
     * Flip easing from `CoverFlowFlip.swift`:
     * leaves quickly and comes to rest slowly, without pausing edge-on.
     */
    fun flipEased(t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        return if (clamped < 0.4f) {
            0.5f * (clamped / 0.4f).pow(1.7f)
        } else {
            1f - 0.5f * ((1f - clamped) / 0.6f).pow(2.55f)
        }
    }
}

// Pairwise depth order changes only at midpoints of integer slots. At a tie the
// later slot is drawn on top, so the entire half-open interval has the same order.
internal fun coverDepthAnchor(position: Float): Float = kotlin.math.floor(position * 2f) * .5f + .25f

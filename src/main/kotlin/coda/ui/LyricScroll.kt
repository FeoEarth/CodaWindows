// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Coda v0.1.7 DesktopLyricScrollTransition.swift and MeloX
// DesktopLyricsScrollView at 09713edb847a. See licenses/MeloX.md.
package coda.ui

import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import coda.lyrics.LyricLine
import coda.lyrics.hasMeasuredTiming
import kotlin.math.PI
import kotlin.math.abs
import kotlinx.coroutines.delay

// Enlarge only the list. The outer viewport clips drawing and pointer input.
internal fun Modifier.lyricOverscan(extra: Int) = if (extra == 0) this else layout { child, bounds ->
    val list = child.measure(Constraints.fixed(bounds.maxWidth, bounds.maxHeight + extra))
    layout(bounds.maxWidth, bounds.maxHeight) { list.place(0, -extra) }
}

internal fun timedWordGap(from: LyricLine, to: LyricLine): Double? {
    if (!from.hasMeasuredTiming || !to.hasMeasuredTiming) return null
    val duration = from.duration?.takeIf { it >= 0 } ?: return null
    return (to.time.toDouble() - from.time - duration) / 1000.0
}

internal class LyricSpring(gap: Double?, val reverse: Boolean, lastSlot: Int, remaining: Double?) {
    private val progress = (((gap ?: 0.0) - .20) / .55).coerceIn(0.0, 1.0)
    private val frequency = 2 * PI / (.48 + progress * .27)
    val stiffness = if (gap == null) 100f else (frequency * frequency).toFloat()
    private val spring = FloatSpringSpec(if (gap == null) .9f else (.90 - progress * .12).toFloat(), stiffness, .001f)
    private val settling = spring.getDurationNanos(0f, 1f, 0f)
    private val step = if (reverse) 25_000_000L else 50_000_000L
    private val full = settling + delayFor(lastSlot)
    val duration = if (remaining == null) full else minOf(full, (remaining * 800_000_000).toLong().coerceAtLeast(0))
    private val speed = full.toDouble() / duration.coerceAtLeast(1)

    fun delayFor(slot: Int) = (slot - 1).coerceAtLeast(0) * step

    fun fraction(slot: Int, elapsed: Long): Float {
        if (elapsed >= duration) return 0f
        val time = (elapsed * speed).toLong() - delayFor(slot)
        if (time <= 0L) return 1f
        return if (time >= settling) 0f else 1f - spring.getValueFromNanos(time, 0f, 1f, 0f)
    }
}

// Only the currently mounted rows have offsets. Each new line transition starts
// from the last painted positions, including an interrupted previous spring.
internal class LyricScroll {
    private class Movement(val first: Int, val origin: Int, val offsets: FloatArray, val spring: LyricSpring)
    private var motion by mutableStateOf<Movement?>(null)
    private var elapsed by mutableLongStateOf(0)
    private var followed = -1
    val moving get() = motion != null

    fun offset(index: Int): Float {
        val m = motion ?: return 0f
        val distance = m.offsets.getOrNull(index - m.first) ?: return 0f
        if (distance == 0f) return 0f
        val slot = if (m.spring.reverse) m.origin - index else index - m.origin
        return distance * m.spring.fraction(slot, elapsed)
    }

    fun stop() {
        motion = null
        followed = -1
    }

    suspend fun follow(state: LazyListState, lines: List<LyricLine>, index: Int, extra: Int, anchor: Float,
                       remaining: Double?, software: Boolean) {
        val previous = followed
        followed = index
        fun delta(): Float? {
            val info = state.layoutInfo
            val row = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return null
            return lyricScrollDelta(info.viewportSize.height - extra, info.beforeContentPadding - extra,
                row.offset, row.size, anchor)
        }
        val height = state.layoutInfo.viewportSize.height - extra
        val distance = delta()
        if (distance == null || previous !in lines.indices || previous == index || abs(distance) >= height * .75f) {
            motion = null
            if (distance == null) state.scrollToItem(index)
            delta()?.takeIf { abs(it) >= 1f }?.let { state.scrollBy(it) }
            return
        }
        if (abs(distance) < 1f) {
            motion = null
            return
        }
        val before = state.layoutInfo
        val initial = before.visibleItemsInfo.associate {
            it.index to (it.offset + before.beforeContentPadding - extra + offset(it.index))
        }
        val moved = state.scrollBy(distance)
        val layout = state.layoutInfo
        val rows = layout.visibleItemsInfo
        if (rows.isEmpty()) { motion = null; return }
        val first = rows.first().index
        val offsets = FloatArray(rows.last().index - first + 1)
        var low = Int.MAX_VALUE
        var high = -1
        for (row in rows) {
            val y = row.offset + layout.beforeContentPadding - extra
            val start = initial[row.index] ?: (y + moved)
            if (minOf(start, y.toFloat()) >= height || maxOf(start, y.toFloat()) + row.size <= 0) continue
            offsets[row.index - first] = start - y
            low = minOf(low, row.index)
            high = maxOf(high, row.index)
        }
        if (high < low) { motion = null; return }
        val reverse = moved < 0
        val origin = previous.takeIf { it in low..high } ?: if (reverse) high else low
        val spring = LyricSpring(timedWordGap(lines[previous], lines[index]), reverse,
            if (reverse) origin - low else high - origin, remaining)
        elapsed = 0
        motion = Movement(first, origin, offsets, spring)
        val start = if (software) System.nanoTime() else withFrameNanos { it }
        while (elapsed < spring.duration) {
            val now = if (software) {
                delay(24)
                System.nanoTime()
            } else withFrameNanos { it }
            elapsed = now - start
        }
        motion = null
    }
}

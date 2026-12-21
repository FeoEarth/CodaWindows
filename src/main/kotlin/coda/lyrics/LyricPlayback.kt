// SPDX-License-Identifier: GPL-3.0-only
// Timeline and clock adapted from Coda's LyricsCursor, LyricPlaybackTimeline and LyricPlaybackClock.
// See licenses/MeloX.md.
// Ported to Coda Windows from FeoEarth/CodaAndroid, 2026.
package coda.lyrics

import java.util.TreeSet
import kotlin.math.abs

internal data class LyricPlaybackClock(
    val revision: Int = 0,
    val rate: Double = 0.0,
    private val anchor: Double = 0.0,
    private val sampledAt: Long = 0L,
    private val duration: Double = 0.0,
    val resource: String? = null,
    private val correction: Double = 0.0,
) {
    fun position(atNanos: Long): Double {
        val elapsed = elapsed(atNanos) * rate
        // Absorb a delayed position report gradually, including through a display rotation.
        // At most 30% correction per media second keeps the projected clock increasing.
        val adjustment = if (correction == 0.0) 0.0 else
            correction * (1.0 - elapsed * .30 / abs(correction)).coerceIn(0.0, 1.0)
        val projected = anchor + elapsed + adjustment
        return if (duration > 0) projected.coerceAtMost(duration) else projected
    }

    fun atEnd(atNanos: Long) = duration > 0 && position(atNanos) >= duration

    fun resample(
        position: Double, rate: Double, duration: Double, atNanos: Long, discontinuity: Boolean,
        resource: String? = this.resource,
    ): LyricPlaybackClock {
        // Position is always relative to this source, including a handoff into an already-running deck.
        if (!position.isFinite() || atNanos < sampledAt) return this
        val jump = discontinuity || resource != this.resource
        val nextRate = rate.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val projected = this.position(atNanos)
        val drift = position - projected
        // Slew the small reporting jitter. A real seek (even a short one) must replace the anchor.
        val continuous = !jump && nextRate > 0 && nextRate == this.rate && !atEnd(atNanos)
        val corrected = if (continuous && abs(drift) < .12) {
            projected + maxOf(drift * .08, -elapsed(atNanos) * this.rate * .5)
        } else position
        val nextAnchor = corrected.coerceAtLeast(0.0)
        val nextDuration = duration.takeIf(Double::isFinite) ?: 0.0
        if (!jump && nextRate == 0.0 && this.rate == 0.0 &&
            nextAnchor == this.anchor && nextDuration == this.duration) {
            return this
        }
        return LyricPlaybackClock(
            if (jump) revision + 1 else revision, nextRate, nextAnchor,
            atNanos, nextDuration, resource,
            if (continuous && abs(drift) in .12.. .35) -drift else 0.0,
        )
    }

    private fun elapsed(atNanos: Long): Double = (atNanos - sampledAt).coerceAtLeast(0) / 1e9
}

internal data class LyricPlaybackPosition(
    val focus: Int = -1,
    val active: Set<Int> = emptySet(),
    val nextTransition: Double? = null,
)

/** Precompute the line-change boundaries. A display frame only searches the resulting timeline. */
internal class LyricPlaybackTimeline(private val lines: List<LyricLine>) {
    val advance = if (lines.any { !it.isInterlude && it.hasRenderableTiming }) 0.0 else .2
    private val times: DoubleArray
    private val positions: List<LyricPlaybackPosition>
    private val beforeStart: LyricPlaybackPosition
    private val nextFocus: IntArray

    init {
        val built = lyricBoundaries.use(lines.size) { work ->
            val times = work.prepare(lines)
            times to positionsAt(times, work)
        }
        times = built.first
        positions = built.second
        beforeStart = LyricPlaybackPosition(nextTransition = times.firstOrNull())
        // An overlapping phrase can return focus at its end, or join without moving the list.
        nextFocus = IntArray(times.size) { times.size }
        for (step in times.lastIndex - 1 downTo 0) {
            nextFocus[step] = if (positions[step].focus == positions[step + 1].focus) nextFocus[step + 1] else step + 1
        }
    }

    private fun positionsAt(times: DoubleArray, work: LyricBoundaries): List<LyricPlaybackPosition> {
        val active = TreeSet<Int>()
        val owners = work.owners
        var untimed = 0
        var latest = -1
        fun primary(index: Int) = !lines[index].background && lines[index].agent?.flipped != true
        return List(times.size) { step ->
            work.leave(step) { active.remove(it) }
            if (work.startsPhrase[step]) {
                for (i in 0 until untimed) active.remove(work.untimed[i])
                untimed = 0
            }
            // Evaluate all simultaneous primary entries before assigning a secondary owner.
            work.enter(step) { index ->
                latest = index
                active.add(index)
                if ((lines[index].duration ?: 0L) <= 0L) work.untimed[untimed++] = index
            }
            // Keep a single chronological order even when one simultaneous voice is line-synced.
            // Bound overlapping provider cues to avoid quadratic storage for malformed lyrics.
            val selection = when {
                active.isEmpty() -> setOf(latest)
                active.size == 1 -> setOf(active.first())
                active.size > 32 -> active.descendingSet().take(32).asReversed().toSet()
                else -> active.toSet()
            }
            val lead = selection.lastOrNull(::primary)
            val foreground = selection.lastOrNull { !lines[it].background }
            work.enter(step) { index ->
                if (primary(index)) return@enter
                val previous = selection.lastOrNull { it < index && !lines[it].background }
                owners[index] = lead ?: previous?.let { owners[it] } ?: index
            }
            // A backing line may precede its simultaneous flipped soloist in provider order.
            if (foreground != null) work.enter(step) { index ->
                if (lines[index].background) owners[index] = lead ?: owners[foreground]
            }
            val focus = lead ?: owners[foreground ?: selection.last()]
            LyricPlaybackPosition(focus, selection, times.getOrNull(step + 1))
        }
    }

    private fun stepAt(time: Double): Int {
        // Adding the line lead or a user offset can round an exact millisecond just below its boundary.
        val boundary = times.binarySearch(time + advance + 1e-9)
        return if (boundary >= 0) boundary else -boundary - 2
    }

    fun position(time: Double): LyricPlaybackPosition = positions.getOrElse(stepAt(time)) { beforeStart }

    fun timeUntilFollowingLine(index: Int, time: Double, rate: Double): Double? {
        if (rate <= 0 || !rate.isFinite() || !time.isFinite()) return null
        val step = stepAt(time)
        if (positions.getOrNull(step)?.focus != index) return 0.0
        return times.getOrNull(nextFocus[step])?.let { ((it - time - advance) / rate).coerceAtLeast(0.0) }
    }

    fun timedWordGap(previous: Int, target: Int): Double? {
        val from = lines.getOrNull(previous) ?: return null
        val to = lines.getOrNull(target) ?: return null
        val duration = from.duration?.takeIf { it > 0 } ?: return null
        if ((to.duration ?: 0) <= 0 || !from.hasPlayableWordTiming || !to.hasPlayableWordTiming ||
            from.isInterlude || to.isInterlude) return null
        return to.time / 1000.0 - (from.time.toDouble() + duration) / 1000.0
    }
}

/** Display-only, bounded silence. Never add generated rows to a provider document or cache. */
internal fun lyricDisplayRows(lines: List<LyricLine>): List<LyricLine> {
    var lastEnd = 0L
    var rows: MutableList<LyricLine>? = null
    for ((index, line) in lines.withIndex()) {
        val gap = line.time - lastEnd
        if (gap in 5_000..120_000 && index > 0 && !line.isInterlude && !line.background &&
            lines[index - 1].hasPlayableWordTiming && !lines[index - 1].isInterlude &&
            lines[index - 1].syllables.all { it.timing != LyricTimingOrigin.Inferred }) {
            if (rows == null) rows = lines.take(index).toMutableList()
            rows += LyricLine(lastEnd, "… … …", duration = gap,
                syllables = listOf(LyricSyllable(lastEnd, gap, "… … …", LyricTimingOrigin.Interlude)))
        }
        rows?.add(line)
        lastEnd = maxOf(lastEnd, line.time + (line.duration ?: 0))
    }
    return rows ?: lines
}

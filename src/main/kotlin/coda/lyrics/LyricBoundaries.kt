// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

internal val lyricBoundaries = LyricBoundaryPool()

// The only reusable objects are private builders. Published rows, positions
// and sets are immutable and can outlive a track change on another window.
internal class LyricBoundaryPool {
    private val free = ArrayDeque<LyricBoundaries>(2)
    private var generation = 0L

    fun <T> use(count: Int, build: (LyricBoundaries) -> T): T {
        if (count !in 1..2048) return build(LyricBoundaries(count))
        val epoch: Long
        val cached = synchronized(free) {
            epoch = generation
            val i = free.indexOfFirst { it.capacity >= count }
            if (i < 0) null else free.removeAt(i)
        }
        val scratch = cached ?: LyricBoundaries(Integer.highestOneBit(maxOf(64, count) - 1) * 2)
        return try { build(scratch) } finally {
            synchronized(free) {
                if (generation == epoch) {
                    // Keep the smallest fit first. Two short songs must not
                    // force a new set of arrays for every later long song.
                    if (free.size == 2 && free.first().capacity < scratch.capacity) free.removeFirst()
                    if (free.size < 2) {
                        if (free.isEmpty() || free.first().capacity <= scratch.capacity) free.addLast(scratch)
                        else free.addFirst(scratch)
                    }
                }
            }
        }
    }

    fun clear() = synchronized(free) {
        generation++
        free.clear()
    }
}

// Store timestamps and indices only. The builder never holds a reference
// to a song, a lyric string or a provider document between uses.
internal class LyricBoundaries(val capacity: Int) {
    private val timestamps = DoubleArray(capacity * 2)
    private val entering = IntArray(capacity * 2)
    private val leaving = IntArray(capacity * 2)
    private val nextIn = IntArray(capacity)
    private val nextOut = IntArray(capacity)
    val startsPhrase = BooleanArray(capacity * 2)
    val owners = IntArray(capacity)
    val untimed = IntArray(capacity)

    fun prepare(lines: List<LyricLine>): DoubleArray {
        var size = 0
        for (line in lines) {
            timestamps[size++] = line.time / 1000.0
            val duration = line.duration ?: 0L
            if (duration > 0) timestamps[size++] = (line.time.toDouble() + duration) / 1000.0
        }
        timestamps.sort(0, size)
        var steps = 0
        for (i in 0 until size) {
            if (steps == 0 || timestamps[i] != timestamps[steps - 1]) timestamps[steps++] = timestamps[i]
        }
        val times = timestamps.copyOf(steps)
        entering.fill(-1, 0, steps)
        leaving.fill(-1, 0, steps)
        startsPhrase.fill(false, 0, steps)
        // Prepending in reverse preserves provider order for simultaneous
        // events, including background voices preceding the soloist.
        for (i in lines.indices.reversed()) {
            val line = lines[i]
            owners[i] = i
            val start = times.binarySearch(line.time / 1000.0)
            nextIn[i] = entering[start]
            entering[start] = i
            if (!line.background) startsPhrase[start] = true
            val duration = line.duration ?: 0L
            if (duration > 0) {
                val end = times.binarySearch((line.time.toDouble() + duration) / 1000.0)
                nextOut[i] = leaving[end]
                leaving[end] = i
            }
        }
        return times
    }

    inline fun enter(step: Int, visit: (Int) -> Unit) {
        var index = entering[step]
        while (index >= 0) {
            visit(index)
            index = nextIn[index]
        }
    }

    inline fun leave(step: Int, visit: (Int) -> Unit) {
        var index = leaving[step]
        while (index >= 0) {
            visit(index)
            index = nextOut[index]
        }
    }
}

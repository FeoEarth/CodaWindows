// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

private const val MIB = 1024L * 1024
internal const val BACKGROUND_BYTES = 150_000_000L
// Allow 8 MiB for Coda.exe plus 4 MiB for variation between samples.
private const val USABLE = BACKGROUND_BYTES - 12 * MIB
private const val MAIN_FLOOR = 68 * MIB
private const val STEP = 4 * MIB
private const val HOST = 8 * MIB
private const val DECODER = 12 * MIB

// A decoder may not have finished loading when it is registered. Account
// for its hidden console as well. Don't oscillate when a track is replaced.
internal fun decoderReservation(resident: Long?) = maxOf(resident ?: 0L, DECODER) + HOST

// Reserve room for the launcher, console hosts and fluctuations between samples.
// Round down in 4 MiB steps. Do not starve audio buffers when several workers
// are busy. This is a resident memory target, never a limit on allocations.
internal fun backgroundAllowance(children: Long, useHeadroom: Boolean = false): Long {
    // A lone decoder normally leaves room for a second one. Under pressure,
    // lend those pages to playback only until the next child needs them.
    val reserve = if (useHeadroom) DECODER + HOST else DECODER * 2 + HOST
    val available = USABLE - maxOf(children, reserve)
    return (available / STEP * STEP).coerceAtLeast(MAIN_FLOOR)
}

// A normal plugin and an LX source can both stay live. Share the remaining
// space without restricting FFmpeg or imposing a heap cap on script requests.
internal fun workerAllowance(decoders: Long, workers: Int): Long {
    if (workers <= 0) return 0
    val remaining = USABLE - MAIN_FLOOR - decoders
    return (remaining / workers / STEP * STEP).coerceIn(16 * MIB, 40 * MIB)
}

internal data class WorkingSet(val minimum: Long, val maximum: Long, val hardMaximum: Boolean)

internal data class ResidentSample(val bytes: Long, val faults: Long)

// Windows counts both soft and disk-backed faults. A short burst on each
// track change is normal. Sample independently of those changes, requiring
// four continuous seconds of pressure. Don't count a long sleep as pressure.
internal class PagingPressure {
    private var prior: ResidentSample? = null
    private var priorMaximum = 0L
    private var time = 0L
    private var busyNanos = 0L
    var high = false
        private set

    fun sustained(sample: ResidentSample?, maximum: Long, now: Long): Boolean {
        // A new maximum moves pages by itself. Do not carry an earlier burst
        // across a rebalance or count the adjustment as demand paging.
        if (maximum != priorMaximum) {
            priorMaximum = maximum
            prior = null
        }
        val previous = prior
        val elapsed = now - time
        if (previous != null && elapsed in 0L until 900_000_000L) return false
        prior = sample
        time = now
        // PageFaultCount is an unsigned DWORD and may wrap.
        high = previous != null && sample != null && elapsed > 0 &&
            sample.bytes >= maximum - 4 * MIB &&
            ((sample.faults - previous.faults) and 0xffffffffL) >= 2048 * (elapsed / 1e9)
        busyNanos = if (high) busyNanos + elapsed.coerceAtMost(2_000_000_000L) else 0L
        return busyNanos >= 4_000_000_000L
    }
}

internal interface WorkingSetControl {
    fun read(): WorkingSet?
    fun write(value: WorkingSet): Boolean
    fun resident(): ResidentSample? = null
}

/** Owned by one continuous minimize. Never override a pre-existing hard limit. */
internal class BackgroundMemory(private val control: WorkingSetControl) {
    private val original = control.read()
    private var applied: WorkingSet? = null
    private val pressure = PagingPressure()
    private var borrowedAt: Long? = null
    private var recoveryStep = 0L
    var available = original?.hardMaximum == false
        private set
    val paging get() = available && pressure.high

    // Once released, keep sampling the fault rate without a proximity test.
    // A still-busy process must not be tightened just because a timer expired.
    fun underPressure(now: Long = System.nanoTime()): Boolean {
        if (!available) return false
        val sustained = pressure.sustained(control.resident(), applied?.maximum ?: 0L, now)
        if (paging && borrowedAt != null) borrowedAt = now
        return sustained
    }

    fun update(children: Long, steps: Int = 0, now: Long = System.nanoTime()): Boolean {
        val target = backgroundAllowance(children)
        val borrowed = borrowedAt?.let { since ->
            // Repay the temporary decoder loan in 4 MiB steps after quiet paging.
            val quietSeconds = (now - since) / 1_000_000_000L
            val repaid = if (quietSeconds < 30) 0L else (1 + (quietSeconds - 30) / 5) * STEP
            val extra = (backgroundAllowance(children, true) - target - repaid).coerceAtLeast(0L)
            if (extra == 0L) borrowedAt = null
            extra
        } ?: 0L
        return applyMaximum(target + borrowed, steps)
    }

    fun useHeadroom(children: Long, now: Long = System.nanoTime()): Boolean {
        val current = applied ?: return false
        val larger = backgroundAllowance(children, useHeadroom = true)
        if (larger <= current.maximum || !applyMaximum(larger)) return false
        borrowedAt = now
        return true
    }

    // A rejected worker should not disable budgets for its siblings. After
    // a refusal only restoration remains permitted for this process.
    fun updateWorker(maximum: Long, steps: Int): Boolean {
        if (!available) return false
        if (applyMaximum(maximum, steps)) return true
        available = false
        return false
    }

    fun applyMaximum(maximum: Long, steps: Int = 0): Boolean {
        val initial = original ?: return false
        if (initial.hardMaximum || maximum <= initial.minimum) return false
        // Start near the resident size, then lower the cap in four stages.
        // Keep a little spare room even when the process already fits.
        if (steps > 0 && applied == null) {
            val excess = (control.resident()?.bytes ?: maximum) - maximum
            val minimumStep = if (maximum >= MAIN_FLOOR) 8 * MIB else 2 * MIB
            recoveryStep = maxOf(minimumStep, (excess + steps * MIB - 1) / (steps * MIB) * MIB)
        }
        val next = initial.copy(maximum = maximum + steps * recoveryStep, hardMaximum = true)
        // Respect policy changes made by the system or another controller.
        if (control.read() != (applied ?: initial)) return false
        if (applied == next) return true
        if (!control.write(next)) return false
        // An API can report success while ignoring the new quota. Keep the
        // prior limit for restoration if a rebalance had no effect.
        val actual = control.read()
        if (actual != null && actual != next) return false
        // If readback failed we still owe the process a restore on exit.
        applied = next
        return actual != null
    }

    fun restore(): Boolean {
        val previous = original ?: return true
        val current = applied ?: return true
        val actual = control.read()
        if (actual == null || actual == current) {
            val restored = control.write(previous)
            val after = control.read()
            // If the old soft size was rejected or ignored, release the hard
            // maximum without changing a limit imposed by another controller.
            if (after == current || !restored && after == null) {
                if (!control.write(current.copy(hardMaximum = false)) || control.read() == current) return false
            }
        }
        applied = null
        borrowedAt = null
        recoveryStep = 0L
        return true
    }
}

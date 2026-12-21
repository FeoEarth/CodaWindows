// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.management.HotSpotDiagnosticMXBean
import com.sun.management.VMOption
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import kotlinx.coroutines.delay

private const val MIB = 1024L * 1024

// Leave room for the next decode, track change and a copying collection.
// A large library's live set can exceed the nominal budget on its own.
internal enum class HeapBudget(val minimumFree: Long, val maximumFree: Long, private val floor: Int, private val reserve: Int) {
    VisibleIdle(9, 18, 112, 32),
    Playing(6, 14, 72, 24),
    Paused(4, 10, 48, 12),
    BusyPressure(5, 12, 64, 20),
    IdlePressure(3, 8, 40, 8);

    fun target(live: Long, maximum: Long): Long {
        val step = 8 * MIB
        val needed = live + maxOf(reserve * MIB, live / 4)
        return maxOf(floor * MIB, (needed + step - 1) / step * step).coerceAtMost(maximum)
    }

    companion object {
        fun select(visible: Boolean, playing: Boolean, pressure: Boolean) = when {
            pressure && playing -> BusyPressure
            pressure -> IdlePressure
            visible -> VisibleIdle
            playing -> Playing
            else -> Paused
        }
    }
}

internal interface VmSettings {
    val concurrentPeriodicGc: Boolean get() = false
    fun read(name: String): Long?
    fun write(name: String, value: Long): Boolean
}

private class HotSpotSettings(private val bean: HotSpotDiagnosticMXBean) : VmSettings {
    override val concurrentPeriodicGc = try {
        bean.getVMOption("UseG1GC").value == "true" &&
            bean.getVMOption("G1PeriodicGCInvokesConcurrent").value == "true" &&
            bean.getVMOption("DisableExplicitGC").value == "false" &&
            bean.getVMOption("G1PeriodicGCInterval").origin.let {
                it == VMOption.Origin.DEFAULT || it == VMOption.Origin.MANAGEMENT
            }
    } catch (_: RuntimeException) { false }

    override fun read(name: String) = try {
        bean.getVMOption(name).takeIf { it.isWriteable }?.value?.toLongOrNull()
    } catch (_: RuntimeException) { null }

    override fun write(name: String, value: Long) = try {
        bean.setVMOption(name, value.toString())
        true
    } catch (_: RuntimeException) { false }
}

// MaxHeapSize is immutable. G1 uses the free ratios when resizing, and
// does not enforce SoftMaxHeapSize on JDK 21. Also enforce the budget on
// optional caches, even if the VM exposes no writable options.
internal class HeapTuning(private val vm: VmSettings?) {
    private inner class Setting(private val name: String) {
        val initial = vm?.read(name)
        var current = initial
            private set

        fun set(desired: Long?): Boolean {
            val value = desired ?: initial
            if (value == current) return true
            if (vm == null || value == null || vm.read(name) != current || !vm.write(name, value)) return false
            current = value
            return true
        }
    }
    private val soft = Setting("SoftMaxHeapSize")
    private val min = Setting("MinHeapFreeRatio")
    private val max = Setting("MaxHeapFreeRatio")
    private val periodic = if (vm?.concurrentPeriodicGc == true)
        Setting("G1PeriodicGCInterval").takeIf { it.initial == 0L } else null

    fun ceiling(budget: HeapBudget, live: Long, maximum: Long) =
        budget.target(live, minOf(maximum, soft.initial ?: maximum))

    // Young collections alone can leave the large startup heap committed.
    // Only allow G1 to check for an idle concurrent cycle if that heap is
    // substantially larger than the last set of survivors.
    fun canShrink(live: Long, committed: Long) = periodic != null && live > 0 &&
        committed - live >= maxOf(12 * MIB, live / 3)

    // G1 polls for idle time even when its interval starts at zero. Give it
    // one chance to notice 4 seconds without a collection. Keep the window
    // shorter than that interval and disarm it even on coroutine cancellation.
    suspend fun checkIdle(ready: () -> Boolean): Boolean {
        val interval = periodic ?: return false
        if (!ready() || !interval.set(4_000L)) return false
        val restored: Boolean
        try {
            val started = System.nanoTime()
            do {
                delay(200)
            } while (ready() && System.nanoTime() - started < 1_200_000_000L)
        } finally { restored = interval.set(null) }
        return restored
    }

    fun apply(budget: HeapBudget?, target: Long = 0): Boolean {
        val reset = periodic?.set(null) != false
        val softOk = soft.set(if (budget == null) null else soft.initial?.coerceAtMost(target)) && reset
        val lower = min.initial ?: return softOk
        val upper = max.initial ?: return softOk
        val nextMin = budget?.minimumFree?.coerceAtMost(lower) ?: lower
        val nextMax = budget?.maximumFree?.coerceAtMost(upper) ?: upper
        // The JVM validates Min <= Max on each individual write. On restore
        // leave settings changed by an external controller alone.
        val ratiosOk = if (nextMax > checkNotNull(max.current)) {
            max.set(nextMax) and min.set(nextMin)
        } else {
            min.set(nextMin) and max.set(nextMax)
        }
        return softOk && ratiosOk
    }

    companion object {
        fun system() = HeapTuning(try {
            ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java)?.let(::HotSpotSettings)
        } catch (_: RuntimeException) { null } catch (_: LinkageError) { null })
    }
}

internal class HeapSampler {
    private val pools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }

    // Sample what survived GC. Sizing the ceiling from the current amount
    // allocated would raise it on every transient burst.
    fun live(): Long = pools.sumOf { it.collectionUsage?.used ?: 0L }
}

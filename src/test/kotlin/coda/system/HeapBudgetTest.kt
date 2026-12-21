// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import kotlin.test.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class HeapBudgetTest {
    private val mib = 1024L * 1024
    private val min = "MinHeapFreeRatio"
    private val max = "MaxHeapFreeRatio"
    private val soft = "SoftMaxHeapSize"
    private val periodic = "G1PeriodicGCInterval"

    private inner class Fake(lower: Long = 10, upper: Long = 22, cap: Long = 1024 * mib) : VmSettings {
        val original = mapOf(min to lower, max to upper, soft to cap)
        val live = original.toMutableMap()
        val written = mutableListOf<String>()
        var denied: String? = null
        override var concurrentPeriodicGc = false
        override fun read(name: String) = live[name]
        override fun write(name: String, value: Long): Boolean {
            if (name == denied) return false
            written.add(name)
            live[name] = value
            assertTrue(live.getValue(min) <= live.getValue(max))
            return true
        }
    }

    @Test fun retainsHeadroomAndRespectsExistingHeapPolicy() {
        assertEquals(HeapBudget.Playing, HeapBudget.select(false, true, false))
        assertEquals(HeapBudget.Paused, HeapBudget.select(false, false, false))
        assertEquals(HeapBudget.VisibleIdle, HeapBudget.select(true, false, false))
        assertEquals(HeapBudget.BusyPressure, HeapBudget.select(false, true, true))
        assertEquals(HeapBudget.IdlePressure, HeapBudget.select(true, false, true))
        assertEquals(72 * mib, HeapBudget.Playing.target(31 * mib, 512 * mib))
        assertEquals(48 * mib, HeapBudget.Paused.target(31 * mib, 512 * mib))
        assertEquals(40 * mib, HeapBudget.IdlePressure.target(31 * mib, 512 * mib))
        assertEquals(200 * mib, HeapBudget.IdlePressure.target(160 * mib, 512 * mib))
        assertEquals(128 * mib, HeapBudget.Playing.target(121 * mib, 128 * mib))
        val vm = Fake(2, 6, 48 * mib)
        val policy = HeapTuning(vm)
        assertEquals(48 * mib, policy.ceiling(HeapBudget.Playing, 0, 1024 * mib))
        assertTrue(policy.apply(HeapBudget.Playing, 72 * mib))
        assertTrue(vm.written.isEmpty())
    }

    @Test fun pausePlayRestoreAreOrderedAndSteadyStateDoesNotWrite() {
        for (vm in listOf(Fake(), Fake(40, 70))) {
            val policy = HeapTuning(vm)
            repeat(5) { assertTrue(policy.apply(HeapBudget.Paused, 48 * mib)) }
            assertEquals(listOf(soft, min, max), vm.written)
            assertTrue(policy.apply(HeapBudget.Playing, 72 * mib))
            assertEquals(listOf(soft, max, min), vm.written.takeLast(3))
            assertTrue(policy.apply(null))
            assertEquals(vm.original, vm.live)
            assertTrue(policy.apply(HeapBudget.IdlePressure, 40 * mib))
            assertTrue(policy.apply(null))
            assertEquals(vm.original, vm.live)
        }
    }

    @Test fun failedWritesAreReversibleAndExternalChangesWin() {
        val vm = Fake()
        val policy = HeapTuning(vm)
        vm.denied = max
        assertFalse(policy.apply(HeapBudget.Paused, 48 * mib))
        assertTrue(policy.apply(null))
        assertEquals(vm.original, vm.live)
        vm.denied = null
        assertTrue(policy.apply(HeapBudget.Playing, 72 * mib))
        vm.live[soft] = 128 * mib
        assertFalse(policy.apply(null))
        assertEquals(vm.original + (soft to 128 * mib), vm.live)
        val fallback = HeapTuning(null)
        assertTrue(fallback.apply(HeapBudget.Paused, 48 * mib))
        assertTrue(fallback.apply(null))
    }

    @Test fun idleG1CheckRequiresConcurrentPolicyAndEnoughReclaimablePages() = runBlocking {
        val vm = Fake()
        val unsupported = HeapTuning(vm)
        assertFalse(unsupported.canShrink(20 * mib, 100 * mib))
        assertFalse(unsupported.checkIdle { true })
        vm.concurrentPeriodicGc = true
        vm.live[periodic] = 0
        val tuning = HeapTuning(vm)
        assertFalse(tuning.canShrink(0, 100 * mib))
        assertFalse(tuning.canShrink(20 * mib, 31 * mib))
        assertTrue(tuning.canShrink(20 * mib, 32 * mib))
        assertFalse(tuning.canShrink(240 * mib, 319 * mib))
        assertTrue(tuning.canShrink(240 * mib, 320 * mib))
        assertFalse(tuning.checkIdle { false })
        assertTrue(vm.written.isEmpty())
        val check = launch(start = CoroutineStart.UNDISPATCHED) { tuning.checkIdle { true } }
        assertEquals(4_000L, vm.live[periodic])
        check.cancelAndJoin()
        assertEquals(0L, vm.live[periodic])
        assertTrue(tuning.apply(null))
        assertEquals(listOf(periodic, periodic), vm.written)
    }

    @Test fun existingAndNewExternalG1SchedulesAlwaysTakePrecedence() = runBlocking {
        val vm = Fake()
        vm.concurrentPeriodicGc = true
        vm.live[periodic] = 45_000L
        assertFalse(HeapTuning(vm).checkIdle { true })
        assertTrue(vm.written.isEmpty())
        vm.live[periodic] = 0
        val tuning = HeapTuning(vm)
        assertTrue(tuning.apply(HeapBudget.Playing, 72 * mib))
        val check = launch(start = CoroutineStart.UNDISPATCHED) {
            assertFalse(tuning.checkIdle { vm.live[periodic] != 90_000L })
        }
        assertEquals(4_000L, vm.live[periodic])
        vm.live[periodic] = 90_000L
        check.join()
        assertFalse(tuning.apply(null))
        assertEquals(vm.original + (periodic to 90_000L), vm.live)
    }

    @Test fun outputWarningEndsG1CheckEarlyAndRestoresExistingHeapControls() = runBlocking {
        val vm = Fake()
        vm.concurrentPeriodicGc = true
        vm.live[periodic] = 0
        val tuning = HeapTuning(vm)
        assertTrue(tuning.apply(HeapBudget.Playing, 72 * mib))
        val active = vm.live.toMap()
        var samples = 0
        assertTrue(tuning.checkIdle { ++samples == 1 })
        assertEquals(2, samples)
        assertEquals(active, vm.live)
    }
}

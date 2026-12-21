// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import kotlin.test.*

class BackgroundMemoryTest {
    private val mib = 1024L * 1024
    private val normal = WorkingSet(204800L, 1413120L, false)

    private class Control(var value: WorkingSet?) : WorkingSetControl {
        val writes = mutableListOf<WorkingSet>()
        var sample: ResidentSample? = null
        override fun resident() = sample
        var reject: (WorkingSet) -> Boolean = { false }
        var ignore: (WorkingSet) -> Boolean = { false }
        override fun read() = value
        override fun write(value: WorkingSet): Boolean {
            writes.add(value)
            if (reject(value)) return false
            if (!ignore(value)) this.value = value
            return true
        }
    }

    @Test fun budgetIncludesDecodersAndWorkersAndKeepsAnAudioFloor() {
        assertEquals(150_000_000L, BACKGROUND_BYTES)
        for (size in 0L..64L) {
            val other = size * mib
            val allowance = backgroundAllowance(other)
            assertTrue(allowance + other + 8 * mib <= BACKGROUND_BYTES)
            assertTrue(allowance >= 68 * mib)
        }
        assertEquals(68 * mib, backgroundAllowance(3 * 55 * mib))
    }

    @Test fun twoEnginesShareSpaceAndCannotExhaustTheAudioBudget() {
        for (engines in 1..2) for (decoders in 0L..4L) {
            val audio = decoders * 8 * mib
            val worker = workerAllowance(audio, engines)
            val children = audio + engines * worker
            assertTrue(backgroundAllowance(children) + children + 8 * mib <= BACKGROUND_BYTES)
            assertTrue(worker >= 16 * mib)
        }
        assertEquals(16 * mib, workerAllowance(64 * mib, 2))
        assertEquals(40 * mib, workerAllowance(4 * mib, 1))
    }

    @Test fun sameBudgetIsNotReappliedAndRestoreReleasesTheLimitOnce() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        repeat(3) { assertTrue(limit.update(4 * mib)) }
        assertEquals(listOf(WorkingSet(normal.minimum, 96 * mib, true)), control.writes)
        assertTrue(limit.update(decoderReservation(null)))
        assertEquals(1, control.writes.size)
        assertTrue(limit.update(56 * mib))
        assertEquals(72 * mib, control.value?.maximum)
        assertTrue(limit.restore())
        assertTrue(limit.restore())
        assertEquals(normal, control.value)
        assertEquals(3, control.writes.size)
    }

    @Test fun reliefUsesOnlyAvailableDecoderHeadroomAndYieldsItOnTheNextStart() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        val decoder = decoderReservation(null)
        assertTrue(limit.update(decoder))
        val initial = control.value!!.maximum
        assertTrue(limit.useHeadroom(decoder))
        assertTrue(control.value!!.maximum > initial)
        assertTrue(control.value!!.maximum + decoder + 12 * mib <= BACKGROUND_BYTES)
        assertFalse(limit.useHeadroom(decoder))
        assertTrue(limit.update(2 * decoder))
        assertEquals(backgroundAllowance(2 * decoder), control.value!!.maximum)
        assertFalse(limit.useHeadroom(2 * decoder))
        assertTrue(limit.restore())
        assertEquals(normal, control.value)
        assertTrue(limit.update(decoder))
        assertEquals(initial, control.value!!.maximum)
    }

    @Test fun retryGraduallyReturnsMainAndWorkerFromTheirResidentSizesToBudget() {
        for ((start, target) in listOf(216L to 96L, 52L to 20L)) {
            val control = Control(normal)
            val limit = BackgroundMemory(control)
            assertTrue(limit.applyMaximum(target * mib))
            assertTrue(limit.restore())
            control.sample = ResidentSample(start * mib, 0L)
            for (steps in 4 downTo 0) {
                assertTrue(limit.applyMaximum(target * mib, steps))
                assertEquals((target + (start - target) / 4 * steps) * mib, control.value?.maximum)
                assertTrue(control.value!!.hardMaximum)
            }
            assertTrue(limit.restore())
            assertEquals(normal, control.value)
        }
    }

    @Test fun aNewExternalLimitDuringCooldownPreventsAllRetryWrites() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        assertTrue(limit.update(0))
        assertTrue(limit.restore())
        val external = normal.copy(maximum = 80 * mib, hardMaximum = true)
        control.value = external
        assertFalse(limit.update(0, steps = 4))
        assertTrue(limit.restore())
        assertEquals(external, control.value)
        assertEquals(2, control.writes.size)
    }

    @Test fun aRejectedWorkerIsRestoredAndNotForcedThroughFurtherRetries() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        assertTrue(limit.updateWorker(32 * mib, 0))
        control.reject = { it.hardMaximum }
        assertFalse(limit.updateWorker(20 * mib, 0))
        assertTrue(limit.restore())
        val writes = control.writes.size
        control.reject = { false }
        for (steps in 4 downTo 0) assertFalse(limit.updateWorker(20 * mib, steps))
        assertEquals(writes, control.writes.size)
        assertEquals(normal, control.value)
    }

    @Test fun highPagingIsStillDetectedAfterLiftingTheCap() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        assertTrue(limit.update(0))
        assertTrue(limit.restore())
        for (tick in 0L..4L) {
            control.sample = ResidentSample(60 * mib, 4000 * tick)
            assertEquals(tick == 4L, limit.underPressure(tick * 1_000_000_000L))
            assertEquals(tick > 0, limit.paging)
        }
        assertFalse(limit.underPressure(5_000_000_000L))
        assertFalse(limit.paging)
    }

    @Test fun spareDecoderSpaceIsReturnedInStepsOncePagingSubsides() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        assertTrue(limit.update(0))
        assertTrue(limit.useHeadroom(0, now = 0))
        for ((at, expected) in listOf(29L to 108L, 30L to 104L, 35L to 100L, 40L to 96L)) {
            assertTrue(limit.update(0, now = at * 1_000_000_000L))
            assertEquals(expected * mib, control.value!!.maximum)
        }
    }

    @Test fun changingTheLimitDoesNotTurnSeveralShortBurstsIntoSustainedPressure() {
        val pressure = PagingPressure()
        fun sample(second: Long, cap: Long) =
            pressure.sustained(ResidentSample(cap * mib, second * 4000), cap * mib, second * 1_000_000_000L)
        for (i in 0L..3L) assertFalse(sample(i, 96))
        for (i in 4L..7L) assertFalse(sample(i, 68))
        assertTrue(sample(8, 68))
        assertFalse(sample(9, 96))
    }

    @Test fun decoderSharesTheBudgetWithTheConsoleAndShortLivedReplacement() {
        assertEquals(20 * mib, decoderReservation(null))
        assertEquals(20 * mib, decoderReservation(2 * mib))
        assertEquals(33 * mib, decoderReservation(25 * mib))
        val decoder = decoderReservation(10 * mib)
        val main = backgroundAllowance(decoder)
        assertTrue(main + decoder + 12 * mib + 12 * mib < BACKGROUND_BYTES)
        for (n in 1..2) {
            val children = decoder + workerAllowance(decoder, n) * n
            assertTrue(backgroundAllowance(children) + children + 12 * mib <= BACKGROUND_BYTES)
        }
    }

    @Test fun shortFaultBurstsDuringRapidSkippingAreNotSustainedPaging() {
        val pressure = PagingPressure()
        var faults = 0L
        fun sample(second: Long, delta: Long): Boolean {
            faults += delta
            return pressure.sustained(ResidentSample(95 * mib, faults), 96 * mib, second * 1_000_000_000L)
        }
        assertFalse(sample(0, 0))
        for (i in 1L..18L) assertFalse(sample(i, if (i % 3L == 0L) 14_000 else 100))
        assertFalse(sample(19, 500))
        for (i in 20L..22L) assertFalse(sample(i, 3_000))
        assertTrue(sample(23, 3_000))
        assertFalse(sample(24, 0))
        assertFalse(sample(303, 800_000))
    }

    @Test fun existingLimitsAndExternalChangesArePreserved() {
        val hard = normal.copy(maximum = 90 * mib, hardMaximum = true)
        for (value in listOf(null, hard, WorkingSet(180 * mib, 220 * mib, false))) {
            val control = Control(value)
            val limit = BackgroundMemory(control)
            assertFalse(limit.update(0))
            assertTrue(limit.restore())
            assertTrue(control.writes.isEmpty())
        }
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        assertTrue(limit.update(0))
        control.value = hard
        assertFalse(limit.update(0))
        assertFalse(limit.update(40 * mib))
        assertTrue(limit.restore())
        assertEquals(hard, control.value)
    }

    @Test fun rejectedQuotaDoesNotStickAndReleaseHasASoftFallback() {
        val control = Control(normal)
        control.reject = { true }
        val first = BackgroundMemory(control)
        assertFalse(first.update(0))
        assertTrue(first.restore())
        assertEquals(normal, control.value)
        control.reject = { it == normal }
        val second = BackgroundMemory(control)
        assertTrue(second.update(0))
        assertTrue(second.restore())
        assertEquals(false, control.value?.hardMaximum)
    }

    @Test fun acknowledgedButIgnoredWritesNeverCountAsAvailableMemory() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        control.ignore = { true }
        assertFalse(limit.update(0))
        assertTrue(limit.restore())
        assertEquals(listOf(normal.copy(maximum = backgroundAllowance(0), hardMaximum = true)), control.writes)

        control.ignore = { false }
        assertTrue(limit.update(0))
        control.ignore = { it.hardMaximum }
        assertFalse(limit.useHeadroom(0))
        assertTrue(limit.restore())
        assertEquals(normal, control.value)
    }

    @Test fun ignoredRestoreRetriesWithoutAHardMaximumButNeverOverwritesExternalPolicy() {
        val control = Control(normal)
        val limit = BackgroundMemory(control)
        assertTrue(limit.update(0))
        control.ignore = { true }
        assertFalse(limit.restore())
        assertFalse(control.writes.last().hardMaximum)
        val count = control.writes.size
        control.value = normal.copy(maximum = 80 * mib, hardMaximum = true)
        assertTrue(limit.restore())
        assertEquals(count, control.writes.size)
    }

    @Test fun missingReadbackStillRestoresTheLastRequestedLimit() {
        val control = Control(normal)
        var unreadable = false
        val limit = BackgroundMemory(object : WorkingSetControl by control {
            override fun read() = control.read().takeUnless { unreadable }
            override fun write(value: WorkingSet): Boolean {
                unreadable = value.hardMaximum
                return control.write(value)
            }
        })
        assertFalse(limit.update(0))
        assertTrue(control.value!!.hardMaximum)
        assertTrue(limit.restore())
        assertEquals(normal, control.value)
    }

    @Test fun pagingPressureIgnoresShortBurstsAndSlowFaultsAwayFromTheLimit() {
        val pressure = PagingPressure()
        val ceiling = 112 * mib
        fun sample(second: Long, faults: Long, used: Long = 111) =
            pressure.sustained(ResidentSample(used * mib, faults), ceiling, second * 1_000_000_000L)
        assertFalse(sample(0, 0))
        assertFalse(sample(1, 15_000))
        assertFalse(sample(2, 16_000))
        assertFalse(sample(7, 18_000))
        assertFalse(sample(12, 30_000, 80))
        assertFalse(sample(17, 42_000))
        assertFalse(pressure.sustained(null, ceiling, 22_000_000_000L))
        assertFalse(sample(27, 0xffffffffL - 5_000))
        assertFalse(sample(32, 8_000))
        assertTrue(sample(37, 20_000))
        assertFalse(sample(42, 20_050))
    }

    @Test fun windowsReportsAndRestoresTheTemporaryMaximum() {
        org.junit.Assume.assumeTrue(Platform.isWindows())
        val control = WindowsWorkingSet()
        val before = assertNotNull(control.read())
        org.junit.Assume.assumeFalse(before.hardMaximum)
        val limit = BackgroundMemory(control)
        try {
            assertTrue(limit.update(0))
            assertEquals(before.copy(maximum = backgroundAllowance(0), hardMaximum = true), control.read())
        } finally {
            assertTrue(limit.restore())
        }
        assertEquals(before, control.read())
    }
}

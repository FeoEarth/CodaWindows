// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import kotlin.test.*

class NetworkCostTest {
    @Test fun onlyAnExplicitDisconnectEnablesOfflineAdvance() {
        assertTrue(NetworkStatus(connectivity = 0).disconnected)
        for (flags in listOf(null, 1, 2, 0x10, 0x40, 0x100, 0x400, 0x440)) {
            assertFalse(NetworkStatus(true, flags).disconnected)
            assertFalse(NetworkStatus(false, flags).disconnected)
        }
        if (!Platform.isWindows()) assertFalse(networkStatus().disconnected)
    }

    @Test fun distinguishUnknownFromUnrestricted() {
        assertNull(meteredCost(0))
        assertNull(meteredCost(0x20000))
        assertFalse(meteredCost(1)!!)
        assertFalse(meteredCost(0x20001)!!)
        assertNull(meteredCost(0x8))
    }

    @Test fun limitsRoamingAndPaidPlansAreMetered() {
        for (cost in listOf(2,4,0x10000,0x40000,0x80000,0x40001,0x20004)) assertTrue(meteredCost(cost)!!)
    }

    @Test fun hostFallback() {
        if (!Platform.isWindows()) assertNull(meteredNetwork())
    }
}

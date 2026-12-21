// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.COM.Unknown
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.platform.win32.WTypes
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

// netlistmgr.h, NLM_CONNECTION_COST. Congestion alone says nothing about billing.
internal fun meteredCost(flags: Int): Boolean? = when {
    flags and (0x2 or 0x4) != 0 -> true // fixed or variable
    flags and (0x10000 or 0x40000 or 0x80000) != 0 -> true // over limit, roaming, approaching limit
    flags and 0xffff == 1 -> false // unrestricted
    else -> null
}

// Neither a missing connectivity sample nor the absence of the NCSI Internet
// flag proves a disconnect. Local-only networks can have a working proxy.
internal data class NetworkStatus(val metered: Boolean? = null, val connectivity: Int? = null) {
    val disconnected get() = connectivity == 0 // NLM_CONNECTIVITY_DISCONNECTED
}

private class NetworkListManager(address: Pointer) : Unknown(address) {
    fun connectivity(): Int? {
        val flags = IntByReference()
        // netlistmgr.h: IUnknown (3), IDispatch (4), six list methods, GetConnectivity.
        val hr = _invokeNativeInt(13, arrayOf(pointer, flags))
        return flags.value.takeIf { hr == 0 }
    }
}

private class NetworkCostManager(address: Pointer) : Unknown(address) {
    fun cost(): Boolean? {
        val flags = IntByReference()
        // INetworkCostManager::GetCost is the first method after IUnknown.
        // A null NLM_SOCKADDR requests the system-wide Internet connection cost.
        val hr = _invokeNativeInt(3, arrayOf(pointer,flags,null))
        return if (hr == 0) meteredCost(flags.value) else null
    }
}

private val managerClsid by lazy { Guid.CLSID("{DCB00C01-570F-4A9B-8D69-199FDBA5723B}") }
private val costIid by lazy { Guid.IID("{DCB00008-570F-4A9B-8D69-199FDBA5723B}") }
private val networkIid by lazy { Guid.IID("{DCB00000-570F-4A9B-8D69-199FDBA5723B}") }
private class NetworkSample(val atNanos: Long, val value: NetworkStatus)
@Volatile private var cachedNetwork: NetworkSample? = null

internal fun meteredNetwork(): Boolean? = networkStatus().metered

/** Call from IO. No suspension or cross-thread marshaling while the interface is held. */
internal fun networkStatus(): NetworkStatus {
    if (!Platform.isWindows() || !Platform.is64Bit()) return NetworkStatus()
    val now = System.nanoTime()
    cachedNetwork?.takeIf { now - it.atNanos < 2_000_000_000L }?.let { return it.value }
    val value = runCatching {
        val ole = Ole32.INSTANCE
        if (ole.CoInitializeEx(null,Ole32.COINIT_MULTITHREADED).toInt() < 0) return@runCatching NetworkStatus()
        try {
            val context = WTypes.CLSCTX_INPROC_SERVER or WTypes.CLSCTX_LOCAL_SERVER
            fun instance(id: Guid.IID): Pointer? {
                val out = PointerByReference()
                if (ole.CoCreateInstance(managerClsid,null,context,id,out).toInt() < 0) return null
                return out.value
            }
            val cost = instance(costIid)?.let { ptr ->
                val manager = NetworkCostManager(ptr)
                try { manager.cost() } finally { manager.Release() }
            }
            val connectivity = instance(networkIid)?.let { ptr ->
                val manager = NetworkListManager(ptr)
                try { manager.connectivity() } finally { manager.Release() }
            }
            NetworkStatus(cost,connectivity)
        } finally {
            // Both S_OK and S_FALSE require balancing this thread's initialization.
            ole.CoUninitialize()
        }
    }.getOrDefault(NetworkStatus())
    cachedNetwork = NetworkSample(now, value)
    return value
}

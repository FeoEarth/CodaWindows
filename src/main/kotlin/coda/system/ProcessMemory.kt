// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinBase
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.File

private interface ProcessMemoryApi : StdCallLibrary {
    fun K32GetProcessMemoryInfo(process: WinNT.HANDLE, counters: Memory, size: Int): Boolean
    fun GetProcessWorkingSetSizeEx(process: WinNT.HANDLE, minimum: LongByReference, maximum: LongByReference, flags: IntByReference): Boolean
    fun SetProcessWorkingSetSizeEx(process: WinNT.HANDLE, minimum: Long, maximum: Long, flags: Int): Boolean
    fun HeapSetInformation(heap: WinNT.HANDLE?, kind: Int, information: Memory, size: Long): Boolean
}
private val memoryApi by lazy { Native.load("kernel32", ProcessMemoryApi::class.java) }

// Low available physical memory is different from paging after a working-set
// resize. Only use a system-wide signal or genuine pressure on the JVM heap.
internal fun scarceMemory(total: Long, available: Long, used: Long, maximum: Long): Boolean =
    total > 0 && available in 0..minOf(total / 12, 512L shl 20) ||
        maximum > 0 && used >= maximum - maximum / 5

internal fun memoryPressure(): Boolean {
    val runtime = Runtime.getRuntime()
    val system = if (Platform.isWindows()) {
        WinBase.MEMORYSTATUSEX().takeIf { Kernel32.INSTANCE.GlobalMemoryStatusEx(it) }
    } else null
    return scarceMemory(system?.ullTotalPhys?.toLong() ?: 0L, system?.ullAvailPhys?.toLong() ?: 0L,
        runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory())
}

private const val HARDWS_MAX_ENABLE = 4
private const val HARDWS_MAX_DISABLE = 8

// Windows x64 uses 64-bit SIZE_T. Leave the minimum and its policy alone.
// Only accept processes launched by our own worker pool. Recheck the original
// Process handle after opening the PID so a reused PID can never be targeted.
internal class WindowsWorkingSet(private val worker: Process? = null) : WorkingSetControl {
    private inline fun <T> withHandle(block: (WinNT.HANDLE) -> T): T? {
        if (!Platform.isWindows() || Native.POINTER_SIZE != 8) return null
        val kernel = Kernel32.INSTANCE
        if (worker == null) return block(kernel.GetCurrentProcess())
        if (!worker.isAlive) return null
        val rights = WinNT.PROCESS_QUERY_INFORMATION or WinNT.PROCESS_SET_QUOTA
        val handle = kernel.OpenProcess(rights, false, worker.pid().toInt()) ?: return null
        return try {
            if (worker.isAlive) block(handle) else null
        } finally { kernel.CloseHandle(handle) }
    }

    override fun read(): WorkingSet? = withHandle { handle ->
        val minimum = LongByReference()
        val maximum = LongByReference()
        val flags = IntByReference()
        if (!memoryApi.GetProcessWorkingSetSizeEx(handle, minimum, maximum, flags)) return null
        WorkingSet(minimum.value, maximum.value, flags.value and HARDWS_MAX_ENABLE != 0)
    }

    override fun write(value: WorkingSet): Boolean = withHandle { handle ->
        val flags = if (value.hardMaximum) HARDWS_MAX_ENABLE else HARDWS_MAX_DISABLE
        memoryApi.SetProcessWorkingSetSizeEx(handle, value.minimum, value.maximum, flags)
    } ?: false

    override fun resident(): ResidentSample? = withHandle { windowsResident(it) }
}

// Windows x64 PROCESS_MEMORY_COUNTERS: two DWORDs, then eight SIZE_Ts.
private fun windowsResident(handle: WinNT.HANDLE): ResidentSample? = Memory(72).use { counters ->
    counters.setInt(0, 72)
    if (!memoryApi.K32GetProcessMemoryInfo(handle, counters, 72)) return null
    ResidentSample(counters.getLong(16), counters.getInt(4).toLong() and 0xffffffffL)
}

private const val HEAP_OPTIMIZE_RESOURCES = 3
private const val HEAP_OPTIMIZE_RESOURCES_CURRENT_VERSION = 1

// Return unused allocator pages after the renderer has dropped its resources.
// Do not empty the working set: live audio buffers and code must stay resident.
internal fun releaseUnusedHeapPages(): Boolean = try {
    when {
        Platform.isWindows() && Native.POINTER_SIZE == 8 -> {
            // winnt.h HEAP_OPTIMIZE_RESOURCES_INFORMATION: DWORD Version, DWORD Flags.
            // A null handle asks Windows to decommit free pages in this process's LFHs.
            Memory(8).use { info ->
                info.setInt(0, HEAP_OPTIMIZE_RESOURCES_CURRENT_VERSION)
                info.setInt(4, 0)
                memoryApi.HeapSetInformation(null, HEAP_OPTIMIZE_RESOURCES, info, info.size())
            }
        }
        Platform.isLinux() && Native.SIZE_T_SIZE == 8 ->
            com.sun.jna.NativeLibrary.getInstance(Platform.C_LIBRARY_NAME)
                .getFunction("malloc_trim").invokeInt(arrayOf(0L)) != 0
        else -> false
    }
} catch (_: UnsatisfiedLinkError) {
    false // Optional on non-glibc development hosts.
}

// Only the application and its own registered workers and decoders are sampled. No process
// enumeration, command line, title, address, handle or identifier goes into diagnostics.
internal fun residentBytes(pid: Long): Long? = runCatching {
    when {
        Platform.isWindows() && Native.POINTER_SIZE == 8 -> {
            val kernel = Kernel32.INSTANCE
            val handle = kernel.OpenProcess(WinNT.PROCESS_QUERY_LIMITED_INFORMATION, false, pid.toInt())
                ?: return@runCatching null
            try {
                windowsResident(handle)?.bytes
            } finally { kernel.CloseHandle(handle) }
        }
        Platform.isLinux() -> File("/proc/$pid/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.substringAfter(':')?.trim()
                ?.substringBefore(' ')?.toLongOrNull()?.times(1024L)
        }
        else -> null
    }
}.getOrNull()

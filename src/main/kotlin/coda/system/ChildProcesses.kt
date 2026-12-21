// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

// Only processes started by the player are tracked. A single window owns the
// budget. Conflate bursts during a seek, while keeping the latest membership.
internal class ChildProcesses {
    private val live = ConcurrentHashMap.newKeySet<Process>()

    fun add(process: Process) {
        if (live.add(process)) signalChange()
    }

    fun remove(process: Process) {
        if (live.remove(process)) signalChange()
    }

    fun snapshot() = live.filter { it.isAlive }
    fun isEmpty() = live.isEmpty()

    companion object {
        private val changes = Channel<Unit>(Channel.CONFLATED)

        // Audio warnings wake the same budget monitor as a process change.
        fun signalChange() { changes.trySend(Unit) }

        suspend fun awaitChange() {
            withTimeoutOrNull(1_000) { changes.receive() }
        }
    }
}

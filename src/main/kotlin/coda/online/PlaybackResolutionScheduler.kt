// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda Android PlaybackResolutionScheduler.kt.
package coda.online

import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore

/** One provider call per key. Cancelling a single subscriber does not abandon a second consumer. */
internal class PlaybackResolutionScheduler<K,V>(private val staleMs: Long = 750) : AutoCloseable {
    private class Shared<V>(val result: Deferred<V>, val promote: CompletableDeferred<Unit>) {
        var users = 0
        var expiry: Job? = null
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val permits = Semaphore(1)
    private val active = HashMap<K,Shared<V>>()
    private var closed = false

    private suspend fun execute(ahead: Boolean, promotion: CompletableDeferred<Unit>, block: suspend () -> V): V {
        if (!ahead || promotion.isCompleted) return block()
        return coroutineScope {
            var permit = false
            val acquisition = async { permits.acquire(); permit = true }
            try {
                select<Unit> { promotion.onAwait { }; acquisition.onAwait { } }
                acquisition.cancelAndJoin()
                block()
            } finally {
                withContext(NonCancellable) {
                    acquisition.cancelAndJoin()
                    if (permit) permits.release()
                }
            }
        }
    }
    suspend fun resolve(key: K, ahead: Boolean, keepAlive: Boolean = true, block: suspend () -> V): V {
        val shared = synchronized(this) {
            check(!closed)
            val next = active.getOrPut(key) {
                val promotion = CompletableDeferred<Unit>()
                Shared(scope.async(start = CoroutineStart.LAZY) {
                    execute(ahead,promotion,block)
                },promotion).also { created ->
                    created.result.invokeOnCompletion { synchronized(this) { active.remove(key,created) } }
                }
            }
            if (!ahead) next.promote.complete(Unit)
            next.expiry?.cancel()
            next.users++
            next
        }
        try { return shared.result.await() }
        finally {
            synchronized(this) {
                if (--shared.users == 0 && active[key] === shared) {
                    if (!keepAlive) {
                        // A cancelled script must not dispatch another billable tier.
                        active.remove(key)
                        shared.result.cancel()
                    } else shared.expiry = scope.launch {
                        delay(staleMs)
                        synchronized(this@PlaybackResolutionScheduler) {
                            if (shared.users == 0 && active.remove(key,shared)) shared.result.cancel()
                        }
                    }
                }
            }
        }
    }
    @Synchronized fun invalidate(matches: (K) -> Boolean) {
        active.keys.filter(matches).forEach { key -> active.remove(key)?.result?.cancel() }
    }
    @Synchronized override fun close() {
        closed = true
        scope.cancel()
        active.clear()
    }
}

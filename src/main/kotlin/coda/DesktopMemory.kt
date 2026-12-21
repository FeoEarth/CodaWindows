// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import androidx.compose.ui.graphics.asComposeImageBitmap
import coda.online.artworkBitmap
import coda.online.decodeBitmaps
import coda.playback.Decoder
import coda.plugins.WorkerPool
import coda.system.BackgroundMemory
import coda.system.BackgroundRecovery
import coda.system.ChildProcesses
import coda.system.HeapBudget
import coda.system.HeapSampler
import coda.system.HeapTuning
import coda.system.WindowsWorkingSet
import coda.system.decoderReservation
import coda.system.residentBytes
import coda.system.memoryPressure
import coda.system.workerAllowance
import coda.ui.Session
import coda.ui.artworkKey
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.EncodedImageFormat

private const val MIB = 1024L * 1024

// A large list, pressure and minimization can all be observed in the same
// second. Admit at most one explicit collection, always off the UI thread.
internal class IdleCollection(private val busy: () -> Boolean, private val collect: () -> Unit = System::gc) {
    private var last: Long? = null

    // The optional G1 check and an explicit idle request share one cooldown,
    // including across rapid minimize/restore cycles.
    @Synchronized fun reserve(now: Long = System.nanoTime()): Boolean {
        if (last?.let { now - it < 60_000_000_000L } == true) return false
        last = now
        return true
    }

    @Synchronized fun request(now: Long = System.nanoTime()): Boolean {
        if (busy() || !reserve(now)) return false
        collect()
        return true
    }
}

// Pressure can last minutes. Release spare resources once and allow one GC
// after playback stops, even if the first sample arrived during a song.
internal class PressureEpisode {
    private var trimmed = false
    private var collected = false

    suspend fun sample(high: Boolean, trim: suspend () -> Unit, collect: suspend () -> Boolean): Boolean {
        if (!high) {
            trimmed = false
            collected = false
            return false
        }
        if (!trimmed) {
            trim()
            trimmed = true
        }
        if (collected) return false
        collected = collect()
        return collected
    }
}

// VM options are process-wide. Finish restoring the old window state before
// acquiring a new baseline on a rapid transition between quiet and hidden.
private val heapOwner = Mutex()
@Volatile private var heapTarget: Long? = null

// After parking the surface and plugins, let an otherwise idle G1 return
// spare startup pages once. Short devices and struggling decoders opt out.
private suspend fun Client.settleHeap(tuning: HeapTuning, sampler: HeapSampler, collection: IdleCollection,
                                      recovery: BackgroundRecovery): Boolean = withContext(Dispatchers.IO) {
    val track = player.state.value.currentId
    val warnings = player.outputWarnings
    fun ready() = recovery.allowed && recovery.steps == 0 && warnings == player.outputWarnings && player.backgroundBuffered &&
        player.state.value.let { it.playing && !it.loading && !it.switching && it.currentId == track }

    val runtime = Runtime.getRuntime()
    val committed = runtime.totalMemory()
    if (!ready() || !tuning.canShrink(sampler.live(), committed) || !collection.reserve()) return@withContext false
    if (tuning.checkIdle(::ready) && ready() && committed - runtime.totalMemory() >= 4 * MIB)
        coda.system.releaseUnusedHeapPages()
    true
}

// Runs only while explicitly quiet or minimized with background economy
// enabled. Returning to the window cancels both the timer and pending work.
internal suspend fun Client.watchMemory(session: Session, quiet: Boolean, recovery: BackgroundRecovery?) {
    val started = System.nanoTime()
    val warnings = player.outputWarnings
    val changes = recovery?.changes ?: flowOf(true)
    if (quiet) {
        // Let the renderer drop its visual subscriptions. A visible window
        // always keeps its surface, visible pictures, lists and current lyrics.
        delay(300)
        session.art.trim()
        withContext(Dispatchers.IO) {
            releaseBackgroundCaches()
            releaseIdlePlugins(System.nanoTime() - 60_000_000_000L)
            ensureActive()
            if (Runtime.getRuntime().totalMemory() >= 64 * MIB) session.collection.request()
        }
    } else delay(4_500)
    heapOwner.withLock {
        val sampler = withContext(Dispatchers.IO) { HeapSampler() }
        val tuning = withContext(Dispatchers.IO) { HeapTuning.system() }
        val runtime = Runtime.getRuntime()
        val episode = PressureEpisode()
        var tuneVm = true
        var settled = quiet
        try {
            while (currentCoroutineContext().isActive) {
                val state = player.state.value
                val pressure = withContext(Dispatchers.IO) { memoryPressure() }
                val allowed = recovery?.allowed ?: (warnings == player.outputWarnings)
                val target = withContext(Dispatchers.IO) {
                    val budget = if (allowed && !state.loading && !state.switching)
                        HeapBudget.select(quiet, state.playing, pressure) else null
                    val bytes = budget?.let { tuning.ceiling(it, sampler.live(), runtime.maxMemory()) }
                    if (tuneVm && !tuning.apply(budget, bytes ?: 0L)) {
                        log.event("desktop.heap.unavailable")
                        tuneVm = false
                        tuning.apply(null)
                    }
                    bytes
                }
                heapTarget = target
                // A committed heap can stay large after a single big import.
                // Only evict ordinary hot caches when allocations are high.
                val over = target != null && runtime.totalMemory() - runtime.freeMemory() > target
                val collected = episode.sample(pressure || over, trim = {
                    if (quiet) session.art.trim() else session.art.clear()
                    if (pressure && !quiet) org.jetbrains.skia.Graphics.purgeAllCaches()
                    withContext(Dispatchers.IO) {
                        releaseBackgroundCaches(pressure)
                        releaseIdlePlugins(System.nanoTime() - 10_000_000_000L, pressure = pressure)
                    }
                }, collect = { withContext(Dispatchers.Default) { session.collection.request() } })
                if (collected) {
                    delay(1_000)
                    withContext(Dispatchers.IO) { coda.system.releaseUnusedHeapPages() }
                }
                if (!settled && recovery != null && tuneVm && !pressure && target != null && state.playing &&
                    System.nanoTime() - started >= 9_000_000_000L)
                    settled = settleHeap(tuning, sampler, session.collection, recovery)
                withTimeoutOrNull(if (quiet) 15_000L else 5_000L) {
                    player.contentChanges.combine(changes) { next, ready ->
                        (recovery != null && ready != allowed) || next.playing != state.playing ||
                            next.loading != state.loading || next.switching != state.switching
                    }.first { it }
                }
            }
        } finally {
            heapTarget = null
            withContext(NonCancellable + Dispatchers.IO) {
                if (!tuning.apply(null)) log.event("desktop.heap.restore.failed")
            }
        }
    }
}

// The window can be hidden for several track changes. Follow only the
// picture already authorized for the system media controls, after their IO
// finishes. All LRU operations remain on the UI dispatcher.
internal suspend fun Client.prepareRestore(session: Session, recovery: BackgroundRecovery) {
    currentPicture.combine(recovery.changes) { picture, allowed -> picture to allowed }.collectLatest { (picture, allowed) ->
        if (picture == null) {
            session.art.clear()
            return@collectLatest
        }
        val (song, generation) = picture
        val key = song.artworkKey(generation, 192, 256)
        session.art.park(key)
        if (!allowed) return@collectLatest
        val warnings = player.outputWarnings
        delay(750)
        fun eligible(): Boolean = recovery.allowed && warnings == player.outputWarnings && currentPicture.value === picture &&
            artworkGeneration.value == generation && player.state.value.song == song
        fun headroom(): Boolean {
            val runtime = Runtime.getRuntime()
            return !memoryPressure() && runtime.totalMemory() - runtime.freeMemory() + 4 * MIB <
                (heapTarget ?: runtime.maxMemory())
        }
        if (!eligible()) return@collectLatest
        try {
            if (!withContext(Dispatchers.IO) { headroom() }) return@collectLatest
            session.art.load(key) {
                var native: Bitmap? = null
                try {
                    withContext(Dispatchers.IO) {
                        if (!eligible()) return@withContext
                        val bytes = coverPreview(song) ?: return@withContext
                        ensureActive()
                        native = artworkBitmap(bytes, key.target, 1600 * 1600, key.cropLimit,
                            maxEdge = 1600, formats = setOf(EncodedImageFormat.JPEG))
                    }
                    if (eligible() && session.art.generation == generation)
                        native?.asComposeImageBitmap()?.also { native = null } else null
                } finally { native?.close() }
            }
            withContext(Dispatchers.IO) { if (eligible() && headroom()) decodeBitmaps.prepare() }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { log.event("artwork.preview.failed", error) }
    }
}

/** Resident memory includes shared pages. Heap usage is part of the main process, not an extra process. */
internal data class DesktopMemory(
    val mainMiB: Long?,
    val heapMiB: Long,
    val committedMiB: Long,
    val workerCount: Int,
    val workersMiB: Long?,
    val decoderCount: Int,
    val decodersMiB: Long?,
    val totalMiB: Long?,
    val heapTargetMiB: Long? = null,
) {
    fun description() =
        buildList {
            totalMiB?.let { add("合计 $it MiB") }
            mainMiB?.let { add("主进程 $it MiB") }
            add("堆已用 $heapMiB MiB，已提交 $committedMiB MiB")
            heapTargetMiB?.let { add("后台堆预算 $it MiB") }
            add("插件进程 $workerCount 个" + (workersMiB?.takeIf { workerCount > 0 }?.let { "（$it MiB）" } ?: ""))
            add("解码进程 $decoderCount 个" + (decodersMiB?.takeIf { decoderCount > 0 }?.let { "（$it MiB）" } ?: ""))
        }.joinToString("  ·  ")

    fun report(prefix: String) =
        buildString {
            totalMiB?.let { appendLine("$prefix.total.rssMiB $it") }
            mainMiB?.let { appendLine("$prefix.main.rssMiB $it") }
            appendLine("$prefix.main.heapUsedMiB $heapMiB")
            appendLine("$prefix.main.heapCommittedMiB $committedMiB")
            heapTargetMiB?.let { appendLine("$prefix.main.heapTargetMiB $it") }
            appendLine("$prefix.workers $workerCount")
            workersMiB?.let { appendLine("$prefix.workers.rssMiB $it") }
            appendLine("$prefix.decoders $decoderCount")
            decodersMiB?.let { appendLine("$prefix.decoders.rssMiB $it") }
        }

    companion object {
        @Volatile var lastBackground: DesktopMemory? = null
            private set

        fun capture(background: Boolean = false): DesktopMemory {
            val runtime = Runtime.getRuntime()
            val committed = runtime.totalMemory()
            val heap = committed - runtime.freeMemory()
            val main = residentBytes(ProcessHandle.current().pid())
            val workers = WorkerPool.liveWorkers()
            val decoders = Decoder.liveDecoders()
            fun size(processes: List<Process>): Long? {
                var bytes = 0L
                for (process in processes) bytes += residentBytes(process.pid()) ?: return null
                return bytes
            }
            val plugins = size(workers)
            val audio = size(decoders)
            val total = if (main != null && plugins != null && audio != null) main + plugins + audio else null
            return DesktopMemory(
                main?.div(MIB), heap / MIB, committed / MIB,
                workers.size, plugins?.div(MIB), decoders.size, audio?.div(MIB), total?.div(MIB),
                heapTarget?.div(MIB),
            ).also {
                if (background) lastBackground = it
            }
        }
    }
}

// Run only after a sustained minimize. Retain account sessions and every
// resource in use. Rapid track changes extend the plugin grace period.
internal suspend fun Client.reclaimBackgroundMemory(log: Diagnostics, hiddenAt: Long, collection: IdleCollection) = withContext(Dispatchers.IO) {
    releaseBackgroundCaches()
    releaseIdlePlugins(hiddenAt)
    ensureActive()
    // Even a concurrent G1 cycle has brief stop-the-world phases. Wait for
    // a sustained pause before requesting collection of detached native images.
    launch {
        player.contentChanges.first { !it.playing && !it.loading }
        delay(1_500)
        if (collection.request()) {
            delay(1_000)
            coda.system.releaseUnusedHeapPages()
        }
    }
    log.event("desktop.background.trim")
    delay(1_000)
    coda.system.releaseUnusedHeapPages()
    val pid = ProcessHandle.current().pid()
    var baseline = residentBytes(pid)
    var track = player.state.value.currentId
    launch {
        delay(14_000)
        if (log.observing) DesktopMemory.capture(background = true)
    }
    while (isActive) {
        delay(5_000)
        val retired = if (!WorkerPool.hasWorkers()) 0
            else releaseIdlePlugins(System.nanoTime() - 10_000_000_000L)
        val state = player.state.value
        if (state.loading || retired == 0 && state.currentId == track) continue
        track = state.currentId
        val now = residentBytes(pid)
        if (needsBackgroundTrim(baseline, now)) {
            // Return only free native pages. Never collect on each song.
            coda.system.releaseUnusedHeapPages()
            baseline = residentBytes(pid) ?: now
        } else if (now != null && now < (baseline ?: Long.MAX_VALUE)) baseline = now
    }
}

// First give cache cleanup and native deallocation time to finish. Cancellation
// on restore runs the synchronous reset even if it interrupts the sampling delay.
internal suspend fun Client.manageBackgroundMemory(log: Diagnostics, recovery: BackgroundRecovery) = withContext(Dispatchers.IO) {
    // An early warning starts the stability timer immediately. Even the
    // shortest recovery (a pause) still leaves the initial seven seconds free.
    withTimeoutOrNull(7_000) { recovery.changes.first { !it } }
    // WindowsWorkingSet.read returns null on other platforms. The heap and
    // output pump still need to recover when OS quotas aren't available.
    val limit = BackgroundMemory(WindowsWorkingSet())
    val limits = mutableMapOf<Process, BackgroundMemory>()
    var available = limit.available
    if (!available && com.sun.jna.Platform.isWindows()) log.event("desktop.background.unavailable")
    fun restore() {
        var restored = limit.restore()
        for ((worker, budget) in limits) {
            if (worker.isAlive && !budget.restore()) restored = false
        }
        if (!restored) {
            available = false
            log.event("desktop.background.restore.failed")
        }
    }
    var suspended = false
    try {
        while (isActive) {
            limits.keys.removeIf { !it.isAlive }
            if (!recovery.allowed && !suspended) {
                restore()
                log.event("desktop.background.audio")
                suspended = true
            }
            if (suspended && available) {
                limit.underPressure()
                limits.values.forEach { it.underPressure() }
            }
            val paging = available && (limit.paging || limits.values.any { it.paging })
            val tightening = recovery.steps > 0
            recovery.sample(System.nanoTime(), player.state.value, player.outputAdvancingSince, paging)
            if (!recovery.allowed) {
                if (suspended) ChildProcesses.awaitChange()
                continue
            }
            if (suspended) {
                suspended = false
                log.event("desktop.background.resume")
            }
            if (tightening && recovery.steps == 0 && log.observing) {
                // The regular 20 s snapshot may have landed inside the hold.
                launch {
                    delay(1_000)
                    if (recovery.allowed && log.observing) DesktopMemory.capture(background = true)
                }
            }
            if (!available) {
                if (recovery.steps == 0) recovery.changes.first { !it } else ChildProcesses.awaitChange()
                continue
            }

            // A new child can still be tiny when sampled at process start.
            // Reserve its expected steady-state usage before it starts decoding.
            val decoders = Decoder.liveDecoders().sumOf { decoderReservation(residentBytes(it.pid())) }
                .coerceAtLeast(decoderReservation(null))
            val workers = WorkerPool.liveWorkers()
            val allowance = workerAllowance(decoders, workers.size)
            var children = decoders
            for (worker in workers) {
                if (!recovery.allowed) break
                val budget = limits.getOrPut(worker) { BackgroundMemory(WindowsWorkingSet(worker)) }
                children += if (budget.updateWorker(allowance, recovery.steps)) allowance else {
                    if (worker.isAlive && !budget.restore()) log.event("desktop.background.restore.failed")
                    maxOf(residentBytes(worker.pid()) ?: 52 * MIB, allowance)
                }
            }
            ensureActive()
            if (!recovery.allowed) continue
            if (!limit.update(children, recovery.steps)) {
                log.event("desktop.background.unavailable")
                available = false
                restore()
                continue
            }
            var workerPressure = false
            for (budget in limits.values) if (budget.underPressure()) workerPressure = true
            if (limit.underPressure() || workerPressure) {
                // Windows also counts soft faults. First free idle, resumable
                // scripts and recalculate the split before giving up the limit.
                if (workers.isNotEmpty() && releaseIdlePlugins(System.nanoTime() - 2_000_000_000L, pressure = true) > 0) {
                    log.event("desktop.background.idle")
                    continue
                }
                if (workerPressure || !limit.useHeadroom(children)) {
                    log.event("desktop.background.pressure")
                    recovery.suspendForPaging()
                    restore()
                    suspended = true
                    continue
                }
                log.event("desktop.background.headroom")
            }
            ChildProcesses.awaitChange()
        }
    } finally { restore() }
}

// Only re-arm the native allocator trim after significant growth.
internal fun needsBackgroundTrim(baseline: Long?, current: Long?): Boolean =
    baseline != null && current != null && current > 150 * MIB && current - baseline >= 8 * MIB

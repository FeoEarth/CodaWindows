// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Download
import coda.accessHelp
import coda.core.DownloadStatus.COMPLETE
import coda.core.DownloadStatus.FAILED
import coda.core.DownloadStatus.PAUSED
import coda.core.DownloadStatus.QUEUED
import coda.core.DownloadStatus.RUNNING
import coda.core.DownloadStatus.WAITING
import coda.core.Resolver
import coda.core.Selection
import coda.core.Song
import coda.core.Stream
import coda.core.measuredQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE

// A live view into the library, not a second queue. Read and change tasks only
// under the library writer lock. The flow is a wake-up signal, never a write base.
internal interface DownloadQueue {
    val tasks: List<Task>
    val directory: String
    val changes: Flow<List<Task>>

    fun saveTasks(tasks: List<Task>)

    fun progress(task: Task)

    fun showError(message: String)
}

// Accepted keys include existing jobs. Only successful requests may be
// deselected, even when a mixed batch contains an invalid local or pinned row.
internal data class DownloadBatch(
    val accepted: Set<String>,
    val added: Int,
    val failed: Int,
    val lastFailure: IllegalArgumentException?,
)

internal data class DownloadRemoval(val removed: Int, val failed: Set<String>)

private data class DownloadIdentity(val song: String, val installation: String, val selection: Selection)

private fun Task.alreadyAvailable(root: Path, storage: StoragePaths?) = when (job.status) {
    QUEUED, RUNNING, WAITING -> true
    COMPLETE -> if (storageId != null && !exportable) {
        // Only a confirmed deletion on the original disk allows replacement.
        val expected = offlineDirectory(root,storage).resolve("${job.id}.media")
        require(job.file?.storedPathOrNull() == expected) { "离线音乐路径已变化，已保留原任务" }
        if (Files.notExists(expected,NOFOLLOW_LINKS)) false
        else if (Files.isRegularFile(expected,NOFOLLOW_LINKS)) true
        else throw OfflineStorageUnavailable()
    } else job.file?.let { Files.exists(Path.of(it)) } == true
    else -> false
}

// Keep the resumable fragment until a cross-volume export has been recorded.
// Only same-volume renames and the catalog update belong under the writer lock.
internal suspend fun publishDownload(
    source: Path,
    target: Path,
    writer: Mutex,
    verifyStorage: (() -> Unit)?,
    record: (Long) -> Unit,
) {
    currentCoroutineContext().ensureActive()
    require(Files.isRegularFile(source, NOFOLLOW_LINKS))
    val bytes = Files.size(source)
    val directory = target.toAbsolutePath().parent
    val copy = source.parent != directory && Files.getFileStore(source) != Files.getFileStore(directory)
    val temp = if (copy) Files.createTempFile(directory, ".coda-", ".part") else null
    try {
        if (temp != null) {
            verifyStorage?.invoke()
            Files.newInputStream(source, NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(temp, WRITE, NOFOLLOW_LINKS).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var remaining = bytes
                    while (remaining > 0) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (count < 0) throw java.io.EOFException("下载文件已改变")
                        output.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
        }
        writer.withLock {
            currentCoroutineContext().ensureActive()
            verifyStorage?.invoke()
            val ready = temp ?: source
            require(Files.isRegularFile(ready, NOFOLLOW_LINKS) && Files.size(ready) == bytes)
            // ATOMIC_MOVE may replace an existing name even without REPLACE_EXISTING.
            if (!Files.notExists(target, NOFOLLOW_LINKS)) throw FileAlreadyExistsException(target.toString())
            moveWithFallback(ready, target, replace = false)
            try {
                record(bytes)
            } catch (failure: Throwable) {
                runCatching {
                    if (temp == null) Files.move(target, source) else Files.delete(target)
                }.onFailure(failure::addSuppressed)
                throw failure
            }
        }
    } catch (failure: Throwable) {
        if (temp != null) runCatching { Files.deleteIfExists(temp) }.onFailure(failure::addSuppressed)
        throw failure
    }
}

// The persisted ID can only resolve to a local, verified storage entry. Never
// accept a path from a task as the location of non-exportable audio.
internal fun Task.offlineDirectory(root: Path, storage: StoragePaths?, create: Boolean = false): Path {
    if (storageId != null) return storage?.offline(storageId) ?: throw OfflineStorageUnavailable()
    val dir = root.resolve("offline")
    if (create) Files.createDirectories(dir)
    if (Files.exists(dir, NOFOLLOW_LINKS)) {
        require(Files.isDirectory(dir,NOFOLLOW_LINKS) && dir.toRealPath() == root.toRealPath().resolve("offline")) {
            "下载暂存目录已改变"
        }
    }
    return dir
}

internal class DownloadCoordinator(
    private val scope: CoroutineScope,
    private val writer: Mutex,
    private val root: Path,
    private val resolver: Resolver,
    private val probe: MediaProbe,
    private val connectionCost: () -> Boolean?,
    private val report: (String, Throwable) -> Unit,
    private val queue: DownloadQueue,
    private val storage: StoragePaths? = null,
) {
    private fun Task.staged(create: Boolean = false) = copy(directory = offlineDirectory(root,storage,create).toString())

    private val attempts = mutableMapOf<String, Int>()
    private val workers = mutableMapOf<String, Job>()

    fun start() {
        scope.launch { writer.withLock { startTasks() } }
        // Deferred transfers own no stream or signed URL, even after a restart.
        scope.launch {
            queue.changes
                .map { tasks -> tasks.any { it.deferredForCost } }
                .distinctUntilChanged()
                .collectLatest { waiting ->
                    while (waiting && isActive) {
                        delay(5_000)
                        if (connectionCost() == false) resumeUnmetered()
                    }
                }
        }
    }

    private val Task.deferredForCost get() = job.status == WAITING && waitingForCost

    // The cost watcher retries every five seconds while the catalog is unwritable.
    private var resumeFailureReported = false

    internal suspend fun resumeUnmetered() {
        writer.withLock {
            if (!queue.tasks.any { it.deferredForCost }) return@withLock
            try {
                queue.saveTasks(
                    queue.tasks.map {
                        if (!it.deferredForCost) it else it.copy(
                            job = it.job.copy(status = QUEUED, error = null, accessIssue = null),
                            waitingForCost = false,
                        )
                    },
                )
                resumeFailureReported = false
                startTasks()
            } catch (failure: java.io.IOException) {
                if (!resumeFailureReported) report("download.resume.failed", failure)
                resumeFailureReported = true
                queue.showError("恢复下载时无法保存任务")
            }
        }
    }

    suspend fun enqueue(song: Song, selection: Selection, waitForUnmetered: Boolean) {
        enqueue(listOf(song to selection), waitForUnmetered).lastFailure?.let { throw it }
    }

    suspend fun enqueue(
        requests: List<Pair<Song, Selection>>,
        waitForUnmetered: Boolean,
    ) = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val keys = requests.mapTo(HashSet.newHashSet(requests.size)) { it.first.key }
        writer.withLock {
            val before = queue.tasks
            // Only index relevant rows. Match the first task for this exact
            // recording, installation and quality, including its account.
            val index = HashMap<DownloadIdentity, Task>()
            for (task in before) {
                val song = task.job.song
                if (song.key in keys) index.putIfAbsent(DownloadIdentity(song.key, song.installation, task.selection), task)
            }
            val accepted = HashSet.newHashSet<String>(keys.size)
            val replaced = mutableSetOf<String>()
            val additions = ArrayList<Task>(keys.size)
            var failed = 0
            var lastFailure: IllegalArgumentException? = null
            for ((song, selection) in requests) {
                context.ensureActive()
                try {
                    require(selection.pin.isEmpty()) { "无法保存临时音源选择" }
                    require(song.sourceId != "local" && song.path == null) { "本地歌曲无需下载" }
                    val key = DownloadIdentity(song.key, song.installation, selection)
                    val old = index[key]
                    if (old?.alreadyAvailable(root,storage) != true) {
                        val task = if (old == null) {
                            Task(Download(uuid(), song, QUEUED, waitForUnmetered = waitForUnmetered), selection, queue.directory,
                                storageId = storage?.offlineId)
                        } else {
                            replaced.add(old.job.id)
                            old.copy(job = old.job.copy(status = QUEUED, error = null, accessIssue = null, file = null, waitForUnmetered = waitForUnmetered))
                        }
                        index[key] = task
                        additions.add(task)
                    }
                    accepted.add(song.key)
                } catch (invalid: IllegalArgumentException) {
                    failed++
                    lastFailure = invalid
                }
            }
            if (additions.isNotEmpty()) {
                val next = ArrayList<Task>(before.size - replaced.size + additions.size)
                before.filterNotTo(next) { it.job.id in replaced }
                next.addAll(additions)
                context.ensureActive()
                queue.saveTasks(next)
                startTasks()
            }
            DownloadBatch(accepted, additions.size, failed, lastFailure)
        }
    }

    private fun replace(task: Task) {
        queue.saveTasks(queue.tasks.map { if (it.job.id == task.job.id) task else it })
    }

    // Called under writer. Ownership includes cancellation and cleanup, so a
    // restart cannot open a fragment that its previous worker is still using.
    private fun startTasks() {
        for (task in queue.tasks) {
            if (workers.size >= 2) break
            val id = task.job.id
            if (task.job.status != QUEUED || id in workers) continue
            workers[id] = scope.launch(start = CoroutineStart.UNDISPATCHED) { runWorker(task) }
        }
    }

    private suspend fun runWorker(task: Task) {
        var writeFailed = false
        var stage = "download.prepare.failed"
        try {
            if (task.job.waitForUnmetered && connectionCost() != false) throw NetworkDeferred()
            val checkedAt = System.nanoTime()
            val active = task.copy(job = task.job.copy(status = RUNNING, error = null, accessIssue = null))
            writer.withLock {
                currentCoroutineContext().ensureActive()
                replace(active)
            }
            val staged = active.staged(create = true)
            stage = "download.transfer.failed"
            transfer(active, staged, checkedAt) { resource, digest ->
                stage = "download.inspect.failed"
                val media = probe.inspect(staged.part(), false, precomputedDigest = digest)
                stage = "download.commit.failed"
                commit(active, staged, resource, media)
            }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            try {
                recordFailure(task, stage, failure)
            } catch (writeFailure: Exception) {
                currentCoroutineContext().ensureActive()
                report("download.record.failed", writeFailure)
                writeFailed = true
                queue.showError("下载记录写入失败")
            }
        } finally {
            withContext(NonCancellable) {
                writer.withLock {
                    workers.remove(task.job.id)
                    if (scope.isActive && !writeFailed) startTasks()
                }
            }
        }
    }

    private suspend fun transfer(
        active: Task,
        staged: Task,
        startedAt: Long,
        publish: suspend (Stream, String?) -> Unit,
    ) {
        var checkedAt = startedAt
        staged.transfer(resolver, publish, storage) { bytes, total ->
            if (active.job.waitForUnmetered && System.nanoTime() - checkedAt > 2_000_000_000L) {
                if (connectionCost() != false) throw NetworkDeferred()
                checkedAt = System.nanoTime()
            }
            writer.withLock {
                currentCoroutineContext().ensureActive()
                queue.progress(active.copy(job = active.job.copy(bytes = bytes, total = total)))
            }
        }
    }

    private suspend fun commit(
        task: Task,
        staged: Task,
        resource: Stream,
        media: Probed,
    ) {
        val id = task.job.id
        val offlineDir = task.offlineDirectory(root,storage)
        val target =
            if (resource.exportable) {
                Files.createDirectories(Path.of(task.directory))
                task.target(media.format)
            } else {
                offlineDir.resolve("$id.media")
            }
        publishDownload(staged.part(), target, writer, {
            staged.verifyDirectory(storage)
            resource.verifyStorage?.invoke()
        }) { bytes ->
            val quality = measuredQuality(media.codec, media.depth, media.sampleRate, media.bitrate, resource.quality)
            val completed =
                task.job.copy(
                    status = COMPLETE,
                    bytes = bytes,
                    total = bytes,
                    file = target.toString(),
                    quality = quality,
                )
            replace(task.copy(job = completed, digest = media.digest, exportable = resource.exportable,
                storageId = task.storageId.takeUnless { resource.exportable }))
            attempts.remove(id)
        }
        runCatching { staged.verifyDirectory(storage); staged.cleanup() }.onFailure { report("download.cleanup.failed", it) }
    }

    private suspend fun recordFailure(
        task: Task,
        stage: String,
        failure: Exception,
    ) {
        val issue = failure.accessHelp(task.job.song.sourceId)?.issue
        val deferred =
            failure is NetworkDeferred || issue == null && task.job.waitForUnmetered &&
                failure is java.io.IOException && connectionCost() != false
        if (!deferred) report(stage, failure)
        writer.withLock {
            currentCoroutineContext().ensureActive()
            val id = task.job.id
            val latest = queue.tasks.first { it.job.id == id }
            val retry = if (!deferred && issue == null && failure !is OfflineStorageUnavailable && failure.isOfflineFailure())
                (attempts[id] ?: 0) + 1 else 0
            val waiting = retry in 1..5 || deferred
            val message =
                when {
                    deferred -> "等待非计费网络"
                    waiting -> "等待网络恢复"
                    failure is OfflineStorageUnavailable -> failure.message
                    issue != null -> issue.label
                    else -> "下载失败，请检查音源、网络或目录"
                }
            val next =
                latest.copy(
                    waitingForCost = deferred,
                    job = latest.job.copy(status = if (waiting) WAITING else FAILED, error = message, accessIssue = issue),
                )
            replace(next)
            if (waiting) attempts[id] = retry else attempts.remove(id)
            if (retry in 1..5) scheduleRetry(next, retry)
        }
    }

    private fun scheduleRetry(
        waiting: Task,
        retry: Int,
    ) {
        scope.launch {
            delay(3000L shl (retry - 1))
            writer.withLock {
                // Only this exact wait may expire. A user action or a later
                // attempt may already have replaced it under the same job id.
                if (queue.tasks.none { it === waiting }) return@withLock
                try {
                    replace(waiting.copy(job = waiting.job.copy(status = QUEUED, error = null, accessIssue = null)))
                    startTasks()
                } catch (failure: Exception) {
                    report("download.retry.failed", failure)
                    queue.showError("重试下载时无法保存任务")
                }
            }
        }
    }

    // Called under writer. Change the catalog once before touching worker
    // ownership or retry counters. A rejected write leaves live jobs intact.
    private fun editTasks(ids: Set<String>, edit: (Task) -> Task): Set<String> {
        val changed = mutableSetOf<String>()
        val next = queue.tasks.map { task ->
            if (task.job.id !in ids) task
            else edit(task).also { if (task !== it) changed.add(task.job.id) }
        }
        if (changed.isNotEmpty()) {
            queue.saveTasks(next)
            for (id in changed) attempts.remove(id)
        }
        return changed
    }

    suspend fun pause(id: String) {
        pause(setOf(id))
    }

    suspend fun pause(ids: Set<String>) = withContext(Dispatchers.IO) {
        pauseAndJoin(ids)
    }

    private suspend fun pauseAndJoin(ids: Set<String>, remember: (Task) -> Unit = {}): Int {
        val (jobs, count) = writer.withLock {
            val changed = editTasks(ids) { task ->
                when (task.job.status) {
                    QUEUED, RUNNING, WAITING -> task.copy(job = task.job.copy(status = PAUSED, error = null, accessIssue = null), waitingForCost = false)
                    else -> task
                }.also(remember)
            }
            // A completed worker may still own a file. Join it outside writer
            // without cancelling it. Only active transfers are interrupted.
            val jobs = workers.filterKeys { it in ids }.values.toList()
            for (id in changed) workers[id]?.cancel()
            jobs to changed.size
        }
        jobs.joinAll()
        return count
    }

    suspend fun retry(id: String, waitForUnmetered: Boolean?) {
        retry(setOf(id), waitForUnmetered, requirePresent = true)
    }

    suspend fun retry(
        ids: Set<String>,
        waitForUnmetered: Boolean?,
        requirePresent: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        writer.withLock {
            if (requirePresent && queue.tasks.none { it.job.id in ids }) throw NoSuchElementException("下载任务已移除")
            val changed = editTasks(ids) { task ->
                when (task.job.status) {
                    FAILED, PAUSED, WAITING -> task.copy(
                        waitingForCost = false,
                        job = task.job.copy(
                            status = QUEUED,
                            error = null, accessIssue = null,
                            waitForUnmetered = waitForUnmetered ?: task.job.waitForUnmetered,
                        ),
                    )
                    else -> task
                }
            }
            if (changed.isNotEmpty()) startTasks()
            changed.size
        }
    }

    // First stop every selected writer. Joining outside the mutex lets a late
    // commit or restart win. Never open a completed file in this operation.
    suspend fun cancelPending(ids: Set<String>) = withContext(Dispatchers.IO) {
        val stopped = HashMap<String, Task>()
        pauseAndJoin(ids) { if (it.job.status == PAUSED || it.job.status == FAILED) stopped[it.job.id] = it }
        if (stopped.isEmpty()) return@withContext DownloadRemoval(0, emptySet())
        writer.withLock {
            currentCoroutineContext().ensureActive()
            val tasks = queue.tasks
            val failed = mutableSetOf<String>()
            val keep = ArrayList<Task>(tasks.size)
            for (task in tasks) {
                val id = task.job.id
                // A restarted attempt can already be paused or failed again.
                if (stopped[id] !== task || id in workers) {
                    keep.add(task)
                    continue
                }
                try {
                    task.staged().cleanup()
                } catch (failure: java.io.IOException) {
                    failed.add(id)
                    keep.add(task)
                    report("download.cleanup.failed", failure)
                }
            }
            val removed = tasks.size - keep.size
            if (removed > 0) queue.saveTasks(keep)
            DownloadRemoval(removed, failed)
        }
    }

    suspend fun cancel(id: String) = removeDownload(id, deleteFile = false, pendingOnly = true)

    suspend fun delete(
        id: String,
        deleteFile: Boolean,
    ) {
        removeDownload(id, deleteFile, pendingOnly = false)
    }

    private suspend fun removeDownload(
        id: String,
        deleteFile: Boolean,
        pendingOnly: Boolean,
    ) = withContext(Dispatchers.IO) {
        var stopped: Task? = null
        pauseAndJoin(setOf(id)) { stopped = it }
        writer.withLock {
            currentCoroutineContext().ensureActive()
            val task = queue.tasks.firstOrNull { it.job.id == id } ?: return@withLock false
            require(id !in workers && task === stopped) { "下载已重新启动" }
            // A late completion takes priority over cancellation. A private file
            // can never outlive the only record through which it can be managed.
            if (task.job.status == COMPLETE && (pendingOnly || !deleteFile && !task.exportable)) {
                return@withLock false
            }
            val staged = if (task.job.status == COMPLETE && task.exportable) null else task.staged()
            if (deleteFile && task.job.file != null) {
                val file = Path.of(task.job.file)
                require(task.exportable || file == Path.of(requireNotNull(staged).directory, "$id.media")) {
                    "离线音乐路径已变化，已保留文件"
                }
                if (Files.exists(file, NOFOLLOW_LINKS)) {
                    require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "下载内容已被替换，已保留文件" }
                    require(probe.inspect(file, false).digest == task.digest) { "下载内容已被替换，已保留文件" }
                    Files.delete(file)
                }
            }
            staged?.cleanup()
            queue.saveTasks(queue.tasks - task)
            true
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.time.Instant
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong
import coda.plugins.PackageReadFailure
import coda.plugins.PluginFailure

private val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "Coda log").apply { isDaemon = true } }

internal data class LogSnapshot(
    val files: Map<String, List<DiagnosticEntry>>, val dropped: Long, val writeErrors: Long,
    val includeEnvironment: Boolean = true, val valid: () -> Boolean = { true },
    val more: Boolean = false, val diskBytes: Long = 0, val bufferedBytes: Int = 0,
) {
    val entries = files.values.flatMap { it.asReversed() }
}

/** Only application-defined names and typed metadata. Never pass a message, path, URL, account ID or script output. */
internal class Diagnostics @JvmOverloads constructor(directory: File, private val now: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val root = directory.toPath().toAbsolutePath().normalize()
    private val settings = root.resolve("log-settings.json")
    private val storage = DiagnosticStorage(root.resolve("logs"))
    private val marker = root.resolve("log-session.active")
    private var primary = false

    // Only the primary desktop instance owns this empty marker. A missing
    // shutdown can also be a power loss or forced exit. Do not infer a crash.
    fun beginSession() = synchronized(configurationLock) {
        if (primary) return@synchronized
        primary = true
        runCatching {
            val current = config
            if (current.mode == LogMode.OFF) {
                Files.deleteIfExists(marker)
            } else {
                val prior = Files.isRegularFile(marker, NOFOLLOW_LINKS) &&
                    now() - Files.getLastModifiedTime(marker, NOFOLLOW_LINKS).toMillis() in
                    0L..current.retentionDays * 86_400_000L
                Files.createDirectories(root)
                Files.deleteIfExists(marker)
                Files.createFile(marker)
                if (prior) event("application.previous.unclean")
            }
        }.onFailure { event("logs.marker.failed", it) }
        Unit
    }
    @Volatile private var policy = LogConfig.read(settings, now())
    @Volatile private var generation = 0L
    private val configurationLock = Any()
    val config get() = policy.let { if (it.mode == LogMode.DETAILED && it.untilMs > 0) it.effective(now()) else it }
    val detailed get() = config.mode == LogMode.DETAILED
    val observing get() = config.mode.let { it == LogMode.STANDARD || it == LogMode.DETAILED }

    fun setMode(mode: LogMode, minutes: Int = 15) = configure { it.change(mode, minutes, now()) }

    fun setLimits(days: Int, disk: Int, buffer: Int) = configure { it.limits(days, disk, buffer) }

    private fun configure(change: (LogConfig) -> LogConfig) = synchronized(configurationLock) {
        val next = change(config)
        next.write(settings)
        synchronized(this) {
            if (next.mode == LogMode.OFF) {
                generation++
                batch = null
            }
            policy = next
        }
        if (primary) runCatching {
            if (next.mode == LogMode.OFF) Files.deleteIfExists(marker)
            else if (Files.notExists(marker, NOFOLLOW_LINKS)) Files.createFile(marker)
        }.onFailure { event("logs.marker.failed", it) }
        ordered { storage.maintain(next, now(), force = true) }
    }

    val session = UUID.randomUUID().toString().takeLast(12)
    private val counter = AtomicLong()
    fun nextOperation() = counter.incrementAndGet()

    private class PendingBatch {
        val lines = arrayListOf<String>()
        var weight = 0
    }

    // Admission only holds this monitor for an in-memory enqueue. Reading, clearing and shutdown
    // seal the preceding batch. The filesystem is accessed by the serial writer outside the lock.
    private var batch: PendingBatch? = null
    @Volatile private var closed = false
    private var pendingBytes = 0
    private var dropped = 0L
    private var writeErrors = 0L

    fun event(name: String, failure: Throwable? = null) = record(name, failure)

    fun record(name: String, failure: Throwable? = null, elapsedMs: Long? = null, httpStatus: Int? = null,
               operation: Long? = null, item: Int? = null, count: Int? = null,
               pluginId: String? = null, member: String? = null, debug: Boolean = false,
               span: Long? = null, parent: Long? = null) {
        if (closed) return
        val epoch = generation
        val current = config
        if (current.mode == LogMode.OFF || debug && current.mode != LogMode.DETAILED) return
        if (name.length !in 1..80) return
        runCatching {
            val cancelled = failure?.isLogCancellation() == true || name.endsWith(".cancelled")
            val level = when {
                cancelled -> LogLevel.CANCEL
                debug -> LogLevel.DEBUG
                else -> logLevel(name, failure != null)
            }
            if (!current.accepts(level) || !eventName.matches(name)) return
            val status = httpStatus ?: (failure as? PackageReadFailure)?.status ?: (failure as? PluginFailure)?.responseStatus
            val line = buildString {
                append(Instant.now()).append(" [").append(level.name).append("] run=").append(session)
                if (operation != null && operation > 0) append(" op=").append(operation)
                if (item != null && item in 1..9999) append(" item=").append(item)
                if (pluginId != null && pluginId.safePluginKey()) append(" plugin=").append(pluginId)
                if (member != null && member.safeMemberKey()) append(" member=").append(member)
                if (span != null && span > 0) append(" span=").append(span)
                if (parent != null && parent > 0) append(" parent=").append(parent)
                append("  ").append(name)
                if (elapsedMs != null && elapsedMs >= 0) append(" ").append(elapsedMs).append("ms")
                if (!cancelled && status != null && status in 100..599) append(" HTTP=").append(status)
                if (!cancelled && failure != null) append(" reason=").append(failure.diagnosticReason())
                if (count != null && count >= 0) append(" count=").append(count)
                if (!cancelled && failure != null) appendFailure(failure)
                appendLine()
            }
            enqueue(line, level, name == "shutdown", epoch)
        }
    }

    @Synchronized private fun enqueue(line: String, level: LogLevel, shutdown: Boolean, epoch: Long) {
        val current = config
        if (closed || epoch != generation || !current.accepts(level)) return
        val limit = current.bufferKiB * 1024
        val weight = line.length * 2 + 128
        // Reserve part of the queue for failures. Never wait on the writer from an audio or UI callback.
        if (pendingBytes + weight > if (shutdown || level == LogLevel.ERROR) limit else limit - limit / 8) {
            dropped++
            return
        }
        val activeBatch = batch ?: PendingBatch().also { next ->
            batch = next
            writer.execute {
                synchronized(this) { if (batch === next) batch = null }
                try {
                    val active = config
                    if (generation == epoch && active.mode != LogMode.OFF) storage.write(next.lines, active, now())
                } catch (_: Exception) { writeErrors += next.lines.size }
                finally { synchronized(this) { pendingBytes -= next.weight } }
            }
        }
        activeBatch.lines.add(line)
        activeBatch.weight += weight
        pendingBytes += weight
    }

    private fun <T> ordered(clear: Boolean = false, action: () -> T): T {
        val task = synchronized(this) {
            batch = null
            if (clear) generation++
            writer.submit(Callable(action))
        }
        try { return task.get() }
        catch (failure: ExecutionException) { throw failure.cause ?: failure }
    }

    // The UI and clipboard keep a bounded page. Export streams the complete selection.
    fun snapshot(offset: Int = 0, limit: Int = 4096, matches: (DiagnosticEntry) -> Boolean = { true }): LogSnapshot {
        require(offset >= 0 && limit in 1..4096)
        val epoch = generation
        val queued = synchronized(this) { pendingBytes }
        return ordered {
            val current = config
            val instant = now()
            storage.maintain(current, instant)
            val files = linkedMapOf<String, List<DiagnosticEntry>>()
            var skipped = 0
            var left = limit
            var more = false
            for ((name, entries) in storage.read(current, instant)) {
                if (epoch != generation) break
                val rows = arrayListOf<DiagnosticEntry>()
                for (row in entries.asReversed()) {
                    if (!matches(row) || skipped++ < offset) continue
                    if (left == 0) { more = true; break }
                    rows.add(row)
                    left--
                }
                if (rows.isNotEmpty()) files[name] = rows.asReversed()
                if (more) break
            }
            LogSnapshot(files, synchronized(this) { dropped }, writeErrors,
                current.mode != LogMode.OFF, { epoch == generation }, more, storage.bytes(), queued)
        }
    }

    fun read() = snapshot().entries.map { it.raw }

    fun clear() = ordered(clear = true) {
        storage.clear()
        writeErrors = 0
        synchronized(this) { dropped = 0 }
    }

    fun export(to: File, selected: List<DiagnosticEntry>? = null, format: LogFormat = LogFormat.ZIP,
               matches: ((DiagnosticEntry) -> Boolean)? = null) {
        val target = to.canonicalFile.toPath()
        require(!storage.owns(target) && target != settings && target != marker)
        val epoch = generation
        ordered {
            val current = config
            val instant = now()
            val snapshot = LogSnapshot(emptyMap(), synchronized(this) { dropped }, writeErrors,
                current.mode != LogMode.OFF, { epoch == generation })
            exportDiagnostics(to, snapshot, selected, format, filtered = selected != null || matches != null) {
                storage.read(current, instant).map { (name, entries) ->
                    name to if (matches == null) entries else entries.filter(matches)
                }
            }
        }
    }

    override fun close() {
        synchronized(this) { closed = true }
        ordered { Unit }
        synchronized(configurationLock) {
            if (primary) runCatching { Files.deleteIfExists(marker) }
            primary = false
        }
    }
}

internal fun elapsedSince(startNanos: Long) = (System.nanoTime() - startNanos) / 1_000_000

/** Inline so both blocking workers and suspending calls keep their cancellation semantics. */
internal inline fun <T> Diagnostics?.measure(
    name: String, operation: Long? = null, item: Int? = null, started: Boolean = true,
    failureName: (Exception) -> String = { "$name.failed" }, pluginId: String? = null, member: String? = null,
    span: Long? = null, parent: Long? = null, action: () -> T,
): T {
    if (this == null || config.mode == LogMode.OFF) return action()
    val id = operation ?: nextOperation()
    val step = span ?: if (operation == null) id else nextOperation()
    val start = System.nanoTime()
    if (started) record("$name.started", operation = id, item = item,
            pluginId = pluginId, member = member, span = step, parent = parent)
    try {
        return action().also { record("$name.completed", elapsedMs = elapsedSince(start), operation = id, item = item,
            pluginId = pluginId, member = member, span = step, parent = parent) }
    } catch (e: Exception) {
        record(if (e.isLogCancellation()) "$name.cancelled" else failureName(e), e, elapsedSince(start), operation = id, item = item,
            pluginId = pluginId, member = member, span = step, parent = parent)
        throw e
    }
}

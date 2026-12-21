// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.system.ChildProcesses
import java.io.*
import java.nio.ByteBuffer
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Multiplex only bounded binary frames. No object deserialization, command-line payloads or stderr logs. */
internal class Frame(
    val id: Int, val op: String, val data: ByteArray = byteArrayOf(), val seq: Int = 0, val ticket: Long = 0,
) {
    fun write(output: DataOutputStream) = synchronized(output) {
        require(data.size <= CodaWire.LIMIT)
        output.writeInt(id)
        output.writeUTF(op)
        output.writeInt(seq)
        output.writeLong(ticket)
        output.writeInt(data.size)
        output.write(data)
        output.flush()
    }

    companion object {
        fun read(input: DataInputStream): Frame {
            val id = input.readInt()
            val op = input.readUTF().also { require(it.length <= 64) }
            val seq = input.readInt()
            val ticket = input.readLong()
            val size = input.readInt().also { require(it in 0..CodaWire.LIMIT) }
            return Frame(id, op, ByteArray(size).also { input.readFully(it) }, seq, ticket)
        }
    }
}

private const val QUEUED_BYTES = 64 * 1024 * 1024
// A replacement must boot successfully before its predecessor can be retired.
private fun contextLimit(lx: Boolean) = if (lx) CustomSourceScript.MAX_SAVED + 1 else 16

/** A child JVM per engine family, started lazily. Engine failures never replay calls. */
internal class WorkerPool(private val lx: Boolean = false) : AutoCloseable {
    companion object {
        private val workers = ChildProcesses()
        private val uiJarPrefixes = listOf(
            "skiko-awt", "material-icons-", "material3-desktop-", "material-desktop-",
            "material-ripple-desktop-", "material3-ripple-desktop-", "foundation-layout-desktop-",
            "foundation-desktop-", "ui-desktop-", "ui-text-desktop-", "ui-graphics-desktop-",
            "ui-skiko-desktop-", "ui-tooling-preview-desktop-", "ui-backhandler-desktop-",
            "ui-geometry-desktop-", "ui-unit-desktop-", "ui-util-desktop-",
            "animation-desktop-", "animation-core-desktop-", "haze-", "core-3.",
        )
        private val filteredClasspath by lazy {
            val raw = System.getProperty("coda.classpath", System.getProperty("java.class.path"))
            val entries = raw.split(File.pathSeparatorChar)
            val kept = entries.filter { entry ->
                if (!entry.endsWith(".jar", ignoreCase = true)) return@filter true
                val name = File(entry).name.lowercase()
                uiJarPrefixes.none { name.startsWith(it) }
            }
            if (kept.isNotEmpty()) kept.joinToString(File.pathSeparator) else raw
        }

        internal fun workerClasspath(): String = filteredClasspath
        fun liveWorkers() = workers.snapshot()
        fun hasWorkers() = !workers.isEmpty()
    }
    private var child: Child? = null
    private var closed = false
    // Start only the shared, empty bridge. No QuickJS context, script code,
    // permissions or network activity until open() receives a real request.
    @Synchronized fun prepare(): Boolean {
        if (closed || child?.alive?.get() == true) return false
        val prepared = Child(contextLimit(lx), ::scheduleRetirement, warm = !lx)
        child = prepared
        scheduleRetirement(prepared)
        return true
    }
    @Synchronized fun open(receive: (Frame) -> Unit): Link {
        check(!closed)
        val current = child?.takeIf { it.alive.get() } ?: Child(contextLimit(lx), ::scheduleRetirement).also { child = it }
        return current.open(receive)
    }

    // A removed or failed plugin must not leave its entire JVM resident forever.
    // Keep the worker warm for reloads. Never retire a live script or replay its calls.
    private fun scheduleRetirement(candidate: Child) {
        val generation = candidate.generation
        CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS).execute {
            retireUnused(candidate, generation)
        }
    }

    // A sustained minimize has already provided the grace period. Detach only
    // an empty process under the same lock as open(), then wait outside it.
    fun retireUnused(keepPrepared: Boolean = false): Boolean = retireUnused(null, 0, keepPrepared)

    private fun retireUnused(expected: Child?, generation: Int, keepPrepared: Boolean = false): Boolean {
        val idle = synchronized(this) {
            val current = child ?: return false
            if (keepPrepared && current.generation == 0) return false
            if (!current.unused || expected != null && (current !== expected || current.generation != generation)) return false
            child = null
            current
        }
        idle.stop()
        return true
    }

    @Synchronized override fun close() {
        closed = true
        child?.stop()
        child = null
    }

    internal class Link(private val owner: Child, val id: Int, val receive: (Frame) -> Unit) : AutoCloseable {
        fun send(operation: String, data: ByteArray) = owner.send(Frame(id, operation, data))
        fun acknowledge(request: Frame, data: ByteArray) = owner.send(Frame(id, "ack", data, ticket = request.ticket))
        override fun close() = owner.detach(this)
    }

    internal class Child(private val limit: Int, private val onIdle: (Child) -> Unit, warm: Boolean = false) {
        val unused get() = links.isEmpty()
        val generation get() = ids.get()
        val alive = AtomicBoolean(true)
        private val ids = AtomicInteger()
        private val links = ConcurrentHashMap<Int, Link>()
        private val queue = ArrayBlockingQueue<Frame>(256)
        private val budget = Semaphore(QUEUED_BYTES)
        private val process: Process
        private val writer: Thread
        private val shutdown = Thread({ stop() }, "plugin-shutdown")

        init {
            val bin = File(System.getProperty("java.home"), "bin")
            val java = when {
                File.separatorChar != '\\' -> File(bin, "java")
                File(bin, "CodaVM.exe").isFile -> File(bin, "CodaVM.exe")
                else -> File(bin, "java.exe") // Standalone development JDK
            }
            val builder = ProcessBuilder(java.path, "-Xms8m", "-Xmx256m", "-Xss1m", "-XX:ActiveProcessorCount=2",
                // Scripts run in QuickJS. Keep the small JVM bridge on the low-overhead compiler.
                "-XX:TieredStopAtLevel=1", "-XX:MinHeapFreeRatio=15", "-XX:MaxHeapFreeRatio=30", "-XX:-ShrinkHeapInSteps",
                "-XX:+ExitOnOutOfMemoryError", "-XX:ErrorFile=" + if (File.separatorChar == '\\') "NUL" else "/dev/null", "-XX:-CreateCoredumpOnCrash", "-XX:+UseSerialGC",
                "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", workerClasspath(),
                WorkerMain::class.java.name).redirectError(ProcessBuilder.Redirect.DISCARD)
            // The Windows launcher identifies a pipe-only worker by its
            // final argument (the class name) and detaches the console.
            if (warm) builder.command().add(1, "-Dcoda.worker.prepare=true")
            builder.environment().keys.removeIf {
                it.uppercase() !in setOf("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "LANG", "LC_ALL", "TZ")
            }
            process = builder.start()
            workers.add(process)
            Runtime.getRuntime().addShutdownHook(shutdown)
            writer = scriptThread(Runnable {
                val out = DataOutputStream(process.outputStream.buffered(65536))
                try {
                    while (alive.get()) {
                        val frame = queue.take()
                        frame.write(out)
                        budget.release(frame.data.size)
                    }
                } catch (_: Exception) { stop() }
            }, "plugin-ipc-write")
            writer.start()
            scriptThread(Runnable {
                val input = DataInputStream(process.inputStream.buffered(65536))
                try {
                    while (alive.get()) {
                        val frame = Frame.read(input)
                        val link = links[frame.id] ?: continue
                        link.receive(frame)
                    }
                } catch (_: Exception) { stop() }
            }, "plugin-ipc-read").start()
        }

        fun open(receive: (Frame) -> Unit): Link {
            if (links.size >= limit) throw PluginFailure("busy", "活动插件过多")
            val id = ids.incrementAndGet()
            val link = Link(this, id, receive)
            links[id] = link
            if (!alive.get()) {
                links.remove(id)
                throw CodaCalls.lost()
            }
            return link
        }

        fun send(frame: Frame) {
            if (!alive.get()) throw CodaCalls.lost()
            if (frame.data.size > CodaWire.LIMIT || !budget.tryAcquire(frame.data.size))
                throw PluginFailure("busy", "插件传输已满")
            if (!queue.offer(frame)) {
                budget.release(frame.data.size)
                throw PluginFailure("busy", "插件队列已满")
            }
        }

        fun detach(link: Link) {
            if (links.remove(link.id, link) && alive.get()) {
                runCatching { send(Frame(link.id, "close")) }.onFailure { stop() }
                if (unused) onIdle(this)
            }
        }

        fun stop() {
            if (!alive.compareAndSet(true, false)) return
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdown) }
            process.destroyForcibly()
            try { process.waitFor(1, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            finally { workers.remove(process) }
            writer.interrupt()
            queue.clear()
            links.values.forEach { runCatching { it.receive(Frame(it.id, "runtime_lost")) } }
            links.clear()
        }
    }
}

internal object WorkerMain {
    private val out = DataOutputStream(FileOutputStream(FileDescriptor.out).buffered(65536))
    private val budget = Semaphore(QUEUED_BYTES)
    private val running = Semaphore(3, true)
    private val contexts = ConcurrentHashMap<Int, Context>()
    private val watchdogLock = Object()
    private val coda by lazy { resource("coda") }
    private val lx by lazy { resource("lx") }
    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/plugins/$name-host.js")).use { it.readBytes() }

    internal fun wakeWatchdog() {
        synchronized(watchdogLock) { watchdogLock.notifyAll() }
    }

    @JvmStatic fun main(args: Array<String>) {
        val input = DataInputStream(System.`in`.buffered(65536))
        if (java.lang.Boolean.getBoolean("coda.worker.prepare")) {
            // Prime the bundled application resources and the JVM's first
            // use of secure randomness. No plugin data or context yet.
            check(coda.isNotEmpty())
            System.loadLibrary("quickjs-java-wrapper")
            java.util.UUID.randomUUID()
            CodaWire.args(1)
        }
        // Parent death closes stdin. A native turn that misses its interrupt also kills only this JVM.
        scriptThread(Runnable {
            while (true) {
                var minWaitMs = Long.MAX_VALUE
                for (ctx in contexts.values) {
                    if (ctx.expired()) Runtime.getRuntime().halt(78)
                    if (ctx.nearingExpiry()) ctx.interruptActive()
                    val remaining = ctx.millisUntilNearingExpiry()
                    if (remaining < minWaitMs) minWaitMs = remaining
                }
                if (minWaitMs == Long.MAX_VALUE) {
                    synchronized(watchdogLock) {
                        val hasActive = contexts.values.any { it.millisUntilNearingExpiry() != Long.MAX_VALUE }
                        if (!hasActive) watchdogLock.wait()
                    }
                } else {
                    synchronized(watchdogLock) {
                        watchdogLock.wait(minWaitMs.coerceIn(25L, 250L))
                    }
                }
            }
        }, "plugin-watchdog").start()
        try {
            while (true) {
                val frame = Frame.read(input)
                if (frame.op == "load" || frame.op == "lx-load") {
                    val isLx = frame.op == "lx-load"
                    val limit = contextLimit(isLx)
                    // close is ordered before the next load, but releases QuickJS on its own thread.
                    // Closing contexts have closed=true so request() throws immediately without waiting on stdin.
                    if (contexts.size >= limit) {
                        for (closing in contexts.values.filter { it.isLx == isLx && it.closed }) {
                            closing.awaitRelease()
                            if (contexts.size < limit) break
                        }
                    }
                    if (contexts.size >= limit) {
                        Frame(frame.id, "busy").write(out)
                        continue
                    }
                    require(contexts.putIfAbsent(frame.id, Context(frame.id, isLx)) == null)
                }
                contexts[frame.id]?.accept(frame)
            }
        } finally { Runtime.getRuntime().halt(0) }
    }

    internal class Context(
        val id: Int, val isLx: Boolean, private val quota: Semaphore = budget,
        private val send: (Frame) -> Unit = { it.write(out) },
    ) {
        private val runner = ScheduledThreadPoolExecutor(1) { scriptThread(it, "qjs-$id") }.apply {
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
        // All synchronous JS calls use seq=0, so it cannot identify an IPC response.
        private var ticket = 0L
        private var response: CompletableFuture<ByteArray>? = null
        private var queuedBytes = 0
        private val timers = mutableMapOf<Int, ScheduledFuture<*>>()
        private var reportedTimers = false
        @Volatile private var started = Long.MAX_VALUE
        fun nearingExpiry(): Boolean {
            val before = started
            return before != Long.MAX_VALUE && System.nanoTime() - before > 5_500_000_000L
        }
        fun expired(): Boolean {
            val before = started
            return before != Long.MAX_VALUE && System.nanoTime() - before > 7_000_000_000L
        }
        fun millisUntilNearingExpiry(): Long {
            val before = started
            if (before == Long.MAX_VALUE) return Long.MAX_VALUE
            val remaining = 5_500_000_000L - (System.nanoTime() - before)
            return if (remaining <= 0L) 0L else (remaining + 999_999L) / 1_000_000L
        }
        @Volatile var closed = false
            private set
        fun awaitRelease() = runner.awaitTermination(1, TimeUnit.SECONDS)
        @Volatile private var engine: CodaWorker? = null
        @Volatile private var legacy: LxWorker? = null
        fun interruptActive() {
            engine?.interrupt()
            legacy?.interrupt()
        }

        @Synchronized fun accept(frame: Frame) {
            if (closed) return
            when (frame.op) {
                "ack" -> if (frame.ticket == ticket) response?.complete(frame.data)
                "close" -> close()
                else -> {
                    if (runner.queue.size > 640 || !quota.tryAcquire(frame.data.size)) {
                        send(Frame(id, "busy"))
                        close()
                        return
                    }
                    queuedBytes += frame.data.size
                    runner.execute { if (dequeue(frame.data.size)) turn(frame) }
                }
            }
        }

        @Synchronized private fun dequeue(size: Int): Boolean {
            if (closed) return false // close already returned this reservation
            queuedBytes -= size
            quota.release(size)
            return true
        }

        private fun request(method: String, seq: Int, data: ByteArray): String {
            // The parent can retire an idle source as soon as settle is
            // delivered. Report timers created by this call before that.
            if (method == "settle") reportTimers()
            val reply = CompletableFuture<ByteArray>()
            val next = synchronized(this) {
                check(!closed)
                response = reply
                ++ticket
            }
            try {
                send(Frame(id, method, data, seq, next))
                return reply.get(5, TimeUnit.SECONDS).decodeToString()
            } finally {
                synchronized(this) { response = null }
            }
        }

        private fun schedule(timer: Int, delay: Long?) {
            timers.remove(timer)?.cancel(false)
            if (delay == null || closed) return
            require(timers.size < 512)
            timers[timer] = runner.schedule({
                timers.remove(timer)
                if (!closed) turn(Frame(id, "timer", CodaWire.args(timer)))
            }, delay, TimeUnit.MILLISECONDS)
        }

        // Only the script runner touches the timer map. A repeating timer
        // removes and re-arms itself in one turn. Keep it busy throughout,
        // without a round trip or notification on every tick.
        private fun reportTimers() {
            val pending = timers.isNotEmpty()
            if (pending == reportedTimers || closed) return
            send(Frame(id, "timerState", seq = if (pending) 1 else 0))
            reportedTimers = pending
        }

        private fun turn(frame: Frame) {
            if (closed) return
            running.acquire()
            // Publish started before rechecking closed so close() and turn() cannot both miss the transition.
            started = System.nanoTime()
            wakeWatchdog()
            try {
                if (closed) return
                val deadline = started + 5_000_000_000L
                if (isLx) {
                    if (legacy == null) legacy = LxWorker(lx)
                    val packet = ByteBuffer.wrap(frame.data)
                    val metadataSize = packet.int.also { require(it in 0..packet.remaining()) }
                    val metadata = ByteArray(metadataSize).also { packet.get(it) }.decodeToString()
                    val body = ByteArray(packet.remaining()).also { packet.get(it) }
                    val result = legacy!!.execute(frame.op.removePrefix("lx-"), metadata, body, deadline)
                    send(Frame(id, "events", result))
                } else {
                    if (engine == null) engine = CodaWorker(coda, ::schedule, ::request)
                    engine!!.run(frame.op, frame.data, deadline)
                    reportTimers()
                }
            } catch (_: Throwable) {
                if (!closed) send(Frame(id, if (System.nanoTime() - started >= 5_000_000_000L) "timeout" else "script"))
                close()
            } finally {
                started = Long.MAX_VALUE
                running.release()
            }
        }

        @Synchronized private fun close() {
            if (closed) return
            closed = true
            response?.cancel(false)
            if (started != Long.MAX_VALUE) engine?.interrupt()
            legacy?.interrupt()
            // A task taken by the runner but not yet in dequeue is still accounted for here.
            runner.queue.clear()
            quota.release(queuedBytes)
            queuedBytes = 0
            runner.execute {
                started = System.nanoTime()
                wakeWatchdog()
                try {
                    engine?.close()
                    legacy?.close()
                } finally {
                    started = Long.MAX_VALUE
                    engine = null
                    legacy = null
                    contexts.remove(id, this)
                    runner.shutdownNow()
                }
            }
        }
    }
}

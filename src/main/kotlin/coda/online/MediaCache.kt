// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.StreamLease
import coda.core.StreamProblem
import coda.library.GeneratedAsset
import coda.library.ManagedFolder
import coda.network.publicDns
import coda.system.MusicHttp
import coda.network.publicHttpClient
import coda.playback.QishuiAudio
import coda.playback.decryptQishui
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import okhttp3.*
import java.io.*
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private val ETAG_PATTERN = Regex("\"[!#-~]*\"")
private val CONTENT_RANGE_PATTERN = Regex("""bytes (\d+)-(\d+)/(\d+)""")
private val RANGE_PATTERN = Regex("bytes=([0-9]*)-([0-9]*)")
private const val HANDOFF_MS = 30_000L
private const val IDLE_MS = 900_000L

/** One sequential spool per authorization. A seek ahead of the producer has
 * its own bounded Range read. No CDN URL, signing material or key in handles. */
internal class MediaCache(
    private val directory: File, dns: Dns, private val now: () -> Long,
    private val managed: ManagedFolder?,
    private val limitMiB: () -> Int,
) : AutoCloseable {
    constructor(directory: File, dns: Dns, now: () -> Long, limitMiB: () -> Int) :
        this(directory, dns, now, null, limitMiB)
    constructor(directory: File, managed: ManagedFolder? = null, limitMiB: () -> Int = { 768 }) :
        this(directory, publicDns, System::currentTimeMillis, managed, limitMiB)

    @Volatile internal var networkCost: () -> Boolean? = { coda.system.meteredNetwork() }
    private var proxy: HttpServer? = null
    @Volatile internal var proxyBase: String? = null
        private set
    private inner class Transfers {
        val readers = pool("reader", 10)
        val writers = pool("producer", 4)
    }
    private val transfers = lazy { Transfers() }
    private val entries = ConcurrentHashMap<String, Lease>()
    private val dispatcher = lazy { Dispatcher() }
    private val http by lazy {
        OkHttpClient.Builder().dispatcher(dispatcher.value).connectionPool(publicHttpClient.connectionPool).dns(dns)
            .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .readTimeout(20, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).build().let(::MusicHttp)
    }
    private val closed = AtomicBoolean()

    init {
        if (managed == null) directory.mkdirs()
        if (usableDirectory()) directory.listFiles()?.forEach { file ->
            if (GeneratedAsset.Media.owns(file.toPath()) && Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS)) file.delete()
        }
    }

    private fun usableDirectory() = if (managed == null) Files.isDirectory(directory.toPath(),LinkOption.NOFOLLOW_LINKS)
        else managed.matches(directory.toPath())

    // Called only under the lease/close monitor, after authorization. Local playback
    // and direct artwork/probe requests need no listening socket.
    private fun startProxy(): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16)
        server.executor = transfers.value.readers
        server.createContext("/") { exchange ->
            exchange.use {
                try {
                    val target = entries[exchange.requestURI.rawPath.removePrefix("/")]
                    if (exchange.requestMethod !in listOf("GET", "HEAD") || exchange.requestURI.rawQuery != null ||
                        !exchange.remoteAddress.address.isLoopbackAddress || target == null || !target.valid())
                        exchange.sendResponseHeaders(404, -1)
                    else target.serve(exchange)
                } catch (_: Exception) { if (exchange.responseCode < 0) runCatching { exchange.sendResponseHeaders(502, -1) } }
            }
        }
        try {
            server.start()
        } catch (failure: Throwable) {
            server.stop(0)
            throw failure
        }
        proxy = server
        return "http://127.0.0.1:${server.address.port}/".also { proxyBase = it }
    }

    private fun pool(name: String, size: Int) = ThreadPoolExecutor(size, size, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        ThreadFactory { task -> Thread(task, "Coda media $name").apply { isDaemon = true } }).apply { allowCoreThreadTimeOut(true) }

    private fun <T> fetch(
        url: String, verify: (String) -> Unit, calls: MutableSet<Call>? = null,
        range: String? = null, validator: String? = null, consume: (Response) -> T,
    ): T {
        check(!closed.get())
        var request = Request.Builder().url(url).header("User-Agent", coda.core.Product.mediaUserAgent)
            .header("Accept-Encoding", "identity").apply {
            if (range != null) header("Range", range)
            if (validator != null) header("If-Range", validator)
        }.build()
        repeat(6) {
            val address = request.url
            require(address.username.isEmpty() && address.password.isEmpty() && address.fragment == null)
            val call = http.newCall(request)
            check(!closed.get())
            calls?.add(call)
            try {
                verify(address.toString())
                call.execute().use { response ->
                    if (!response.isRedirect) {
                        require(response.header("Content-Encoding", "identity").equals("identity", true))
                        return consume(response)
                    }
                    val next = response.header("Location")?.let(address::resolve) ?: error("媒体重定向无效")
                    require(!address.isHttps || next.isHttps)
                    request = request.newBuilder().url(next).build()
                }
            } finally { calls?.remove(call) }
        }
        error("重定向次数过多")
    }

    /** User-initiated LX latency check. Never follow a redirect without rechecking the grant. */
    fun probe(url: String, verify: (String) -> Unit) = fetch(url,verify,range = "bytes=0-8191") {
        require(it.code in setOf(200,206))
        val head = it.body.byteStream().readNBytes(64)
        verify(url)
        val header = head.toString(Charsets.ISO_8859_1)
        require(head.size >= 12 && (listOf("fLaC","OggS","RIFF","ID3","MAC ","wvpk","FORM","DSD ").any(header::startsWith) ||
            header.startsWith("ftyp",4) || head[0].toInt() == -1 && (head[1].toInt() and 224) == 224)) {
            "音频服务器未返回可识别的音频头"
        }
    }

    fun picture(url: String, verify: (String) -> Unit): ByteArray = fetch(url, verify) {
        require(it.isSuccessful)
        val bytes = it.body.byteStream().readNBytes(8_388_609)
        require(bytes.size <= 8_388_608)
        verify(url)
        bytes
    }

    @Synchronized fun lease(
        binding: Set<String>, url: String, scheme: String?, key: String, whole: Boolean,
        expiresAtMs: Long? = null, verify: (String) -> Unit,
    ): String {
        check(!closed.get())
        verify(url)
        require(url.length in 1..16384 && '#' !in url && key.length <= 16384)
        require(when (scheme) {
            null -> key.isEmpty()
            "qishui" -> key.isNotBlank() && key.length <= 8192
            "qmc" -> true
            else -> false
        }) { "音频加密信息无效" }
        val expiry = minOf(expiresAtMs ?: Long.MAX_VALUE, resourceExpiry(url) ?: Long.MAX_VALUE)
        require(expiry > now()) { "播放地址已过期" }
        check(usableDirectory()) { "播放临时目录不可用" }
        trim(reserving = true)
        require(entries.size < 20) { "播放连接繁忙" }
        val value = Lease(binding.toSet(), url, scheme, key, whole, expiry, verify)
        val base = proxyBase ?: startProxy()
        entries[value.token] = value
        return base + value.token
    }

    private fun entry(url: String): Lease? {
        val base = proxyBase ?: return null
        if (!url.startsWith(base)) return null
        return entries[url.removePrefix(base)]?.takeIf { it.valid() }
    }

    fun complete(url: String) = limitMiB() > 0 && entry(url)?.complete == true
    fun audioBytes(url: String) = entry(url)?.audioBytes
    fun valid(url: String) = entry(url) != null
    // A rejected, unpublished probe has no other consumer. Stop its producer
    // before asking the same script for a different resource.
    fun discard(url: String) {
        val base = proxyBase ?: return
        if (url.startsWith(base)) entries[url.removePrefix(base)]?.expire()
    }
    fun bufferedBytes(idleOnly: Boolean = false) = entries.values.sumOf {
        if (idleOnly && it.users.get() != 0) 0L else it.available
    }
    fun revoke(source: String) { entries.values.filter { source in it.sources }.forEach { it.expire() } }
    fun clearUnused() { entries.values.forEach { it.retireIdle() } }

    // A decoder may make several requests. A download still needs its lease
    // while inspecting and publishing a completed file. Neither use overrides
    // a revoked account, an expired URL or an upstream failure.
    fun hold(url: String): StreamLease {
        val value = checkNotNull(entry(url)) { "音频授权已失效" }
        value.acquire()
        val released = AtomicBoolean()
        return object : StreamLease {
            override val problem get() = value.problem
            override fun close() { if (released.compareAndSet(false, true)) value.release() }
        }
    }

    @Synchronized fun trim(reserving: Boolean = false) {
        if (entries.isEmpty()) {
            // Only a later maintenance sweep may close an empty listener.
            // The lease monitor also guards its restart on the next request.
            if (!reserving && proxy != null && transfers.value.readers.activeCount == 0 &&
                transfers.value.writers.activeCount == 0) stopProxy()
            return
        }
        val budget = limitMiB().coerceIn(0, 30_000).toLong() shl 20
        val inactive = entries.values.filter { it.users.get() == 0 }.sortedBy { it.touched }
        var total = bufferedBytes()
        val stamp = now()
        for (old in inactive) {
            val full = entries.size > (if (reserving) 11 else 12)
            // Even with reuse off, allow the brief handoff from a quality
            // probe to playback. Do not advertise that data as a cached copy.
            val stale = stamp - old.touched >= (if (budget == 0L) HANDOFF_MS else IDLE_MS)
            if (!full && !stale && !old.failed && stamp < old.expiry && (budget == 0L || total <= budget)) continue
            if (old.retireIdle()) total -= old.available
        }
    }
    private fun stopProxy() {
        proxyBase = null
        proxy?.stop(0)
        proxy = null
    }

    @Synchronized override fun close() {
        if (!closed.compareAndSet(false, true)) return
        entries.values.forEach { it.expire() }
        stopProxy()
        if (transfers.isInitialized()) {
            transfers.value.writers.shutdownNow()
            transfers.value.readers.shutdownNow()
        }
        if (dispatcher.isInitialized()) dispatcher.value.cancelAll()
    }

    private inner class Lease(
        val sources: Set<String>, val target: String, val scheme: String?, val key: String,
        val whole: Boolean, val expiry: Long, val verify: (String) -> Unit,
    ) {
        val token = UUID.randomUUID().toString()
        private val file = File(directory, "$token.spool")
        private val decoded = File(directory, "$token-clear.spool")
        private val max = if (scheme == null) 1024L shl 20 else 512L shl 20
        val users = AtomicInteger()
        private val unrestricted = AtomicInteger()
        @Volatile private var guarded = false
        @Volatile private var deferred = false
        @Volatile private var nextCostCheck = 0L

        // Stop the upstream producer even for whole-file decryption, where no
        // downstream byte has become available. Never revoke a shared player.
        private fun checkCost() {
            if (!guarded || complete || failed || unrestricted.get() > 0) return
            val stamp = System.nanoTime()
            if (nextCostCheck != 0L && stamp - nextCostCheck < 0) return
            nextCostCheck = stamp + 1_000_000_000L
            if (networkCost() != false && unrestricted.get() == 0 && !complete) {
                deferred = true
                expire()
            }
        }
        private val started = AtomicBoolean()
        private val calls = ConcurrentHashMap.newKeySet<Call>()
        private val seeks = Semaphore(2)
        @Volatile private var rangesRejected = false
        @Volatile var touched = now()
        @Volatile var available = 0L
        @Volatile var complete = false
        @Volatile private var length = -1L
        val audioBytes get() = length.takeIf { it > 0 }
        @Volatile private var status = 0
        @Volatile var problem: StreamProblem? = null
            private set
        @Volatile var failed = false
        private val changed = Object()
        private var total = -1L
        private var etag: String? = null
        @Volatile private var cachedTag: String? = null
        private var qmc = if (scheme == "qmc" && key.isNotEmpty()) QmcCipher.fromEkey(key) else null
        private val aes = if (scheme == "qishui") QishuiAudio.key(key).let {
            try { SecretKeySpec(it, "AES") } finally { it.fill(0) }
        } else null
        private var layout: QishuiMap.QishuiLayout? = null
        private var audioEnd: Long? = null

        @Synchronized fun acquire() {
            check(!failed && entries[token] === this) { "音频授权已失效" }
            users.incrementAndGet()
        }

        fun release() {
            touched = now()
            if (users.decrementAndGet() == 0 && failed) cleanup()
        }

        fun retireIdle(): Boolean {
            synchronized(this) {
                if (users.get() != 0 || !entries.remove(token, this)) return false
            }
            expire()
            return true
        }

        fun valid(): Boolean {
            if (failed || entries[token] !== this || now() >= expiry) {
                expire()
                return false
            }
            if (users.get() == 0 && now() - touched >= (if (limitMiB() <= 0) HANDOFF_MS else IDLE_MS) && retireIdle()) return false
            return try { verify(target); true } catch (_: Exception) { expire(); false }
        }

        private fun checkAccess() {
            checkCost()
            check(valid()) { "音频授权已经失效" }
        }

        private fun <T> request(range: String?, consume: (Response) -> T): T =
            fetch(target, { hop -> checkAccess(); if (hop != target) verify(hop) }, calls, range,
                if (range == null) null else etag) {
                // Once the producer has published a length, a separate reader's
                // range response must not replace the producer's terminal status.
                if (!it.isSuccessful && length < 0) status = it.code
                val current = it.header("ETag")?.takeIf { tag -> tag.length < 256 && ETAG_PATTERN.matches(tag) }
                if (etag != null && current != null && current != etag) {
                    expire()
                    throw IOException("媒体文件已变化")
                }
                if (total < 0) etag = current
                consume(it)
            }

        fun expire() {
            entries.remove(token, this)
            failed = true
            calls.forEach { it.cancel() }
            synchronized(changed) { changed.notifyAll() }
            cleanup()
        }

        private fun cleanup() {
            if (managed != null && !usableDirectory()) return
            file.delete()
            decoded.delete()
        }

        private fun publish(count: Long) {
            synchronized(changed) { available = count; changed.notifyAll() }
        }

        /** Like Android PluginMedia, a keyless QMC can carry its own authorized
         * key. A 200 is the entire recording, not the requested suffix. */
        private fun embedded() {
            request("bytes=-16384") { response ->
                if (response.code in setOf(400, 405, 416)) {
                    // Some origins reject suffix ranges even though a full GET is supported.
                    status = 0
                    return@request
                }
                if (response.code == 200) {
                    spool(response, forceWhole = true)
                    return@request
                }
                val region = response.region(max)
                require(region.start == maxOf(0L, region.total - 16384) && region.end == region.total)
                val bytes = response.body.byteStream().readNBytes(16385)
                require(bytes.size.toLong() == region.end - region.start)
                total = region.total
                inspectTail(bytes)
            }
        }

        private fun inspectTail(tail: ByteArray) {
            val (material, end) = requireNotNull(QmcCipher.embedded(tail, total))
            require(end > 0L)
            qmc = QmcCipher.fromEkey(material)
            audioEnd = end
        }

        private fun produce() {
            try {
                checkAccess()
                if (scheme == "qmc" && qmc == null && !whole) embedded()
                if (length < 0) request(null) { spool(it, whole || scheme == "qmc" && qmc == null) }
            } catch (failure: Exception) {
                // Publish before waking the local reader. Cancellation and grant
                // revocation must never be diagnosed as network trouble.
                if (!failed && !deferred) problem = when {
                    status == 429 -> StreamProblem.RateLimited
                    status in 500..599 -> StreamProblem.Unavailable
                    failure is java.net.UnknownHostException -> StreamProblem.Dns
                    failure is javax.net.ssl.SSLException -> StreamProblem.Tls
                    failure is InterruptedIOException -> StreamProblem.Timeout
                    failure is java.net.ProtocolException || failure is EOFException -> StreamProblem.Incomplete
                    failure is java.net.SocketException -> StreamProblem.Connection
                    else -> null
                }
                expire()
            } finally { if (failed) cleanup() }
        }

        private fun spool(response: Response, forceWhole: Boolean) {
            require(response.code == 200 && response.header("Content-Range") == null)
            val body = response.body
            val declared = body.contentLength()
            require(declared <= max && (total < 0 || declared < 0 || total == declared))
            if (declared > 0) total = declared
            val input = body.byteStream()
            var count = 0L
            check(usableDirectory()) { "播放临时目录不可用" }
            Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.WRITE,
                java.nio.file.StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS).use { out ->
                if (qmc != null) {
                    val header = input.readNBytes(minOf(12L, audioEnd ?: 12L).toInt())
                    qmc!!.verifyHeader(header)
                    out.write(header)
                    count = header.size.toLong()
                }
                if (!forceWhole && total > 0 && aes != null) {
                    val prefix = QishuiMap.prefix(input, total, ::checkAccess)
                    out.write(prefix)
                    count = prefix.size.toLong()
                    layout = QishuiMap.layout(prefix, total)
                }
                val progressive = !forceWhole && total > 0 && (aes == null || layout != null) &&
                    (scheme != "qmc" || qmc != null)
                if (progressive) {
                    length = audioEnd ?: total
                    if (count > 0) publish(minOf(count, length))
                }
                val bytes = ByteArray(65536)
                while (true) {
                    val n = input.read(bytes)
                    if (n < 0) break
                    checkAccess()
                    require(count + n <= max)
                    // Never append the recognized key trailer to the reusable spool.
                    val retain = minOf(n.toLong(), ((audioEnd ?: max) - count).coerceAtLeast(0)).toInt()
                    out.write(bytes, 0, retain)
                    count += n
                    if (progressive) publish(minOf(count, length))
                }
            }
            if (total > 0 && count < total) throw EOFException()
            require(count > 0 && (total < 0 || total == count))
            total = count
            checkAccess()
            if (managed != null) check(usableDirectory() && Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS)) {
                "播放临时目录已改变"
            }
            if (scheme == "qmc" && qmc == null) RandomAccessFile(file, "r").use {
                val tail = ByteArray(minOf(total, 16384).toInt())
                it.seek(total - tail.size)
                it.readFully(tail)
                inspectTail(tail)
                val limit = requireNotNull(audioEnd)
                it.seek(0)
                val header = ByteArray(minOf(12, limit).toInt())
                it.readFully(header)
                qmc!!.verifyHeader(header)
                RandomAccessFile(file, "rw").use { writable -> writable.setLength(limit) }
            }
            if (aes != null && layout == null) {
                decryptQishui(file, decoded, key)
                require(decoded.length() == total)
                if (managed == null || usableDirectory()) file.delete()
            }
            checkAccess()
            length = audioEnd ?: total
            publish(length)
            complete = true
        }

        private fun awaitData(offset: Long) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45)
            synchronized(changed) {
                while (!failed && (length < 0 || available <= offset && available < length)) {
                    check(System.nanoTime() < deadline && now() < expiry)
                    changed.wait(500)
                    checkCost()
                }
            }
        }

        private fun send(exchange: HttpExchange, bytes: ByteArray, offset: Long, size: Int) {
            checkAccess()
            qmc?.apply(bytes, offset, size)
            layout?.decrypt(bytes, offset, size, requireNotNull(aes))
            exchange.responseBody.write(bytes, 0, size)
        }

        /** A true seek must not wait for the sequential spool to catch up.
         * Never splice unverified remote bytes into that cache. */
        private fun seek(exchange: HttpExchange, region: LongRange): Boolean =
            request("bytes=${region.first}-${region.last}") { response ->
                // A valid full transfer can still be in progress on a server
                // that rejects Range. Fall back before committing any bytes.
                if (response.code == 400 || response.code == 405 || response.code == 416) {
                    rangesRejected = true
                    return@request false
                }
                val upstream = response.region(max)
                require(upstream.total == total && upstream.start <= region.first && upstream.end > region.last)
                if (available > region.first) return@request false
                val source = response.body.byteStream()
                val buffer = ByteArray(65536)
                var cursor = upstream.start
                while (cursor <= region.last) {
                    checkAccess()
                    val discard = cursor < region.first
                    val end = if (discard) region.first else region.last + 1
                    val n = source.read(buffer, 0, minOf(end - cursor, buffer.size.toLong()).toInt())
                    require(n > 0)
                    if (!discard) send(exchange, buffer, cursor, n)
                    cursor += n
                }
                true
            }

        fun serve(exchange: HttpExchange) {
            val limited = exchange.requestHeaders.getFirst("X-Coda-Unmetered") == "1"
            acquire()
            if (limited) guarded = true else unrestricted.incrementAndGet()
            try {
                checkCost()
                if (deferred) {
                    exchange.responseHeaders.set("X-Coda-Deferred","1")
                    exchange.sendResponseHeaders(412,-1)
                    return
                }
                checkAccess()
                if (started.compareAndSet(false, true)) {
                    try { transfers.value.writers.execute(::produce) } catch (e: RejectedExecutionException) { expire(); throw e }
                }
                awaitData(0)
                if (failed) {
                    if (deferred) {
                        exchange.responseHeaders.set("X-Coda-Deferred","1")
                        exchange.sendResponseHeaders(412,-1)
                        return
                    }
                    exchange.sendResponseHeaders(status.takeIf { it in 400..599 } ?: 502, -1)
                    return
                }
                checkAccess()
                // Validate once before opening another reader. Do not hit the
                // filesystem for each audio block on an already-open handle.
                val local = if (aes != null && layout == null) decoded else file
                if (managed != null && (!usableDirectory() || !Files.isRegularFile(local.toPath(),LinkOption.NOFOLLOW_LINKS))) {
                    expire()
                    exchange.sendResponseHeaders(502, -1)
                    return
                }
                // Persist only a scoped digest in the downloader sidecar, never
                // the authorization handle, signed query, or raw origin validator.
                val tag = cachedTag ?: etag?.let { upstream ->
                    val uri = java.net.URI(target)
                    val identity = listOf(sources.sorted().joinToString(), uri.scheme, uri.rawAuthority, uri.rawPath, scheme, length, upstream)
                    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity.joinToString("\u0000").toByteArray())
                    "\"${java.util.HexFormat.of().formatHex(digest)}\"".also { cachedTag = it }
                }
                val range = exchange.requestHeaders.getFirst("Range")?.takeIf {
                    val previous = exchange.requestHeaders.getFirst("If-Range")
                    previous == null || previous == tag
                }
                val region = byteRange(range, length)
                val headers = exchange.responseHeaders
                if (region == null || (exchange.requestHeaders["Range"]?.size ?: 0) > 1) {
                    headers.set("Content-Range", "bytes */$length")
                    exchange.sendResponseHeaders(416, -1)
                    return
                }
                val size = region.last - region.first + 1
                headers.set("Accept-Ranges", "bytes")
                headers.set("Content-Length", size.toString())
                headers.set("Cache-Control", "no-store")
                if (tag != null) headers.set("ETag", tag)
                if (range != null) headers.set("Content-Range", "bytes ${region.first}-${region.last}/$length")
                val head = exchange.requestMethod == "HEAD"
                exchange.sendResponseHeaders(if (range != null) 206 else 200, if (head) -1 else size)
                if (head) return
                if (!rangesRejected && region.first >= available && seeks.tryAcquire()) {
                    try { if (seek(exchange, region)) return } finally { seeks.release() }
                }
                RandomAccessFile(local, "r").use { source ->
                    var position = region.first
                    source.seek(position)
                    val bytes = ByteArray(65536)
                    while (position <= region.last) {
                        awaitData(position)
                        checkAccess()
                        val n = minOf(bytes.size.toLong(), available - position, region.last - position + 1).toInt()
                        check(n > 0)
                        source.readFully(bytes, 0, n)
                        send(exchange, bytes, position, n)
                        position += n
                    }
                }
            } finally {
                if (!limited) unrestricted.decrementAndGet()
                release()
            }
        }
    }
}

private data class Region(val start: Long, val end: Long, val total: Long)
private fun Response.region(max: Long): Region {
    val length = requireNotNull(body).contentLength()
    if (code == 200) {
        require(header("Content-Range") == null && length in 1..max)
        return Region(0, length, length)
    }
    require(code == 206)
    val match = requireNotNull(CONTENT_RANGE_PATTERN.matchEntire(header("Content-Range").orEmpty()))
    val (start, last, total) = match.destructured.toList().map { it.toLong() }
    require(total in 1..max && start in 0..last && last < total && (length < 0 || length == last - start + 1))
    return Region(start, last + 1, total)
}

// PlaybackResolutionScheduler.playbackResourceExpiryMs (Coda Android). Apply the earliest bound.
private fun resourceExpiry(url: String): Long? = java.net.URI(url).rawQuery?.split('&')?.mapNotNull { field ->
    if (field.substringBefore('=').lowercase() !in setOf("exp", "expires", "expire", "expire_at", "expiration")) null
    else java.net.URLDecoder.decode(field.substringAfter('=', ""), Charsets.UTF_8).toLongOrNull()?.let {
        when { it <= 0 -> 0L; it < 10_000_000_000L -> it * 1000; else -> it }
    }
}?.minOrNull()

internal fun byteRange(range: String?, length: Long): LongRange? {
    if (length <= 0) return null
    if (range == null) return 0L until length
    val parts = RANGE_PATTERN.matchEntire(range)?.groupValues ?: return null
    val end = parts[2].toLongOrNull() ?: if (parts[2].isEmpty()) length - 1 else return null
    if (parts[1].isEmpty()) {
        if (parts[2].isEmpty() || end == 0L) return null
        return (length - end).coerceAtLeast(0L) until length
    }
    val start = parts[1].toLongOrNull() ?: return null
    if (start >= length || end < start) return null
    return start..minOf(length - 1, end)
}

// Port of Coda Android QishuiAudio.layout and QishuiStreamDataSource.
// Only a proven fast-start sample table can enter the incremental path.
private object QishuiMap {
    fun prefix(input: InputStream, total: Long, checkAccess: () -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        fun take(count: Int): ByteArray {
            val result = input.readNBytes(count)
            checkAccess()
            bytes.write(result)
            return result
        }
        repeat(128) {
            if (bytes.size() + 16 > MAX_HEADER_BYTES || bytes.size() + 8 > total) return bytes.toByteArray()
            val box = take(8)
            if (box.size < 8) return bytes.toByteArray()
            var size = read(box, 0)
            val header = if (size == 1L) 16 else 8
            if (size == 1L) {
                val wide = take(8)
                if (wide.size != 8) return bytes.toByteArray()
                size = read(wide, 0, 8)
            }
            if (String(box, 4, 4, Charsets.US_ASCII) == "mdat" || size < header ||
                size - header > minOf(total, MAX_HEADER_BYTES.toLong()) - bytes.size()) return bytes.toByteArray()
            val body = size.toInt() - header
            if (take(body).size != body) return bytes.toByteArray()
        }
        return bytes.toByteArray()
    }
    fun headerLength(bytes: ByteArray): Int? {
        var cursor = 0
        while (cursor + 8 <= bytes.size) {
            var size = read(bytes, cursor)
            val header = if (size == 1L) 16 else 8
            if (size == 1L) {
                if (cursor + 16 > bytes.size) return null
                size = read(bytes, cursor + 8, 8)
            }
            if (size < header || size > bytes.size - cursor) return null
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            val end = cursor + size.toInt()
            if (type == "moov") return if (end <= bytes.size) end else null
            if (type == "mdat") return null
            cursor = end
        }
        return null
    }

    internal class QishuiLayout(
        private val header: ByteArray,
        val totalBytes: Long,
        val mediaStart: Long,
        val mediaEnd: Long,
        private val typePatchAt: Long,
        private val originalType: ByteArray,
        private val offsets: IntArray,
        private val sencStart: Int,
        private val sencEntries: IntArray,
        private val ivLength: Int,
        private val subsamples: Boolean,
    ) {
        val sampleCount: Int get() = offsets.size - 1

        fun sampleSize(index: Int): Int = offsets[index + 1] - offsets[index]

        fun sampleStart(index: Int): Long = mediaStart + offsets[index]

        /** The sample that owns [position], which the caller has already placed inside the payload. */
        fun sampleIndexAt(position: Long): Int {
            val found = java.util.Arrays.binarySearch(offsets, (position - mediaStart).toInt())
            if (found >= 0) return found.coerceAtMost(sampleCount - 1)
            return (-found - 2).coerceIn(0, sampleCount - 1)
        }

        private fun copySampleIv(index: Int, dst: ByteArray) {
            val at = entryOffset(index)
            header.copyInto(dst, 0, at, at + ivLength)
            if (ivLength < 16) dst.fill(0, ivLength, 16)
        }

        fun sampleIv(index: Int): ByteArray = ByteArray(16).also { copySampleIv(index, it) }

        /** Clear/protected byte runs of one sample, or an empty array when it carries no subsamples. */
        fun sampleSubsamples(index: Int): IntArray {
            if (!subsamples) return EMPTY_SUBSAMPLES
            val at = entryOffset(index) + ivLength
            val parts = readU16(at)
            val entries = IntArray(parts * 2)
            var info = at + 2
            for (part in 0 until parts) {
                entries[part * 2] = readU16(info)
                entries[part * 2 + 1] = readU32(info + 2)
                info += 6
            }
            return entries
        }

        /** AES-CTR restarts at each sample. Clear runs never advance the counter.
         * A reader may start inside a protected run, a clear run, or even the four-byte type patch. */
        fun decrypt(bytes: ByteArray, offset: Long, count: Int, key: SecretKeySpec) {
            for (i in originalType.indices) {
                val at = typePatchAt + i - offset
                if (at in 0L until count.toLong()) bytes[at.toInt()] = originalType[i]
            }
            val end = minOf(offset + count, mediaEnd)
            if (maxOf(offset, mediaStart) >= end) return
            val cipher = AES_CTR_CIPHER.get()
            val iv = ByteArray(16)
            var sample = sampleIndexAt(maxOf(offset, mediaStart))
            while (sample < sampleCount && sampleStart(sample) < end) {
                var position = sampleStart(sample)
                var encrypted = 0
                fun transform(size: Int) {
                    val from = maxOf(position, offset)
                    val to = minOf(position + size, end)
                    if (to > from) {
                        val skipped = encrypted + (from - position).toInt()
                        copySampleIv(sample, iv)
                        var carry = skipped ushr 4
                        for (index in iv.indices.reversed()) {
                            if (carry == 0) break
                            carry += iv[index].toInt() and 255
                            iv[index] = carry.toByte()
                            carry = carry ushr 8
                        }
                        cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(iv))
                        val pad = skipped % 16
                        if (pad != 0) cipher.update(ZERO_SKIP, 0, pad)
                        val at = (from - offset).toInt()
                        val n = (to - from).toInt()
                        check(cipher.doFinal(bytes, at, n, bytes, at) == n)
                    }
                    position += size
                    encrypted += size
                }
                if (!subsamples) transform(sampleSize(sample)) else {
                    val runs = sampleSubsamples(sample)
                    for (i in runs.indices step 2) {
                        position += runs[i]
                        transform(runs[i + 1])
                    }
                }
                sample++
            }
        }

        private companion object {
            val AES_CTR_CIPHER: ThreadLocal<Cipher> = ThreadLocal.withInitial { Cipher.getInstance("AES/CTR/NoPadding") }
            val ZERO_SKIP = ByteArray(15)
            val EMPTY_SUBSAMPLES = IntArray(0)
        }

        private fun entryOffset(index: Int) = if (subsamples) sencEntries[index] else sencStart + index * ivLength

        private fun readU16(at: Int): Int = ((header[at].toInt() and 255) shl 8) or (header[at + 1].toInt() and 255)

        private fun readU32(at: Int): Int = ((header[at].toInt() and 255) shl 24) or
            ((header[at + 1].toInt() and 255) shl 16) or ((header[at + 2].toInt() and 255) shl 8) or
            (header[at + 3].toInt() and 255)
    }

    /**
     * Maps one authorized Qishui MP4 so its samples can be decrypted piecewise instead of only
     * after a whole-file download. Returns null whenever the header does not prove a complete,
     * fast-start layout, which keeps the whole-file download as the fallback.
     */
    fun layout(header: ByteArray, totalBytes: Long?): QishuiLayout? = runCatching {
        val total = totalBytes?.takeIf { it in 1..MAX_STREAM_BYTES } ?: return null
        val movieEnd = headerLength(header) ?: return null
        val movie = boxes(header, 0, movieEnd).findType("moov") ?: return null
        val media = mediaBoxAt(header, movieEnd, total) ?: return null
        val mediaStart = media.first
        val mediaLength = media.second - mediaStart
        if (mediaLength <= 0 || mediaLength > Int.MAX_VALUE) return null

        val movieChildren = boxes(header, movie.payload, movie.end)
        val table = listOf("trak", "mdia", "minf", "stbl").fold(movie) { box, type ->
            boxes(header, box.payload, box.end).require(type)
        }
        val children = boxes(header, table.payload, table.end)
        val sizes = children.require("stsz")
        val description = children.require("stsd")
        val encryption = (children + movieChildren).require("senc")
        if (sizes.payloadLength < 12 || description.payloadLength < 8 || encryption.payloadLength < 8) return null

        val fixedSize = read(header, sizes.payload + 4)
        val sampleCount = read(header, sizes.payload + 8)
        val flags = read(header, encryption.payload) and 0xff_ffff
        if (flags and 2L.inv() != 0L || sampleCount !in 1..MAX_STREAM_SAMPLES.toLong() ||
            sampleCount != read(header, encryption.payload + 4) ||
            fixedSize == 0L && sampleCount > (sizes.payloadLength - 12) / 4) return null
        val count = sampleCount.toInt()

        val entry = boxes(header, description.payload + 8, description.end).require("enca")
        if (entry.payloadLength < 28) return null
        val entryChildren = boxes(header, entry.payload + 28, entry.end)
        val protection = (entryChildren + children).findType("sinf")
        val protectionChildren = protection?.let { boxes(header, it.payload, it.end) }.orEmpty()
        val format = (protectionChildren + entryChildren).firstOrNull { it.type == "frma" && it.payloadLength >= 4 }
        val original = format?.let { header.copyOfRange(it.payload, it.payload + 4) } ?: "mp4a".toByteArray()
        val scheme = protectionChildren.findType("schi")
        val encryptionBox = scheme?.let { boxes(header, it.payload, it.end).findType("tenc") }
        val ivLength = encryptionBox?.takeIf { it.payloadLength >= 8 }?.let { header[it.payload + 7].unsigned() } ?: 8
        if (ivLength !in listOf(8, 16) || count > (encryption.end - encryption.payload - 8) / ivLength) return null

        val offsets = IntArray(count + 1)
        var cursor = 0L
        for (sample in 0 until count) {
            val size = if (fixedSize > 0) fixedSize else read(header, sizes.payload + 12 + sample * 4)
            if (size !in 1..(mediaLength - cursor)) return null
            offsets[sample] = cursor.toInt()
            cursor += size
        }
        if (cursor != mediaLength) return null
        offsets[count] = cursor.toInt()

        val subsamples = flags and 2L != 0L
        val sencStart = encryption.payload + 8
        val sencEntries = if (subsamples) IntArray(count) else IntArray(0)
        var info = sencStart
        for (sample in 0 until count) {
            if (ivLength > encryption.end - info) return null
            if (subsamples) sencEntries[sample] = info
            info += ivLength
            if (!subsamples) continue
            if (encryption.end - info < 2) return null
            val parts = read(header, info, 2).toInt()
            info += 2
            if (parts > (encryption.end - info) / 6) return null
            var remaining = offsets[sample + 1] - offsets[sample]
            repeat(parts) {
                val clear = read(header, info, 2).toInt()
                val protectedLength = read(header, info + 2).toInt()
                info += 6
                if (protectedLength < 0 || clear > remaining || protectedLength > remaining - clear) return null
                remaining -= clear + protectedLength
            }
        }
        if (info != encryption.end) return null

        QishuiLayout(
            header = header, totalBytes = total, mediaStart = mediaStart, mediaEnd = media.second,
            typePatchAt = (entry.start + 4).toLong(), originalType = original, offsets = offsets,
            sencStart = sencStart, sencEntries = sencEntries, ivLength = ivLength, subsamples = subsamples,
        )
    }.getOrNull()

    /** Reads the `mdat` box header that follows `moov`; only an immediately adjacent `mdat` is mapped. */
    private fun mediaBoxAt(header: ByteArray, at: Int, total: Long): Pair<Long, Long>? {
        if (at < 0 || at + 8 > header.size) return null
        var size = read(header, at)
        val head = if (size == 1L) 16 else 8
        if (size == 1L) {
            if (at + 16 > header.size) return null
            size = read(header, at + 8, 8)
        } else if (size == 0L) {
            size = total - at
        }
        if (String(header, at + 4, 4, Charsets.US_ASCII) != "mdat") return null
        if (size < head || size > total - at) return null
        return (at + head).toLong() to (at + size)
    }

    private data class Box(val type: String, val start: Int, val payload: Int, val end: Int) {
        val payloadLength get() = end - payload
    }

    private fun boxes(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = mutableListOf<Box>()
        var cursor = start
        while (cursor < end) {
            val remaining = end - cursor
            if (remaining < 8 || boxes.size >= 8192) throw InvalidAudio()
            var size = read(bytes, cursor)
            val header = if (size == 1L) 16 else 8
            if (remaining < header) throw InvalidAudio()
            if (size == 1L) size = read(bytes, cursor + 8, 8) else if (size == 0L) size = remaining.toLong()
            if (size < header || size > remaining) throw InvalidAudio()
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            val next = cursor + size.toInt()
            boxes.add(Box(type, cursor, cursor + header, next))
            cursor = next
        }
        return boxes
    }

    private fun List<Box>.findType(type: String) = firstOrNull { it.type == type }
    private fun List<Box>.require(type: String) = findType(type) ?: throw InvalidAudio()

    private fun read(bytes: ByteArray, start: Int, length: Int = 4): Long {
        var result = 0L
        for (index in start until start + length) result = (result shl 8) or bytes[index].unsigned().toLong()
        return result
    }

    private fun Byte.unsigned() = toInt() and 255

    /** Streaming reads never cover more than the whole-file path accepts as an authorized audio. */
    private const val MAX_STREAM_BYTES = 160L * 1024 * 1024

    /** Bounds the per-sample offset table a streaming session keeps in memory. */
    private const val MAX_STREAM_SAMPLES = 1_048_576

    private const val MAX_HEADER_BYTES = 4 * 1024 * 1024

    private class InvalidAudio : IOException("无法解码汽水音乐授权音频")
}

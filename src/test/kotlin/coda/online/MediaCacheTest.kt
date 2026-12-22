// SPDX-License-Identifier: AGPL-3.0-or-later
// Synthetic TEA and MP4 fixtures adapted from Coda Android QmcCipherTest + QishuiStreamDecryptionTest.
package coda.online

import coda.playback.decryptQishui
import coda.playback.Decoder
import coda.core.Download
import coda.core.DownloadStatus
import coda.core.Resolver
import coda.core.Stream
import coda.core.Selection
import coda.core.Song
import coda.library.Task
import coda.library.part
import coda.library.tag
import coda.library.transfer
import kotlinx.coroutines.runBlocking
import com.sun.net.httpserver.HttpServer
import okhttp3.*
import java.io.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.*
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.*

class MediaCacheTest {
    private val ekey = "AQIDBAUGBwg0ENpQsPOCXXtClrT99x6WsvXiRhZl3sXPyX2/pfo0jeffUQfYgB2f" +
        "zN34TDAARDSSy5I8jRoCQC5XwR2eNSd0CzmaNy35lECZYGHtHX6dxvQ8bw1Rabf9" +
        "ikXtRmXN4ReQuAmvqHzv+LMPs1fL9zfM+YKB7L/pMzd8LLdtteoKAuZp+G/5Fzfq"
    private val plain = ByteArray(256 * 1024) { (it * 31).toByte() }.apply { "fLaC".toByteArray().copyInto(this) }
    private val encrypted get() = plain.copyOf().also { QmcCipher.fromEkey(ekey).apply(it, 0) }
    private class Origin(
        val bytes: ByteArray, val ignore: Boolean = false, val hold: Boolean = false, val rejectTail: Boolean = false,
        val rangeError: Int? = null, val fullError: Int? = null, val truncate: Boolean = false,
        val managed: coda.library.ManagedFolder? = null,
    ) : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 4)
        private val workers = Executors.newFixedThreadPool(4)
        val requests = CopyOnWriteArrayList<String>()
        val resume = CountDownLatch(1)
        val url = "http://media.invalid:${server.address.port}/track?signature=private"
        val dir = managed?.path?.toFile() ?: kotlin.io.path.createTempDirectory().toFile()
        @Volatile var time = 1_700_000_000_000L
        @Volatile var allowed = true
        private val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                require(hostname == "media.invalid")
                return listOf(InetAddress.getByName("127.0.0.1"))
            }
        }
        @Volatile var limit = 128
        val cache = MediaCache(dir, dns, { time }, managed, { limit })
        private val player = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .callTimeout(6, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()

        init {
            server.executor = workers
            server.createContext("/track") { exchange ->
                exchange.use {
                    check(it.requestHeaders.getFirst("Authorization") == null && it.requestHeaders.getFirst("Cookie") == null)
                    check(it.requestHeaders.getFirst("X-Coda-Unmetered") == null)
                    check(it.requestHeaders.getFirst("User-Agent") == coda.core.Product.mediaUserAgent)
                    val range = it.requestHeaders.getFirst("Range")
                    requests.add(range ?: "full")
                    val error = if (range == null) fullError else rangeError
                    if (error != null) {
                        it.sendResponseHeaders(error, -1)
                        if (range != null) resume.countDown()
                        return@use
                    }
                    if (range == "bytes=-16384" && rejectTail) {
                        it.sendResponseHeaders(416, -1)
                        return@use
                    }
                    val partial = range != null && !ignore
                    val region = if (partial) requireNotNull(byteRange(range, bytes.size.toLong())) else bytes.indices.let { r -> 0L..r.last.toLong() }
                    val start = if (partial && range != "bytes=-16384") (region.first - 5).coerceAtLeast(0) else region.first
                    val count = (region.last - start + 1).toInt()
                    it.responseHeaders.add("ETag", "\"opaque-origin\"")
                    if (partial) it.responseHeaders.add("Content-Range", "bytes $start-${region.last}/${bytes.size}")
                    it.sendResponseHeaders(if (partial) 206 else 200, count.toLong() + if (truncate) 1 else 0)
                    if (hold && range == null) {
                        it.responseBody.write(bytes, 0, 32768)
                        it.responseBody.flush()
                        resume.await(12, TimeUnit.SECONDS)
                        it.responseBody.write(bytes, 32768, count - 32768)
                    } else it.responseBody.write(bytes, start.toInt(), count)
                }
            }
            server.start()
        }
        fun lease(scheme: String? = null, material: String = "", whole: Boolean = false, expires: Long? = null, address: String = url) =
            cache.lease(setOf("catalog", "provider"), address, scheme, material, whole, expires) {
                check(allowed && it == address)
            }
        fun head(handle: String): String {
            val request = Request.Builder().url(handle).head().build()
            return player.newCall(request).execute().use {
                assertEquals(200, it.code)
                assertEquals(bytes.size.toString(), it.header("Content-Length"))
                requireNotNull(it.header("ETag"))
            }
        }
        fun read(handle: String, range: String? = null, code: Int = if (range == null) 200 else 206, tag: String? = null): ByteArray {
            val request = Request.Builder().url(handle).apply {
                if (range != null) header("Range", range)
                if (tag != null) header("If-Range", tag)
            }.build()
            return player.newCall(request).execute().use {
                assertEquals(code, it.code)
                if (code == 206) assertNotNull(it.header("Content-Range"))
                it.body.bytes()
            }
        }
        fun guardedRead(handle: String) {
            val call = player.newCall(Request.Builder().url(handle).header("X-Coda-Unmetered","1").build())
            call.execute().use {
                assertEquals(412,it.code)
                assertEquals("1",it.header("X-Coda-Deferred"))
            }
        }
        // The HTTP client can consume the last byte before the server releases
        // the reader. Do not advance the test clock until the lease is idle.
        fun awaitIdle(count: Int = 1) = runBlocking {
            kotlinx.coroutines.withTimeout(5000) {
                while (cache.bufferedBytes(idleOnly = true) != count * bytes.size.toLong()) kotlinx.coroutines.delay(1)
            }
        }

        override fun close() {
            resume.countDown()
            cache.close()
            server.stop(0)
            workers.shutdownNow()
            player.connectionPool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test fun pinsPreventIdleEvictionAndClearingButNeverOverrideRevocation() {
        Origin(plain).use { server ->
            val active = server.lease()
            val pin = server.cache.hold(active)
            assertContentEquals(plain, server.read(active))
            server.time += 900001
            server.cache.clearUnused()
            assertTrue(server.cache.valid(active))
            assertContentEquals(plain, server.read(active))
            pin.close()
            pin.close()
            server.awaitIdle()
            server.cache.clearUnused()
            assertFalse(server.cache.valid(active))
            val other = server.lease()
            server.cache.hold(other).use {
                server.cache.revoke("provider")
                assertFalse(server.cache.valid(other))
            }
        }
    }

    @Test fun customCacheStopsServingAndCleaningAfterAMediaDriveIsReplaced() {
        val root = kotlin.io.path.createTempDirectory("coda-music-")
        try {
            val store = coda.library.ManagedFolder(coda.library.StorageArea.Media,root,coda.library.uuid())
            store.create()
            Origin(plain,managed = store).use { server ->
                val active = server.lease()
                assertContentEquals(plain,server.read(active))
                server.awaitIdle()
                val name = server.dir.listFiles()!!.single { it.name.endsWith(".spool") }.name
                java.nio.file.Files.move(store.path,root.resolve("detached"))
                java.nio.file.Files.createDirectory(store.path)
                val other = server.dir.resolve(name).apply { writeText("keep") }
                server.read(active,code = 502)
                assertFalse(server.cache.valid(active))
                assertEquals("keep",other.readText())
                assertFailsWith<IllegalStateException> { server.lease() }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun startupRemovesOnlyHostSpoolsAndNeverTraversesADirectoryLink() {
        val root = kotlin.io.path.createTempDirectory("coda-old-streams").toFile()
        try {
            val dir = root.resolve("streams").apply { mkdirs() }
            val stem = java.util.UUID.randomUUID().toString()
            val old = dir.resolve("$stem.spool").apply { writeText("old") }
            val other = dir.resolve("$stem-clear.spool").apply { writeText("old") }
            val user = dir.resolve("example.spool").apply { writeText("keep") }
            MediaCache(dir).use {
                assertFalse(old.exists())
                assertFalse(other.exists())
                assertEquals("keep",user.readText())
            }
            if (!System.getProperty("os.name").startsWith("Windows")) {
                old.writeText("keep")
                val link = java.nio.file.Files.createSymbolicLink(root.resolve("linked").toPath(),dir.toPath())
                MediaCache(link.toFile()).use { cache ->
                    assertEquals("keep",old.readText())
                    assertFailsWith<IllegalStateException> {
                        cache.lease(setOf("source"),"http://media.invalid/test",null,"",false) {}
                    }
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun disabledCacheCannotReuseAnIdleGrantBeforeThePeriodicSweep() {
        Origin(plain).use { server ->
            val handle = server.lease()
            server.limit = 0
            server.time += 29_999
            assertTrue(server.cache.valid(handle))
            server.time++
            assertFalse(server.cache.valid(handle))
        }
    }

    @Test fun turningCacheOffRetainsOnlyShortLivedWorkingFiles() {
        Origin(plain).use { server ->
            val handle = server.lease()
            server.cache.hold(handle).use {
                assertContentEquals(plain, server.read(handle))
                assertTrue(server.cache.complete(handle))
                server.limit = 0
                server.cache.trim()
                assertTrue(server.cache.valid(handle))
                assertFalse(server.cache.complete(handle))
                server.time += 91_000
                server.cache.trim()
                assertTrue(server.cache.valid(handle))
            }
            // Leave a short gap for probe -> play and the decoder's range requests.
            server.awaitIdle()
            assertTrue(server.cache.valid(handle))
            server.time += 31_000
            server.cache.trim()
            assertFalse(server.cache.valid(handle))
            assertTrue(server.dir.listFiles().orEmpty().none { it.name.endsWith(".spool") })
        }
    }

    @Test fun reducingCacheSizeEvictsLeastRecentlyReadIdleAudio() {
        Origin(ByteArray(700_000)).use { server ->
            val a = server.lease()
            val b = server.lease()
            server.read(a)
            server.awaitIdle()
            server.time += 1000
            server.read(b)
            server.awaitIdle(2)
            server.time += 1000
            server.limit = 1
            server.cache.trim()
            assertFalse(server.cache.valid(a))
            assertTrue(server.cache.valid(b))
        }
    }

    @Test fun localPlaybackAndRejectedLeasesNeverOpenTheProxy() {
        Origin(plain).use { origin ->
            val cache = origin.cache
            assertFalse(cache.valid("local.wav"))
            assertFalse(cache.complete("local.wav"))
            origin.allowed = false
            assertFailsWith<IllegalStateException> { origin.lease() }
            origin.allowed = true
            assertFailsWith<IllegalArgumentException> { origin.lease(expires = origin.time) }
            cache.clearUnused()
            assertNull(cache.proxyBase)
            cache.close()
            assertFailsWith<IllegalStateException> { origin.lease() }
            assertNull(cache.proxyBase)
            assertTrue(origin.requests.isEmpty())
        }
    }

    @Test fun idleProxyCanStopAndReopenWithoutInvalidatingAnActiveLease() {
        Origin(plain).use { origin ->
            val handle = origin.lease()
            val cache = origin.cache
            val base = assertNotNull(cache.proxyBase)
            cache.hold(handle).use {
                origin.time += 16 * 60_000L
                cache.trim()
                assertEquals(base,cache.proxyBase)
                assertTrue(cache.valid(handle))
            }
            origin.time += 16 * 60_000L
            cache.trim()
            assertFalse(cache.valid(handle))
            cache.trim()
            assertNull(cache.proxyBase)
            val next = origin.lease()
            assertNotNull(cache.proxyBase)
            assertFalse(cache.valid(handle))
            assertContentEquals(plain, origin.read(next))
        }
    }

    @Test fun concurrentFirstLeasesShareOneLoopbackListenerAndRetireTogether() {
        Origin(plain).use { origin ->
            val handles = Executors.newFixedThreadPool(4).use { pool ->
                List(8) { pool.submit<String> { origin.lease() } }.map { it.get(5, TimeUnit.SECONDS) }
            }
            val base = assertNotNull(origin.cache.proxyBase)
            assertTrue(base.startsWith("http://127.0.0.1:"))
            assertEquals(8, handles.distinct().size)
            assertTrue(handles.all { it.startsWith(base) && origin.cache.valid(it) })
            assertTrue(origin.requests.isEmpty())
            assertContentEquals(plain, origin.read(handles.first()))
            origin.cache.close()
            assertNull(origin.cache.proxyBase)
            assertTrue(handles.none(origin.cache::valid))
        }
    }

    @Test fun meteredWhileWaitingForWholeFileStopsProducerBeforeFirstByte() {
        Origin(plain,hold = true).use { origin ->
            val handle = origin.lease(whole = true)
            origin.cache.networkCost = { origin.requests.isNotEmpty() }
            origin.guardedRead(handle)
            assertEquals(listOf("full"),origin.requests.toList())
            assertFalse(origin.cache.valid(handle))
        }
    }

    private fun wave(): ByteArray {
        val size = 48000 * 4
        return ByteBuffer.allocate(size + 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(size + 36); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(2); putInt(48000); putInt(size)
            putShort(4); putShort(16); put("data".toByteArray()); putInt(size)
            repeat(48000) { putShort(8192); putShort(-8192) }
        }.array()
    }

    @Test fun decoderConsumesAuthorizedOpaqueHandle() = runBlocking {
        val bin = System.getProperty("coda.mediaTestBin")?.let(::File)
            ?: System.getenv("CODA_TEST_WINDOWS_HOME")?.let { File(it, "bin") }
            ?: File("/usr/bin").also {
                org.junit.Assume.assumeTrue(it.resolve(if (coda.playback.windows) "ffmpeg.exe" else "ffmpeg").canExecute())
            }
        val cipher = QmcCipher.fromEkey(ekey)
        Origin(wave().also { cipher.apply(it, 0) }).use { server ->
            val handle = Stream(server.lease("qmc", ekey), exportable = false)
            for (start in listOf(0L, 500L)) {
                val pcm = Decoder(bin).decode(handle, start) { it.readBytes() }
                assertEquals((1000 - start).toInt() * 48 * 8, pcm.size)
                val first = ByteBuffer.wrap(pcm).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                assertEquals(0.25f, first.float)
                assertEquals(-0.25f, first.float)
            }
            assertEquals(1, server.requests.count { it == "full" })
        }
    }

    @Test fun downloaderResumesClearDeviceFileWithRevalidatedLease() = runBlocking {
        val raw = wave()
        Origin(raw).use { server ->
            val task = Task(Download("job", Song("provider", "id", "title"), DownloadStatus.RUNNING),
                Selection(), server.dir.path)
            val previous = server.lease()
            val validator = server.head(previous)
            task.part().toFile().writeBytes(raw.copyOf(20000))
            task.tag().toFile().writeText("device:$validator")
            server.cache.clearUnused()
            val next = server.lease()
            val result = task.transfer(Resolver { _, _, _ -> Stream(next, exportable = false) }) { _, _ -> }
            assertFalse(result.exportable)
            assertContentEquals(raw, task.part().toFile().readBytes())
            assertEquals("device:$validator", task.tag().toFile().readText())
        }
    }

    @Test fun upstreamKeyAndWrappingReference() {
        val cipher = QmcCipher.fromEkey(ekey)
        assertEquals("bf86c0c7ff49c10cbf10", java.util.HexFormat.of().formatHex(ByteArray(10).also { cipher.apply(it, 0) }))
        assertEquals("c7c08686c0c7ff49c10c", java.util.HexFormat.of().formatHex(ByteArray(10).also { cipher.apply(it, 32765) }))
        val long = QmcCipher(ByteArray(512) { (it * 17 + 7).toByte() })
        val all = plain.clone().also { long.apply(it, 0) }
        for (start in listOf(1, 127, 128, 5119, 5120, 5121, 32767)) {
            val tail = all.copyOfRange(start, start + 8192)
            long.apply(tail, start.toLong())
            assertContentEquals(plain.copyOfRange(start, start + 8192), tail)
        }
    }

    @Test fun rangeRejectionDuringFastForwardUsesTheExistingAuthorizedTransfer() {
        for (status in listOf(400, 405, 416)) Origin(plain, hold = true, rangeError = status).use { server ->
            val handle = server.lease()
            assertContentEquals(plain.copyOfRange(0, 128), server.read(handle, "bytes=0-127"))
            assertContentEquals(plain.copyOfRange(140000, 142000), server.read(handle, "bytes=140000-141999"))
            assertEquals(listOf("full", "bytes=140000-141999"), server.requests.toList())
            assertContentEquals(plain, server.read(handle))
        }
    }

    @Test fun upstreamBusyStatusSurvivesLeaseRemovalWithoutAnOriginResponseBody() {
        for ((status, reason) in listOf(429 to "rate-limited", 503 to "service-unavailable")) {
            Origin(plain, fullError = status).use { server ->
                val handle = server.lease()
                server.cache.hold(handle).use { lease ->
                    server.read(handle, code = status)
                    assertFalse(server.cache.valid(handle))
                    assertEquals(reason, lease.problem?.code)
                }
            }
        }
    }

    @Test fun aShortUpstreamBodyKeepsItsTransferFailureAfterExpiry() {
        Origin(plain, truncate = true).use { server ->
            val handle = server.lease(whole = true)
            server.cache.hold(handle).use { lease ->
                server.read(handle, code = 502)
                assertEquals("incomplete", lease.problem?.code)
                assertFalse(server.cache.valid(handle))
            }
        }
    }

    @Test fun keyedQmcPlaysAndSeeksBeforeProducerCompletes() {
        for (ignored in listOf(false, true)) Origin(encrypted, ignore = ignored, hold = true).use { server ->
            val handle = server.lease("qmc", ekey)
            assertTrue(handle.startsWith("http://127.0.0.1:") && !handle.contains('?') && !handle.contains(ekey))
            assertContentEquals(plain.copyOfRange(0, 256), server.read(handle, "bytes=0-255"))
            assertContentEquals(plain.copyOfRange(120001, 125124), server.read(handle, "bytes=120001-125123"))
            assertTrue("bytes=120001-125123" in server.requests)
            server.resume.countDown()
            assertContentEquals(plain, server.read(handle))
            assertContentEquals(plain.takeLast(17).toByteArray(), server.read(handle, "bytes=-17"))
            assertEquals(2, server.requests.size)
        }
    }

    @Test fun trailerNeverBecomesPlaybackData() {
        val data = "$ekey,12345,2".toByteArray()
        val tagged = encrypted + ByteBuffer.allocate(data.size + 8).put(data).putInt(data.size).put("QTag".toByteArray()).array()
        for (ignored in listOf(false, true)) Origin(tagged, ignore = ignored).use { server ->
            val handle = server.lease("qmc")
            assertContentEquals(plain, server.read(handle))
            assertContentEquals(plain.takeLast(8).toByteArray(), server.read(handle, "bytes=-8"))
            assertEquals("bytes=-16384", server.requests.first())
            assertEquals(if (ignored) 1 else 2, server.requests.size)
        }
        Origin(tagged, rejectTail = true).use { server ->
            assertContentEquals(plain, server.read(server.lease("qmc")))
            assertEquals(listOf("bytes=-16384", "full"), server.requests.toList())
        }
        Origin(tagged).use { server ->
            assertContentEquals(plain, server.read(server.lease("qmc", whole = true)))
            assertEquals(listOf("full"), server.requests.toList())
        }
    }

    @Test fun sharedLeaseRangeAndAuthorization() = Origin(plain).use { server ->
        val handle = server.lease()
        assertContentEquals(plain, server.read(handle))
        assertContentEquals(plain.copyOfRange(5, 12), server.read(handle, "bytes=5-11"))
        assertContentEquals(plain, server.read(handle, "bytes=3-8", 200, "\"unrelated\""))
        server.read(handle, "bytes=1-3,6-10", 416)
        server.read(handle, "bytes=${plain.size}-", 416)
        assertEquals(1, server.requests.size)
        assertFalse(server.cache.valid("https://other.invalid/" + handle.substringAfterLast('/')))
        server.cache.revoke("catalog")
        server.read(handle, code = 404)
        val next = server.lease()
        assertNotEquals(handle, next)
        assertContentEquals(plain, server.read(next))
        server.allowed = false
        server.read(next, code = 404)
        assertFalse(server.cache.valid(next))
    }

    @Test fun renewedLeaseResumesWithScopedValidatorOnly() = Origin(plain).use { server ->
        val handle = server.lease()
        val tag = server.head(handle)
        assertFalse(tag.contains("opaque-origin") || tag.contains(handle.substringAfterLast('/')))
        server.cache.clearUnused()
        val renewed = server.lease()
        assertEquals(tag, server.head(renewed))
        assertContentEquals(plain.copyOfRange(52123, plain.size), server.read(renewed, "bytes=52123-", tag = tag))
    }

    @Test fun revokedProducerAndInvalidQmcHeaderFailClosed() {
        Origin(plain, hold = true).use { server ->
            val handle = server.lease()
            assertEquals(32, server.read(handle, "bytes=0-31").size)
            server.cache.revoke("provider")
            server.read(handle, code = 404)
            assertFalse(server.cache.valid(handle))
        }
        Origin(plain).use { server ->
            val handle = server.lease("qmc", ekey)
            server.read(handle, code = 502)
            assertFalse(server.cache.valid(handle))
        }
    }

    @Test fun expiryAndMalformedDescriptors() = Origin(plain).use { server ->
        val expiring = server.lease(expires = server.time + 1000)
        val query = server.lease(address = server.url + "&expires=1700000002")
        val idle = server.lease()
        server.time += 1001
        assertFalse(server.cache.valid(expiring))
        assertTrue(server.cache.valid(query))
        server.time += 1000
        server.read(query, code = 404)
        server.time += 900000
        assertFalse(server.cache.valid(idle))
        assertFails { server.lease("unknown") }
        assertFails { server.lease("qmc", "bad") }
        assertFails { server.lease("qishui") }
        assertFails { server.lease(expires = server.time - 1) }
        assertTrue(server.requests.isEmpty())
    }

    @Test fun fastStartAndNonStreamingLayoutsMatchWholeFileDecoder() {
        for (iv in listOf(8, 16)) for (parts in listOf(false, true)) for (fallback in listOf(false, true)) {
            val fixture = encryptedMp4(plainSamples(145), iv, parts, mediaBeforeMovie = fallback)
            Origin(fixture.file, ignore = parts, hold = !fallback).use { server ->
                val source = server.dir.resolve("input.mp4").apply { writeBytes(fixture.file) }
                val result = server.dir.resolve("reference.mp4")
                decryptQishui(source, result, auth())
                val expected = result.readBytes()
                val handle = server.lease("qishui", auth())
                if (!fallback) {
                    val patch = fixture.entryTypeAt
                    assertContentEquals(expected.copyOfRange(patch + 1, patch + 3), server.read(handle, "bytes=${patch + 1}-${patch + 2}"))
                    assertContentEquals(expected.copyOfRange(110003, 116608), server.read(handle, "bytes=110003-116607"))
                    assertTrue("bytes=110003-116607" in server.requests)
                    server.resume.countDown()
                }
                assertContentEquals(expected, server.read(handle))
                assertEquals(1, server.requests.count { it == "full" })
            }
        }
    }
    private val key = ByteArray(16) { (it * 17 + 3).toByte() }
    private class Fixture(val file: ByteArray, val header: ByteArray, val sampleCount: Int, val entryTypeAt: Int)
    private fun auth(): String {
        val text = "0" + key.joinToString("") { "%02x".format(it) }
        val data = ByteArray(text.length + 1)
        text.forEachIndexed { i, c ->
            val prior = when (i) { 0 -> 0xfa; 1 -> 0x55; else -> data[i - 1].toInt() }
            data[i+1] = ((c.code + 21 + i.countOneBits()) xor prior).toByte()
        }
        data[0] = (48 xor data[1].toInt() xor data[2].toInt()).toByte()
        return Base64.getEncoder().encodeToString(data)
    }

    private fun plainSamples(count: Int): List<ByteArray> = List(count) { sample ->
        ByteArray(900 + (sample * 37) % 1_300) { index -> ((sample * 131 + index * 17) and 0xff).toByte() }
    }

    private fun encryptedMp4(
        samples: List<ByteArray>,
        ivLength: Int = 8,
        subsamples: Boolean = false,
        fixedSize: Boolean = false,
        extraPayload: Int = 0,
        boxBetweenMovieAndMedia: Boolean = false,
        mediaBeforeMovie: Boolean = false,
    ): Fixture {
        val entry = box("enca", ByteArray(28).apply {
            this[17] = 2
            this[19] = 16
        } + esdsBox() + box("sinf", box("frma", "mp4a".toByteArray()) + box("schi", box("tenc", ByteArray(24).apply {
            this[7] = ivLength.toByte()
        }))))
        val stsd = box("stsd", u32(0) + u32(1) + entry)
        val sizes = ByteArrayOutputStream().apply {
            write(u32(0))
            write(u32(if (fixedSize) samples.first().size else 0))
            write(u32(samples.size))
            if (!fixedSize) samples.forEach { write(u32(it.size)) }
        }.toByteArray()
        val sencPayload = ByteArrayOutputStream().apply {
            write(u32(if (subsamples) 2 else 0))
            write(u32(samples.size))
            samples.forEachIndexed { index, sample ->
                // `senc` stores only the declared IV bytes; the cipher counter block pads the rest.
                write(ivFor(index, ivLength).copyOf(ivLength))
                if (!subsamples) return@forEachIndexed
                write(u16(1))
                write(u16(4))
                write(u32(sample.size - 8))
            }
        }.toByteArray()
        val stbl = box("stbl", stsd + box("stsz", sizes) + box("senc", sencPayload))
        val mvhd = box("mvhd", ByteArray(24).apply {
            u32Into(this, 12, 1_000)
            u32Into(this, 16, 200_000)
        })
        val moov = box("moov", mvhd + box("trak", box("mdia", box("minf", stbl))))
        val payload = ByteArrayOutputStream().apply {
            samples.forEachIndexed { index, sample -> write(encryptSample(sample, index, ivLength, subsamples)) }
            write(ByteArray(extraPayload))
        }.toByteArray()
        val media = box("mdat", payload)
        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.US_ASCII))
        val spacer = if (boxBetweenMovieAndMedia) box("free", ByteArray(8)) else ByteArray(0)
        val file = if (mediaBeforeMovie) ftyp + media + moov + box("free", ByteArray(16))
        else ftyp + moov + spacer + media + box("free", ByteArray(16))
        val moovEnd = if (mediaBeforeMovie) file.size - 16 else ftyp.size + moov.size
        return Fixture(
            file = file,
            header = file.copyOfRange(0, minOf(file.size, moovEnd + 16)),
            sampleCount = samples.size,
            entryTypeAt = indexOfAscii(file, "enca"),
        )
    }

    private fun encryptSample(sample: ByteArray, index: Int, ivLength: Int, subsamples: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ivFor(index, ivLength)))
        if (!subsamples) return cipher.doFinal(sample)
        // One declared run: four clear bytes, the rest protected, then four undeclared clear bytes.
        val cipherText = cipher.doFinal(sample.copyOfRange(4, sample.size - 4))
        return sample.copyOf().also { cipherText.copyInto(it, 4) }
    }

    private fun ivFor(index: Int, ivLength: Int) = ByteArray(16).apply {
        for (offset in 0 until ivLength) this[offset] = ((index * 31 + offset * 7 + 1) and 0xff).toByte()
    }

    private fun indexOfAscii(bytes: ByteArray, text: String): Int {
        val needle = text.toByteArray(Charsets.US_ASCII)
        for (start in 0..bytes.size - needle.size) {
            if ((0 until needle.size).all { bytes[start + it] == needle[it] }) return start
        }
        return -1
    }

    private fun box(type: String, payload: ByteArray): ByteArray =
        u32(8 + payload.size) + type.toByteArray(Charsets.US_ASCII) + payload

    private fun u32(value: Int) = byteArrayOf(
        ((value ushr 24) and 0xff).toByte(),
        ((value ushr 16) and 0xff).toByte(),
        ((value ushr 8) and 0xff).toByte(),
        (value and 0xff).toByte(),
    )

    private fun u16(value: Int) = byteArrayOf(((value ushr 8) and 0xff).toByte(), (value and 0xff).toByte())

    private fun u32Into(target: ByteArray, offset: Int, value: Int) = u32(value).copyInto(target, offset)

    private fun esdsBox(): ByteArray {
        val asc = byteArrayOf(((2 shl 3) or 2).toByte(), (2 shl 3).toByte())
        val dsi = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcd = byteArrayOf(0x04, (13 + dsi.size).toByte()) + ByteArray(13).apply {
            this[0] = 0x40
            this[1] = 0x15
        } + dsi
        val esd = byteArrayOf(0x03, (3 + dcd.size).toByte()) + byteArrayOf(0x00, 0x01, 0x00) + dcd
        return box("esds", ByteArray(4) + esd)
    }
}

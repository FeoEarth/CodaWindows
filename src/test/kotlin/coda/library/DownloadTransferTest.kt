// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

class DownloadTransferTest {
    private val root = Files.createTempDirectory("coda-transfer")
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val resolver = Resolver { song, _, _ -> Stream("http://127.0.0.1:${server.address.port}/${song.id}") }
    private fun task(id: String) = Task(
        Download(uuid(), Song("test", id, id), DownloadStatus.RUNNING), Selection(), root.toString(),
    )

    @AfterTest fun close() {
        server.stop(0)
        root.toFile().deleteRecursively()
    }

    @Test fun diskReplacedWhileResolvingCannotReceiveTheDownloadOrLoseFiles() = runBlocking<Unit> {
        val data = Files.createDirectory(root.resolve("profile"))
        val parent = Files.createDirectory(root.resolve("drive"))
        StoragePaths(data).select(setOf(StorageArea.Offline),parent)
        val paths = StoragePaths(data)
        val dir = paths.current(StorageArea.Offline)
        val job = task("swap").copy(directory = dir.toString(), storageId = paths.offlineId)
        server.createContext("/swap") { exchange ->
            exchange.sendResponseHeaders(200, 8)
            exchange.responseBody.use { it.write(ByteArray(8)) }
        }
        server.start()
        val swap = Resolver { song,selection,refresh ->
            Files.move(dir,root.resolve("parked"))
            Files.createDirectory(dir)
            Files.writeString(job.part(),"keep")
            resolver.resolve(song,selection,refresh)
        }
        assertFailsWith<OfflineStorageUnavailable> { job.transfer(swap,storage = paths) { _,_ -> } }
        assertEquals("keep",Files.readString(job.part()))
        assertFalse(Files.exists(job.tag()))
    }

    @Test fun interleavedTransfersDoNotShareFileVerificationState() = runBlocking<Unit> {
        val payloads = mapOf("one" to ByteArray(160_000) { it.toByte() }, "two" to ByteArray(42_000) { 9 })
        for ((id, data) in payloads) server.createContext("/$id") { exchange ->
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        fun expected(id: String) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payloads.getValue(id)))
        var first: String? = null
        var second: String? = null
        // Suspend at progress publication. A second task may run on this same IO thread.
        task("one").transfer(resolver, { _, hash -> first = hash }) { _, _ ->
            if (second == null) launch { task("two").transfer(resolver, { _, hash -> second = hash }) { _, _ -> } }.join()
        }
        assertEquals(expected("two"), second)
        assertEquals(expected("one"), first)
    }

    @Test fun cancellationInterruptsAStalledResponseInsteadOfWaitingForTheReadTimeout() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        val connected = CompletableDeferred<Unit>()
        server.createContext("/stalled") { exchange ->
            try {
                connected.complete(Unit)
                release.await(12, TimeUnit.SECONDS)
            } finally { exchange.close() }
        }
        server.start()
        val active = launch(Dispatchers.IO) {
            try {
                task("stalled").transfer(resolver) { _, _ -> }
            } catch (error: Exception) {
                ensureActive()
                throw error
            }
        }
        try {
            withTimeout(5000) { connected.await() }
            active.cancel()
            assertTrue(withTimeoutOrNull(2000) { active.join(); true } == true, "network call still owns the worker")
        } finally {
            release.countDown()
            active.cancelAndJoin()
        }
    }

    @Test fun theLeaseSpansVerificationAndIsReleasedOnRefreshAndPublishFailure() = runBlocking<Unit> {
        server.createContext("/expired") { exchange ->
            exchange.sendResponseHeaders(410, -1)
            exchange.close()
        }
        val data = ByteArray(42_000) { 9 }
        server.createContext("/renewed") { exchange ->
            exchange.sendResponseHeaders(200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        val events = mutableListOf<String>()
        val leases = Resolver { _, _, refresh ->
            val path = if (refresh) "renewed" else "expired"
            Stream("http://127.0.0.1:${server.address.port}/$path", hold = {
                events.add("hold $path")
                AutoCloseable { events.add("release $path") }
            })
        }
        val failure = assertFailsWith<IllegalStateException> {
            task("inspect").transfer(leases, { _, digest ->
                assertNotNull(digest)
                yield()
                events.add("verify")
                error("failed to write catalog")
            }) { _, _ -> }
        }
        assertEquals("failed to write catalog", failure.message)
        assertEquals(listOf("hold expired", "release expired", "hold renewed", "verify", "release renewed"), events)
    }

    @Test fun cancellationAfterTheFirstBytesKeepsOnlyTheResumablePrefixAndClosesTheLease() = runBlocking<Unit> {
        val task = task("pending-body")
        val prefix = ByteArray(1024) { 7 }
        val release = CountDownLatch(1)
        val prefixWritten = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        server.createContext("/pending-body") { exchange ->
            try {
                exchange.responseHeaders.add("ETag", "\"v1\"")
                exchange.sendResponseHeaders(200, 4096L)
                exchange.responseBody.write(prefix)
                exchange.responseBody.flush()
                release.await(12, TimeUnit.SECONDS)
            } finally { exchange.close() }
        }
        server.start()
        val leases = Resolver { song, selection, refresh ->
            resolver.resolve(song, selection, refresh).copy(hold = { AutoCloseable { released.complete(Unit) } })
        }
        val worker = launch(Dispatchers.IO) {
            task.transfer(leases, { _, _ -> fail("published incomplete download") }) { _, _ -> prefixWritten.complete(Unit) }
        }
        try {
            withTimeout(5000) { prefixWritten.await() }
            worker.cancel()
            withTimeout(2000) { worker.join(); released.await() }
            val kept = Files.readAllBytes(task.part())
            assertTrue(kept.size in 1..prefix.size)
            assertContentEquals(prefix.copyOf(kept.size), kept)
            assertEquals("export:\"v1\"", Files.readString(task.tag()))
        } finally {
            release.countDown()
            worker.cancelAndJoin()
        }
    }

    @Test fun malformedStoredValidatorDoesNotAuthorizeAByteRange() = runBlocking<Unit> {
        val task = task("broken-tag")
        Files.write(task.part(), ByteArray(24))
        Files.writeString(task.tag(), "export:\"truncated")
        val requested = AtomicReference<String?>()
        server.createContext("/broken-tag") { exchange ->
            requested.set(exchange.requestHeaders.getFirst("Range"))
            exchange.sendResponseHeaders(200, 200)
            exchange.responseBody.use { it.write(ByteArray(200)) }
        }
        server.start()
        task.transfer(resolver) { _, _ -> }
        assertNull(requested.get())
        assertEquals(200L, Files.size(task.part()))
    }

    @Test fun anEmptyInvertedRangeCannotPublishAnIncompleteFragment() = runBlocking<Unit> {
        val task = task("inverted")
        Files.write(task.part(), ByteArray(100))
        Files.writeString(task.tag(), "export:\"v1\"")
        server.createContext("/inverted") { exchange ->
            exchange.responseHeaders.add("Content-Range", "bytes 100-99/100")
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.sendResponseHeaders(206, -1)
            exchange.close()
        }
        server.start()
        assertFailsWith<IllegalArgumentException> { task.transfer(resolver) { _, _ -> } }
        assertEquals(100L, Files.size(task.part()))
    }

    @Test fun wrongResponseSizeIsRejectedBeforeWritingAnyBytes() = runBlocking<Unit> {
        val task = task("short")
        val prefix = ByteArray(100) { 3 }
        Files.write(task.part(), prefix)
        Files.writeString(task.tag(), "export:\"v1\"")
        server.createContext("/short") { exchange ->
            exchange.responseHeaders.add("Content-Range", "bytes 100-199/200")
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.sendResponseHeaders(206, 84)
            exchange.responseBody.use { it.write(ByteArray(84)) }
        }
        server.start()
        assertFailsWith<IllegalArgumentException> { task.transfer(resolver) { _, _ -> } }
        assertContentEquals(prefix, Files.readAllBytes(task.part()))
    }

    @Test fun unreadableTagBytesForceACompleteDownload() = runBlocking<Unit> {
        val task = task("unreadable")
        val data = ByteArray(222) { 7 }
        Files.write(task.part(), ByteArray(33))
        Files.write(task.tag(), byteArrayOf(0xff.toByte(), 0xff.toByte()))
        server.createContext("/unreadable") { exchange ->
            exchange.sendResponseHeaders(if ("Range" in exchange.requestHeaders) 416 else 200, data.size.toLong())
            exchange.responseBody.use { it.write(data) }
        }
        server.start()
        task.transfer(resolver) { _, _ -> }
        assertContentEquals(data, Files.readAllBytes(task.part()))
    }
}

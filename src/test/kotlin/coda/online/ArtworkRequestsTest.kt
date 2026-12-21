// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.ResponseBody.Companion.toResponseBody

class ArtworkRequestsTest {
    private val image = "https://cdn.example.org/cover".toHttpUrl()
    private fun Interceptor.Chain.success() = Response.Builder().request(request()).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body("image".toResponseBody()).build()

    @Test fun waitingForBytesDoesNotUseADecoderOrQueueUnlimitedResponses() = runBlocking {
        val started = CountDownLatch(4)
        val next = CountDownLatch(1)
        val encoding = CountDownLatch(2)
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            started.countDown()
            check(next.await(10, TimeUnit.SECONDS))
            chain.success()
        }.build()
        val loader = ArtworkRequests(client) { bytes ->
            val current = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, current) }
            try {
                encoding.countDown()
                check(finish.await(10, TimeUnit.SECONDS))
                bytes
            } finally { active.decrementAndGet() }
        }
        val reads = List(10) { async(Dispatchers.IO) { loader.fetch(image) {} } }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(4, calls.get())
            next.countDown()
            assertTrue(encoding.await(5, TimeUnit.SECONDS))
            assertEquals(4, calls.get())
        } finally {
            next.countDown()
            finish.countDown()
        }
        assertTrue(reads.awaitAll().all { it.decodeToString() == "image" })
        assertEquals(2, peak.get())
        assertEquals(10, calls.get())
    }

    @Test fun aLiveRequestPreservesTheNetworkFailure() = runBlocking {
        val failure = java.io.IOException("socket closed")
        val client = OkHttpClient.Builder().addInterceptor { throw failure }.build()
        val loader = ArtworkRequests(client) { fail("a failed request must not decode") }
        assertEquals(failure.message, assertFailsWith<java.io.IOException> { loader.fetch(image) {} }.message)
    }

    @Test fun leavingThePageCancelsTheCallEvenIfTheTransportIgnoresInterrupts() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = java.util.concurrent.CompletableFuture<Unit>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            started.complete(chain.call())
            release.join()
            chain.success()
        }.build()
        val loader = ArtworkRequests(client) { fail("a cancelled request must not decode") }
        val task = launch(Dispatchers.IO) { loader.fetch(image) {} }
        try {
            val call = withTimeout(5000) { started.await() }
            task.cancel()
            assertTrue(call.isCanceled())
        } finally {
            release.complete(Unit)
            task.cancelAndJoin()
        }
        assertTrue(task.isCancelled)
    }
}

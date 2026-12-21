// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Download
import coda.core.DownloadStatus.*
import coda.core.Resolver
import coda.core.Selection
import coda.core.Song
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlin.test.*

class DownloadBatchTest {
    private val root = Files.createTempDirectory("coda-batch")
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val writer = Mutex()
    private val tier = Selection("lossless", "test")
    private val song = Song("test", "id", "歌曲", accountId = "first", installation = "one")
    private val began = Channel<String>(Channel.UNLIMITED)
    private val released = AtomicInteger()
    private val stopping = Channel<Unit>(Channel.UNLIMITED)
    @Volatile private var holdExit: CompletableDeferred<Unit>? = null
    @Volatile private var expectCleanupError = false
    private val writes = AtomicInteger()
    @Volatile private var blocked = false
    private val queue = object : DownloadQueue {
        @Volatile override var tasks: List<Task> = emptyList()
        override val directory = root.toString()
        override val changes = emptyFlow<List<Task>>()
        override fun saveTasks(tasks: List<Task>) {
            check(writer.isLocked)
            if (blocked) throw IOException("blocked")
            this.tasks = tasks
            writes.incrementAndGet()
        }
        override fun progress(task: Task) = error("no transfer")
        override fun showError(message: String) = error(message)
    }
    private val coordinator = DownloadCoordinator(
        scope, writer, root,
        Resolver { track, _, _ ->
            try {
                began.send(track.id)
                awaitCancellation()
            } finally {
                released.incrementAndGet()
                holdExit?.let { gate ->
                    withContext(NonCancellable) {
                        stopping.send(Unit)
                        gate.await()
                    }
                }
            }
        },
        MediaProbe(root, root), { false }, { name, failure ->
            if (!expectCleanupError || name != "download.cleanup.failed") throw AssertionError(failure)
        }, queue,
    )

    @AfterTest fun cleanup() {
        blocked = false
        holdExit?.complete(Unit)
        runBlocking { scope.coroutineContext.job.cancelAndJoin() }
        root.toFile().deleteRecursively()
    }

    private suspend fun reserveWorkers() {
        val held = listOf("held-1", "held-2").map { song.copy(id = it) to tier }
        coordinator.enqueue(held, false)
        assertEquals(setOf("held-1", "held-2"), setOf(began.receive(), began.receive()))
        assertTrue(queue.tasks.all { it.job.status == RUNNING })
        writes.set(0)
    }

    @Test fun batchPreservesOrderIdentitiesAndPrivateFilesInOneWrite() = runBlocking<Unit> {
        withTimeout(8000) {
            reserveWorkers()
            val media = Files.writeString(root.resolve("private.media"), "protected")
            val done = song.copy(id = "existing")
            val privateFile = Task(Download("done", done, COMPLETE, file = media.toString()), tier, root.toString())
            val resumed = song.copy(id = "old")
            val fragment = Task(Download("existing-id", resumed, PAUSED, 30, 100), tier, root.toString())
            queue.tasks = queue.tasks + listOf(fragment, privateFile)
            val other = song.copy(accountId = "second")
            val reinstall = song.copy(installation = "two")
            val requests = listOf(
                song to tier, song to tier, done to tier, other to tier, reinstall to tier,
                song to tier.copy(quality = "standard"), resumed to tier,
                song.copy(sourceId = "local") to tier, song.copy(id = "pin") to tier.copy(pin = "temporary"),
            )
            val result = coordinator.enqueue(requests, true)
            assertEquals(5, result.added)
            assertEquals(2, result.failed)
            assertNotNull(result.lastFailure)
            assertEquals(setOf(song.key, done.key, other.key, resumed.key), result.accepted)
            assertEquals(1, writes.get())
            assertSame(privateFile, queue.tasks[2])
            val jobs = queue.tasks.drop(3)
            assertEquals(listOf(song, other, reinstall, song, resumed), jobs.map { it.job.song })
            assertTrue(jobs.all { it.job.status == QUEUED && it.job.waitForUnmetered })
            assertEquals("standard", jobs[3].selection.quality)
            assertEquals("existing-id", jobs.last().job.id)
            assertEquals(30L, jobs.last().job.bytes)
            assertEquals(0, coordinator.enqueue(requests, false).added)
            assertEquals(1, writes.get())
            assertEquals("protected", Files.readString(media))
            assertFailsWith<IllegalArgumentException> { coordinator.enqueue(song.copy(path = "local"), tier, false) }
        }
    }

    @Test fun onePauseAndRetryUseTheLatestStatusesAndJoinOnlyActiveWorkers() = runBlocking<Unit> {
        withTimeout(8000) {
            reserveWorkers()
            val requests = List(100) { song.copy(id = "q-$it") to tier }
            coordinator.enqueue(requests, false)
            val held = queue.tasks.take(2)
            val ids = queue.tasks.drop(2).mapTo(mutableSetOf()) { it.job.id } + "gone"
            writes.set(0)
            assertEquals(100, coordinator.pause(ids))
            assertEquals(1, writes.get())
            assertEquals(0, coordinator.pause(ids))
            assertEquals(1, writes.get())
            assertEquals(100, coordinator.retry(ids, true))
            assertEquals(2, writes.get())
            assertEquals(held, queue.tasks.take(2))
            assertTrue(queue.tasks.drop(2).all { it.job.status == QUEUED && it.job.waitForUnmetered })
            assertEquals(0, released.get())
            assertEquals(102, coordinator.pause(queue.tasks.mapTo(hashSetOf()) { it.job.id }))
            assertEquals(3, writes.get())
            assertEquals(2, released.get())
            assertTrue(queue.tasks.all { it.job.status == PAUSED })
            assertTrue(began.tryReceive().isFailure)
        }
    }

    @Test fun cancellationCleansOnlySelectedFragmentsAndRetainsCleanupFailures() = runBlocking<Unit> {
        withTimeout(8000) {
            reserveWorkers()
            coordinator.enqueue(List(61) { song.copy(id = "pending-$it") to tier }, false)
            val selected = queue.tasks.drop(2).take(60)
            val unselected = queue.tasks.last()
            val folder = root.resolve("offline")
            val partial = selected.first().copy(directory = folder.toString())
            val failed = selected.last().copy(directory = folder.toString())
            val unrelated = unselected.copy(directory = folder.toString())
            Files.writeString(partial.part(), "partial")
            Files.writeString(partial.tag(), "tag")
            Files.writeString(unrelated.part(), "keep")
            Files.createFile(Files.createDirectory(failed.part()).resolve("busy"))
            val media = Files.writeString(folder.resolve("complete.media"), "done")
            val complete = Task(Download(uuid(), song, COMPLETE, file = media.toString()), tier, root.toString())
            val ids = selected.mapTo(hashSetOf()) { it.job.id } + complete.job.id + "missing"
            queue.tasks = queue.tasks + complete
            writes.set(0)
            expectCleanupError = true
            val result = coordinator.cancelPending(ids)
            expectCleanupError = false
            assertEquals(DownloadRemoval(59, setOf(failed.job.id)), result)
            assertEquals(2, writes.get())
            assertEquals(0, released.get())
            assertEquals(5, queue.tasks.size)
            assertEquals(PAUSED, queue.tasks.single { it.job.id == failed.job.id }.job.status)
            assertSame(complete, queue.tasks.last())
            assertTrue(Files.notExists(partial.part()))
            assertTrue(Files.notExists(partial.tag()))
            assertEquals("keep", Files.readString(unrelated.part()))
            assertEquals("done", Files.readString(media))
            Files.delete(failed.part().resolve("busy"))
            assertEquals(DownloadRemoval(1, emptySet()), coordinator.cancelPending(ids))
            assertEquals(3, writes.get())
            assertEquals(DownloadRemoval(0, emptySet()), coordinator.cancelPending(ids))
            assertEquals(3, writes.get())
        }
    }

    @Test fun retryWhileCancellationJoinsWorkersKeepsTheNewAttempt() = runBlocking<Unit> {
        withTimeout(8000) {
            reserveWorkers()
            val selected = queue.tasks
            val ids = selected.mapTo(hashSetOf()) { it.job.id }
            val first = selected.first().job.id
            val release = CompletableDeferred<Unit>()
            holdExit = release
            try {
                val removing = async { coordinator.cancelPending(ids) }
                repeat(2) { stopping.receive() }
                assertTrue(queue.tasks.all { it.job.status == PAUSED })
                assertEquals(1, coordinator.retry(setOf(first), false))
                release.complete(Unit)
                assertEquals(DownloadRemoval(1, emptySet()), removing.await())
                assertEquals(selected.first().job.song.id, began.receive())
                val remaining = queue.tasks.single()
                assertEquals(first, remaining.job.id)
                assertEquals(RUNNING, remaining.job.status)
            } finally {
                release.complete(Unit)
                holdExit = null
            }
        }
    }

    @Test fun retryAndPauseDuringCancellationKeepsAnEqualButNewAttempt() = runBlocking<Unit> {
        withTimeout(8000) {
            reserveWorkers()
            coordinator.enqueue(song, tier, false)
            val job = queue.tasks.last()
            val ids = queue.tasks.mapTo(hashSetOf()) { it.job.id }
            val pending = setOf(job.job.id)
            val part = job.copy(directory = root.resolve("offline").toString()).part()
            Files.writeString(part, "resume")
            val release = CompletableDeferred<Unit>()
            holdExit = release
            try {
                val removing = async { coordinator.cancelPending(ids) }
                repeat(2) { stopping.receive() }
                val stopped = queue.tasks.last()
                assertEquals(1, coordinator.retry(pending, false))
                assertEquals(1, coordinator.pause(pending))
                val latest = queue.tasks.last()
                assertEquals(stopped, latest)
                assertNotSame(stopped, latest)
                release.complete(Unit)
                assertEquals(DownloadRemoval(2, emptySet()), removing.await())
                assertSame(latest, queue.tasks.single())
                assertEquals("resume", Files.readString(part))
            } finally {
                release.complete(Unit)
                holdExit = null
            }
        }
    }

    @Test fun aFailedCatalogCommitDoesNotCancelOrStartWorkers() = runBlocking<Unit> {
        withTimeout(8000) {
            reserveWorkers()
            val paused = Task(Download("paused", song, PAUSED), tier, root.toString())
            queue.tasks = queue.tasks + paused
            val baseline = queue.tasks
            val ids = baseline.mapTo(hashSetOf()) { it.job.id }
            blocked = true
            assertFailsWith<IOException> { coordinator.pause(ids) }
            assertFailsWith<IOException> { coordinator.cancelPending(ids) }
            assertFailsWith<IOException> { coordinator.retry(ids, false) }
            assertFailsWith<IOException> { coordinator.enqueue(listOf(song to tier), false) }
            assertSame(baseline, queue.tasks)
            assertEquals(0, writes.get())
            assertEquals(0, released.get())
            assertTrue(began.tryReceive().isFailure)
            blocked = false
            assertEquals(2, coordinator.pause(ids))
            assertEquals(2, released.get())
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.DownloadStatus.PAUSED
import coda.core.DownloadStatus.QUEUED
import coda.core.DownloadStatus.RUNNING
import coda.core.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadCoordinatorTest {
    private val root = Files.createTempDirectory("CodaDownloads")
    private val first = Song("source", "1", "一")
    private val second = Song("source", "2", "二")
    private val third = Song("source", "3", "三")

    @AfterTest fun clear() {
        root.toFile().deleteRecursively()
    }

    @Test fun rollbackPreservesTheCatalogFailureAndTheCompetingFile() = runBlocking {
        val source = Files.writeString(root.resolve("audio.part"), "original")
        val target = root.resolve("audio.mp3")
        val writer = Mutex()
        val failure = IOException("catalog could not be saved")
        val result = assertFailsWith<IOException> {
            publishDownload(source, target, writer, null) {
                assertTrue(writer.isLocked)
                Files.writeString(source, "replacement")
                throw failure
            }
        }
        assertSame(failure, result)
        assertTrue(result.suppressed.single() is FileAlreadyExistsException)
        assertEquals("replacement", Files.readString(source))
        assertEquals("original", Files.readString(target))
        assertFalse(writer.isLocked)
    }

    @Test fun exportNeverOverwritesAConflictingTargetAndCanRollBack() = runBlocking {
        val source = Files.writeString(root.resolve("audio.part"), "original")
        val target = Files.writeString(root.resolve("audio.mp3"), "other")
        val writer = Mutex()
        assertFailsWith<FileAlreadyExistsException> {
            publishDownload(source, target, writer, null) { error("unexpected commit") }
        }
        assertEquals("other", Files.readString(target))
        Files.delete(target)
        assertFailsWith<IOException> {
            publishDownload(source, target, writer, null) { throw IOException("catalog") }
        }
        assertTrue(Files.notExists(target))
        assertEquals("original", Files.readString(source))
    }

    @Test fun crossVolumeCopyPrecedesLockAndCleansUpOnCancellationOrFailure() = runBlocking {
        val other = Path.of("/dev/shm")
        org.junit.Assume.assumeTrue(Files.isWritable(other) && Files.getFileStore(root) != Files.getFileStore(other))
        val destination = Files.createTempDirectory(other, "coda-export")
        val data = ByteArray(400_000) { it.toByte() }
        val source = Files.write(root.resolve("song.part"), data)
        val target = destination.resolve("song.wav")
        val writer = Mutex(locked = true)
        fun pending() = Files.list(destination).use { it.toList() }
        try {
            val job = async(Dispatchers.IO) {
                publishDownload(source, target, writer, null) { error("unexpected commit") }
            }
            try {
                withTimeout(4000) {
                    while (pending().none { Files.size(it) == data.size.toLong() }) delay(5)
                }
                assertTrue(Files.notExists(target))
                assertContentEquals(data, Files.readAllBytes(pending().single()))
                job.cancel()
                job.join()
            } finally {
                writer.unlock()
            }
            assertTrue(pending().isEmpty())
            var checks = 0
            assertFailsWith<IllegalStateException> {
                publishDownload(source, target, writer, { check(++checks == 1) }) {
                    error("must not commit a revoked export")
                }
            }
            assertEquals(2, checks)
            assertTrue(pending().isEmpty())
            assertFailsWith<IOException> {
                publishDownload(source, target, writer, null) { throw IOException("catalog") }
            }
            assertTrue(pending().isEmpty())
            assertContentEquals(data, Files.readAllBytes(source))
            publishDownload(source, target, writer, null) {
                assertTrue(writer.isLocked)
                assertEquals(data.size.toLong(), it)
                assertTrue(Files.exists(target))
            }
            assertEquals(listOf(target), pending())
            assertContentEquals(data, Files.readAllBytes(target))
        } finally {
            destination.toFile().deleteRecursively()
        }
    }

    @Test fun cancellationReleasesSlotOnlyAfterWorkerCleanup() =
        runBlocking<Unit> {
            val starts = Channel<String>(Channel.UNLIMITED)
            val cleaning = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            DesktopLibrary(root, root) { song, _, _ ->
                try {
                    starts.send(song.id)
                    awaitCancellation()
                } finally {
                    if (song == first) {
                        withContext(NonCancellable) {
                            cleaning.complete(Unit)
                            withTimeout(10000) { release.await() }
                        }
                    }
                }
            }.use { library ->
                withTimeout(8000) {
                    library.download(first)
                    library.download(second)
                    assertEquals(setOf(first.id, second.id), setOf(starts.receive(), starts.receive()))
                    library.download(third)
                    library.download(third)
                    val id =
                        library.state.value.downloads
                            .single { it.song == first }
                            .id
                    val cancel = async { library.cancelDownload(id) }
                    try {
                        cleaning.await()
                        assertFalse(cancel.isCompleted)
                        assertEquals(
                            listOf(PAUSED, RUNNING, QUEUED),
                            library.state.value.downloads
                                .map { it.status },
                        )
                        library.favorite(second, true)
                    } finally {
                        release.complete(Unit)
                    }
                    assertTrue(cancel.await())
                    assertEquals(third.id, starts.receive())
                    val state = library.state.value
                    assertEquals(listOf(second, third), state.downloads.map { it.song })
                    assertEquals(listOf(second), state.favorites)
                    assertEquals(listOf(second), readCatalog(root.resolve("catalog.json")).view.favorites)
                }
            }
        }

    @Test fun deniedDownloadsKeepOnlyTheRecoveryCategoryAndClearItOnRetry() =
        runBlocking<Unit> {
            withTimeout(8000) {
                DesktopLibrary(root,root) { _,_,_ ->
                    throw coda.plugins.PluginFailure("signer-permission","private URL or cookie")
                }.use { library ->
                    library.download(first)
                    while (library.state.value.downloads.firstOrNull()?.status != coda.core.DownloadStatus.FAILED) delay(10)
                    val job = library.state.value.downloads.single()
                    assertEquals(coda.core.AccessIssue.SignerGuest, job.accessIssue)
                    assertEquals(job.accessIssue?.label,job.error)
                }
                assertFalse(Files.readString(root.resolve("catalog.json")).contains("private URL"))
                val start = CompletableDeferred<Unit>()
                DesktopLibrary(root,root) { _,_,_ ->
                    start.complete(Unit)
                    awaitCancellation()
                }.use { library ->
                    val task = library.state.value.downloads.single()
                    assertEquals(coda.core.AccessIssue.SignerGuest,task.accessIssue)
                    library.retryDownload(task.id)
                    start.await()
                    assertEquals(null,library.state.value.downloads.single().accessIssue)
                }
            }
        }

    @Test fun reopeningRestartsInterruptedTransferAndKeepsPausedJob() =
        runBlocking<Unit> {
            withTimeout(8000) {
                val started = Channel<String>(Channel.UNLIMITED)

                fun open() =
                    DesktopLibrary(root, root) { song, _, _ ->
                        started.send(song.id)
                        awaitCancellation()
                    }
                val ids =
                    open().use { library ->
                        library.download(first)
                        library.download(second)
                        repeat(2) { started.receive() }
                        val ids =
                            library.state.value.downloads
                                .map { it.id }
                        library.pauseDownload(ids.first())
                        ids
                    }
                open().use { library ->
                    assertEquals(second.id, started.receive())
                    val jobs = library.state.value.downloads
                    assertEquals(ids, jobs.map { it.id })
                    assertEquals(listOf(PAUSED, RUNNING), jobs.map { it.status })
                    library.retryDownload(ids.first())
                    assertEquals(first.id, started.receive())
                    assertEquals(
                        listOf(RUNNING, RUNNING),
                        library.state.value.downloads
                            .map { it.status },
                    )
                }
            }
        }

    @Test fun moveFallsBackWhenAtomicMoveIsUnsupportedWithoutOverwritingProtectedTarget() {
        val source = Files.writeString(root.resolve("part"), "fresh")
        val target = Files.writeString(root.resolve("dest"), "existing")
        moveWithFallback(source, target, replace = true) { s, t, opts ->
            if (java.nio.file.StandardCopyOption.ATOMIC_MOVE in opts) {
                throw java.nio.file.AtomicMoveNotSupportedException(s.toString(), t.toString(), "exFAT")
            }
            Files.move(s, t, *opts)
        }
        assertEquals("fresh", Files.readString(target))

        val second = Files.writeString(root.resolve("part2"), "next")
        assertFailsWith<FileAlreadyExistsException> {
            moveWithFallback(second, target, replace = false) { s, t, opts ->
                if (java.nio.file.StandardCopyOption.ATOMIC_MOVE in opts) {
                    throw java.nio.file.AtomicMoveNotSupportedException(s.toString(), t.toString(), "exFAT")
                }
                Files.move(s, t, *opts)
            }
        }
        assertEquals("fresh", Files.readString(target))
        Files.delete(target)
        moveWithFallback(second, target, replace = false) { s, t, opts ->
            if (java.nio.file.StandardCopyOption.ATOMIC_MOVE in opts) {
                throw java.nio.file.AtomicMoveNotSupportedException(s.toString(), t.toString(), "exFAT")
            }
            Files.move(s, t, *opts)
        }
        assertEquals("next", Files.readString(target))
    }
}

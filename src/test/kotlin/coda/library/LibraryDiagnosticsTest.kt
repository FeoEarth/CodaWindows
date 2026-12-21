// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.DownloadStatus
import coda.core.Playback
import coda.core.QueueItem
import coda.core.Song
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

class LibraryDiagnosticsTest {
    private val root = Files.createTempDirectory("CodaDiagnostics")
    private val events = CopyOnWriteArrayList<String>()
    private val log: (String, Throwable?) -> Unit = { action, _ -> events.add(action) }

    @AfterTest fun clear() { root.toFile().deleteRecursively() }

    @Test fun scanReportsOnlyFirstFailurePerStageAndClearsBusyFlag() = runBlocking<Unit> {
        DesktopLibrary(root, root, log) { _, _, _ -> error("offline") }.use { library ->
            val missing = List(10) { root.resolve("private-$it").toString() }
            val broken = List(2) { Files.createFile(root.resolve("broken-$it.mp3")).toString() }
            assertTrue(library.scan(missing + broken).isEmpty())
            assertEquals(listOf("library.scan.start", "library.scan.walk.failed",
                "library.scan.inspect.failed", "library.scan.partial"), events.toList())
            events.clear()
            assertFailsWith<InvalidPathException> { library.scan(listOf("bad\u0000path")) }
            assertFalse(library.state.value.scanning)
            assertEquals(listOf("library.scan.start", "library.scan.failed"), events.toList())
        }
    }

    @Test fun cancellingDuringTraversalRestoresTheCommittedCatalog() = runBlocking<Unit> {
        lateinit var scan: Job
        DesktopLibrary(root, root, { name, _ ->
            events.add(name)
            if (name == "library.scan.walk.failed") scan.cancel()
        }) { _, _, _ -> error("offline") }.use { library ->
            scan = launch(start = CoroutineStart.LAZY) {
                library.scan(List(2) { root.resolve("missing-$it").toString() })
            }
            scan.join()
            assertTrue(scan.isCancelled)
            assertFalse(library.state.value.scanning)
            assertNull(library.state.value.error)
            assertEquals(listOf("library.scan.start", "library.scan.walk.failed", "library.scan.cancelled"),
                events.toList())
        }
    }

    @Test fun diagnosticFailureCannotMaskDriveCancellationOrDisconnect() = runBlocking<Unit> {
        DesktopLibrary(root, root, { name, _ -> events.add(name); error("sink failed") }) { _, _, _ ->
            error("offline")
        }.use { library ->
            assertFailsWith<CancellationException> {
                library.connectDrive({ throw CancellationException("private") }, { true }) { error("unexpected commit") }
            }
            library.sync("")
            assertEquals(listOf("sync.drive.start", "sync.drive.cancelled", "sync.start", "sync.disconnected"),
                events.toList())
        }
    }

    @Test fun costDeferralAndPauseAreNotTransferFailures() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        DesktopLibrary(root, root, log) { song, _, _ ->
            if (song.id == "pause") {
                entered.complete(Unit)
                awaitCancellation()
            }
            error("private failure")
        }.use { library ->
            withTimeout(5000) {
                val song = Song("provider", "pause", "private")
                library.connectionCost = { true }
                library.download(song, waitForUnmetered = true)
                val id = library.state.first { it.downloads.single().status == DownloadStatus.WAITING }.downloads.single().id
                library.retryDownload(id, false)
                entered.await()
                library.pauseDownload(id)
                assertTrue(events.isEmpty())
                library.download(song.copy(id = "fail"))
                library.state.first { state -> state.downloads.any { it.status == DownloadStatus.FAILED } }
                assertEquals(listOf("download.transfer.failed"), events.toList())
            }
        }
    }

    @Test fun listeningSaveFailureKeepsTheCauseAndDoesNotStopTheMeter() = runBlocking<Unit> {
        val failures = CopyOnWriteArrayList<Throwable>()
        Files.createDirectories(root)
        Files.createDirectory(root.resolve("listening.json"))
        val song = Song("local", "listen", "听歌", path = root.resolve("a.wav").toString(), durationMs = 180_000)
        val item = QueueItem(song)
        val started = System.nanoTime()
        DesktopLibrary(root, root, { action, failure ->
            events.add(action)
            if (failure != null) failures.add(failure)
        }) { _, _, _ -> error("offline") }.use { library ->
            library.playback = {
                val position = (System.nanoTime() - started) / 1_000_000
                Playback(listOf(item), item.id, playing = true, positionMs = position, durationMs = 180_000, volume = 1f)
            }
            withTimeout(12_000) {
                library.state.first { it.error == "无法保存听歌记录" }
            }
            assertEquals("无法保存听歌记录", library.state.value.error)
            assertTrue(events.contains("library.listening.failed"))
            assertTrue(failures.isNotEmpty())
            library.playback = { null }
            delay(600)
            assertEquals("无法保存听歌记录", library.state.value.error)
        }
    }
}

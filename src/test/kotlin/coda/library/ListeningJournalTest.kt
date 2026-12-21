// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.DownloadStatus
import coda.core.Song
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ListeningJournalTest {
    private val song = Song("local", "1", "曲", path = "C:/Music/a.flac")

    @Test fun journalRoundTripAndMergePreferTheLongerListen() {
        val older = ListeningEvent("same", song, 10, 5_000, 180_000)
        val newer = older.copy(heardMs = 25_000)
        val other = ListeningEvent("other", song.copy(id = "2", title = "第二首"), 11, 8_000, 180_000)
        val bytes = listeningJournal(listOf(newer, other))
        val parsed = parseListeningJournal(bytes)
        assertEquals(listOf(newer, other), parsed)
        val merged = mergeListeningEvents(listOf(older), parsed!!)
        assertEquals(listOf(newer, other), merged)
        assertEquals(listOf(older), mergeListeningEvents(listOf(older), emptyList()))
        assertNull(parseListeningJournal("{\"format\":\"nope\"}".toByteArray()))
        assertNull(parseListeningJournal(byteArrayOf(1, 2, 3)))
    }

    @Test fun checkpointsStoreOnlyNewRowsAndRecoverAcrossSeveralRestarts() {
        val root = Files.createTempDirectory("coda-journal-prefix")
        try {
            val file = root.resolve("listening.json")
            val stored = List(10_000) { ListeningEvent("stored-$it", song, 10_000L - it, 7_000, 180_000) }
            val base = Catalog(coda.core.CollectionState(), events = stored, generation = uuid())
            val journal = ListeningJournal(file)
            val a = ListeningEvent("a", song, 20_000, 5_000, 180_000)
            val b = a.copy(id = "b", startedAt = 30_000)
            val later = a.copy(heardMs = 30_000)
            fun rows() = parseListeningJournal(Files.readAllBytes(file), base.generation)

            var current = journal.checkpoint(journal.restore(base), a)
            assertEquals(listOf(a), rows())
            current = journal.checkpoint(current, later)
            assertEquals(listOf(later), rows())
            current = journal.checkpoint(current, b)
            assertEquals(listOf(b, later), rows())
            assertEquals(10_000, current.events.size)
            assertEquals(stored[9_997], current.events.last())
            assertTrue(journal.pending)

            val restart = ListeningJournal(file)
            val recovered = restart.restore(base)
            assertEquals(current.events, recovered.events)
            val updated = b.copy(heardMs = 42_000)
            current = restart.checkpoint(recovered, updated)
            assertEquals(listOf(updated, later), rows())
            assertEquals(current.events, ListeningJournal(file).restore(base).events)
            val saved = current.copy(generation = uuid())
            restart.committed()
            assertTrue(!restart.pending)
            assertEquals(saved.events, ListeningJournal(file).restore(saved).events)
            val continued = updated.copy(heardMs = 60_000)
            current = restart.checkpoint(saved, continued)
            assertEquals(listOf(continued), parseListeningJournal(Files.readAllBytes(file), saved.generation))
            assertEquals(current.events, ListeningJournal(file).restore(saved).events)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun failedCheckpointDoesNotExtendOrDiscardThePendingPrefix() {
        val root = Files.createTempDirectory("coda-journal-retry")
        try {
            val file = root.resolve("listening.json")
            val old = ListeningEvent("stored", song, 100, 6_000, 180_000)
            val base = Catalog(coda.core.CollectionState(), events = listOf(old))
            val a = old.copy(id = "a")
            val b = old.copy(id = "b")
            val journal = ListeningJournal(file)
            val current = journal.checkpoint(base, a)
            val blocked = root.resolve("blocked")
            Files.move(file, blocked)
            Files.createFile(Files.createDirectory(file).resolve("busy"))
            kotlin.test.assertFailsWith<java.io.IOException> { journal.checkpoint(current, b) }
            assertTrue(journal.pending)
            Files.delete(file.resolve("busy"))
            Files.delete(file)
            Files.move(blocked, file)
            assertEquals(listOf(a), parseListeningJournal(Files.readAllBytes(file)))
            val retry = journal.checkpoint(current, b)
            assertEquals(listOf(b, a), parseListeningJournal(Files.readAllBytes(file)))
            assertEquals(listOf(b, a, old), retry.events)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun legacyFullJournalAndUpdatesToOlderIdsKeepTheMostRecentOrder() {
        val root = Files.createTempDirectory("coda-journal-legacy")
        try {
            val file = root.resolve("listening.json")
            val stored = List(8) { ListeningEvent("old-$it", song, 10_000L - it, 7_000, 180_000) }
            val base = Catalog(coda.core.CollectionState(), events = stored)
            val first = stored.first().copy(heardMs = 10_000)
            val second = stored.last().copy(heardMs = 20_000)
            val original = listOf(first) + stored.drop(1)
            file.atomicWrite(listeningJournal(original))
            val journal = ListeningJournal(file)
            val current = journal.checkpoint(journal.restore(base), second)
            assertEquals(listOf(second) + original.dropLast(1), current.events)
            assertEquals(current.events, ListeningJournal(file).restore(base).events)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun restartKeepsTheJournalThenALibrarySaveFoldsIt() = runBlocking<Unit> {
        val root = Files.createTempDirectory("coda-journal")
        val bin = Path.of("C:/Windows")
        try {
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use { it.favorite(song, true) }
            val event = ListeningEvent("evt", song, 10, 20_000, 180_000)
            val generation = readCatalog(root.resolve("catalog.json")).generation
            root.resolve("listening.json").atomicWrite(listeningJournal(listOf(event), generation))
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(20_000L, it.snapshots.value.events.single().heardMs)
                it.favorite(song, false)
            }
            assertTrue(Files.notExists(root.resolve("listening.json")))
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(20_000L, it.snapshots.value.events.single().heardMs)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun closeFoldsTheJournalIntoTheCatalog() = runBlocking<Unit> {
        val root = Files.createTempDirectory("coda-journal-close")
        val bin = Path.of("C:/Windows")
        try {
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use { it.favorite(song, true) }
            val event = ListeningEvent("evt", song, 10, 20_000, 180_000)
            val generation = readCatalog(root.resolve("catalog.json")).generation
            root.resolve("listening.json").atomicWrite(listeningJournal(listOf(event), generation))
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(20_000L, it.snapshots.value.events.single().heardMs)
            }
            assertTrue(Files.notExists(root.resolve("listening.json")))
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(20_000L, it.snapshots.value.events.single().heardMs)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun copyingBothLibraryFilesKeepsCheckpointedEvents() = runBlocking<Unit> {
        val root = Files.createTempDirectory("coda-journal-copy")
        val copy = Files.createTempDirectory("coda-journal-copy-dest")
        val bin = Path.of("C:/Windows")
        try {
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use { it.favorite(song, true) }
            val event = ListeningEvent("evt", song, 10, 20_000, 180_000)
            val generation = readCatalog(root.resolve("catalog.json")).generation
            root.resolve("listening.json").atomicWrite(listeningJournal(listOf(event), generation))
            Files.copy(root.resolve("catalog.json"), copy.resolve("catalog.json"))
            Files.copy(root.resolve("listening.json"), copy.resolve("listening.json"))
            DesktopLibrary(copy, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(20_000L, it.snapshots.value.events.single().heardMs)
                assertEquals(song.key, it.state.value.favorites.single().key)
            }
        } finally {
            root.toFile().deleteRecursively()
            copy.toFile().deleteRecursively()
        }
    }

    @Test fun unreadableJournalKeepsTheCatalogEvents() = runBlocking<Unit> {
        val root = Files.createTempDirectory("coda-journal-bad")
        val bin = Path.of("C:/Windows")
        try {
            val stored = ListeningEvent("stored", song, 10, 12_000, 180_000)
            val catalog = Catalog(coda.core.CollectionState(downloadDir = root.toString()), events = listOf(stored))
            root.resolve("catalog.json").atomicWrite(catalog.json().toString().toByteArray())
            Files.write(root.resolve("listening.json"), byteArrayOf(1, 2, 3))
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(12_000L, it.snapshots.value.events.single().heardMs)
            }
            assertEquals(listOf(stored), loadLibraryFiles(root.resolve("catalog.json"), root.resolve("listening.json")).events)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun restartKeepsDownloadBytesFromTheTransferJournal() = runBlocking<Unit> {
        val root = Files.createTempDirectory("coda-transfer")
        val bin = Path.of("C:/Windows")
        try {
            val id = uuid()
            val download = coda.core.Download(id, song.copy(sourceId = "provider", path = null),
                coda.core.DownloadStatus.RUNNING, bytes = 10, total = 100)
            val catalog = Catalog(coda.core.CollectionState(downloadDir = root.toString()),
                tasks = listOf(Task(download, coda.core.Selection(), root.toString())))
            root.resolve("catalog.json").atomicWrite(catalog.json().toString().toByteArray())
            root.resolve("transfer.json").atomicWrite(transferJournal(mapOf(id to TransferSample(64, 100))))
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use {
                assertEquals(64L, it.snapshots.value.tasks.single().job.bytes)
                assertEquals(64L, it.state.value.downloads.single().bytes)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun pauseAndRestartKeepTheLatestDownloadBytes() = runBlocking<Unit> {
        val root = Files.createTempDirectory("coda-transfer-pause")
        val bin = Path.of("C:/Windows")
        val payload = ByteArray(192 * 1024) { 7 }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { output ->
                output.write(payload, 0, 96 * 1024)
                output.flush()
                Thread.sleep(400)
                output.write(payload, 96 * 1024, payload.size - 96 * 1024)
            }
        }
        server.start()
        try {
            val remote = song.copy(sourceId = "provider", path = null)
            DesktopLibrary(root, bin) { _, _, _ ->
                coda.core.Stream("http://127.0.0.1:${server.address.port}/")
            }.use { library ->
                library.download(remote)
                val live = withTimeout(8_000) {
                    library.transferProgress.first { samples -> samples.values.any { it.bytes > 0 } }
                }
                val id = live.keys.single()
                library.pauseDownload(id)
                assertEquals(DownloadStatus.PAUSED, library.state.value.downloads.single().status)
                assertTrue(library.state.value.downloads.single().bytes > 0)
            }
            DesktopLibrary(root, bin) { _, _, _ -> error("offline") }.use { library ->
                assertEquals(DownloadStatus.PAUSED, library.state.value.downloads.single().status)
                assertTrue(library.state.value.downloads.single().bytes > 0)
            }
        } finally {
            server.stop(0)
            root.toFile().deleteRecursively()
        }
    }

    @Test fun completedDownloadKeepsThePublishedFileSize() = runBlocking<Unit> {
        val mediaBin = System.getenv("CODA_TEST_WINDOWS_HOME")?.let { Path.of(it, "bin") } ?: Path.of("/usr/bin")
        val probe = mediaBin.resolve(if (System.getProperty("os.name").startsWith("Windows")) "ffprobe.exe" else "ffprobe")
        if (!Files.isRegularFile(probe)) return@runBlocking
        val root = Files.createTempDirectory("coda-transfer-complete")
        val wav = root.resolve("tone.wav")
        val samples = 4800
        Files.write(wav, java.nio.ByteBuffer.allocate(samples * 2 + 44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(samples * 2 + 36).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(samples * 2)
            repeat(samples) { putShort(0) }
        }.array())
        val payload = Files.readAllBytes(wav)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload) }
        }
        server.start()
        try {
            val remote = song.copy(sourceId = "provider", path = null)
            DesktopLibrary(root, mediaBin) { _, _, _ ->
                coda.core.Stream("http://127.0.0.1:${server.address.port}/", format = "WAV")
            }.use { library ->
                library.downloadDir(root.resolve("music").toString())
                library.download(remote)
                val done = withTimeout(15_000) {
                    library.state.first { it.downloads.single().status == DownloadStatus.COMPLETE }
                }.downloads.single()
                val file = Path.of(requireNotNull(library.offline(remote)))
                assertEquals(Files.size(file), done.bytes)
                assertEquals(done.bytes, done.total)
            }
        } finally {
            server.stop(0)
            root.toFile().deleteRecursively()
        }
    }
}

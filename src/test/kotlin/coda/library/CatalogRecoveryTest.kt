// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.nio.file.Files
import kotlin.test.*

class CatalogRecoveryTest {
    private val root = Files.createTempDirectory("coda-recovery")
    private val path = root.resolve("catalog.json")
    private val journal = root.resolve("listening.json")
    private val transfer = root.resolve("transfer.json")
    private val song = Song("local", "1", "曲", path = root.resolve("song.wav").toString())

    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun offlineLookupSkipsInvalidPathsAndKeepsTheCatalogAuthoritative() {
        val file = Files.createFile(root.resolve("current.wav")).toString()
        val moved = song.copy(title = "新标题", path = file)
        val missing = song.copy(id = "missing", path = file)
        val entries = listOf(Entry(moved, "a", 0, 0, false), Entry(missing, "b", 0, 0, true))
        path.atomicWrite(Catalog(CollectionState(), entries).json().toString().toByteArray())
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            assertNull(library.offline(song.copy(id = "broken", path = "bad\u0000file")))
            assertNull(library.offline(song.copy(id = "absent", path = null)))
            assertNull(library.offline(missing))
            assertEquals(file, library.offline(song))
            assertEquals(file, library.offline(song.copy(id = "dropped", path = file)))
            assertNull(library.offline(song.copy(accountId = "different", path = null)))
        }
    }

    @Test fun oneInvalidDownloadPathDoesNotBlockTheRestOfLibraryStartup() {
        val file = Files.createFile(root.resolve("good.wav")).toString()
        val remote = song.copy(sourceId = "test", path = null)
        fun complete(track: Song, location: String) = Task(
            Download(uuid(), track, DownloadStatus.COMPLETE, file = location), Selection(), root.toString(), exportable = true,
        )
        val tasks = listOf(complete(remote, "bad\u0000file"), complete(remote.copy(id = "good"), file))
        val view = CollectionState(favorites = listOf(song))
        path.atomicWrite(Catalog(view, tasks = tasks).json().toString().toByteArray())
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            assertEquals(listOf(song), library.state.value.favorites)
            val downloads = library.state.value.downloads
            assertEquals(listOf(DownloadStatus.FAILED, DownloadStatus.COMPLETE), downloads.map { it.status })
            assertNull(downloads.first().file)
            assertNotNull(downloads.first().error)
            assertNull(library.offline(remote))
            assertEquals(file, library.offline(remote.copy(id = "good")))
        }
    }

    @Test fun identicalSongsShareStorageButConflictingMetadataIsPreserved() {
        val original = song.copy(artist = "歌手", album = "专辑")
        val edited = original.copy(title = "新标题")
        val other = original.copy(id = "2", path = "second.wav")
        val list = Playlist(java.util.UUID.randomUUID().toString(), "列表", listOf(original, other))
        val state = CollectionState(favorites = listOf(original), history = listOf(edited), playlists = listOf(list))
        Files.writeString(path, Catalog(state).json().toString())
        val loaded = readCatalog(path).view
        val rows = loaded.playlists.single().songs
        assertSame(loaded.favorites.single(), rows.first())
        assertEquals(edited, loaded.history.single())
        assertEquals(other, rows.last())
        assertSame(rows.first().artist, rows.last().artist)
    }

    @Test fun cancelledScanDiscardsAnAlreadyVisiblePreview() = runBlocking<Unit> {
        val music = Files.createDirectory(root.resolve("music"))
        val rows = List(128) { i ->
            val file = Files.createFile(music.resolve("$i.wav"))
            Entry(song.copy(id = "$i", path = file.toString(), albumArtist = "artist"), "digest-$i", 0,
                Files.getLastModifiedTime(file).toMillis(), missing = true)
        }
        path.atomicWrite(Catalog(CollectionState(), entries = rows).json().toString().toByteArray())
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            assertTrue(library.state.value.local.isEmpty())
            val scan = launch(start = CoroutineStart.LAZY) { library.scan(listOf(music.toString())) }
            // Cancel synchronously when the first batch becomes visible, before the commit.
            val observer = launch(Dispatchers.Unconfined) {
                library.state.first { it.scanning && it.local.isNotEmpty() }
                scan.cancel()
            }
            scan.join()
            observer.cancelAndJoin()
            assertTrue(scan.isCancelled)
            assertFalse(library.state.value.scanning)
            assertTrue(library.snapshots.value.entries.all { it.missing })
            assertTrue(library.state.value.local.isEmpty())
        }
    }

    @Test fun journalCleanupFailureCannotUndoACommittedEdit() = runBlocking<Unit> {
        val failures = mutableListOf<String>()
        DesktopLibrary(root, root, { name, cause -> if (cause != null) failures.add(name) }) { _, _, _ ->
            error("offline")
        }.use { library ->
            library.favorite(song, true)
            Files.createFile(Files.createDirectory(journal).resolve("busy"))
            transfer.atomicWrite(transferJournal(emptyMap()))
            library.favorite(song, false)
            assertTrue(library.state.value.favorites.isEmpty())
            assertTrue(readCatalog(path).view.favorites.isEmpty())
            assertTrue(Files.notExists(transfer))
            assertEquals(listOf("library.listening.cleanup.failed"), failures)
        }
    }

    @Test fun interruptedCleanupCannotRestoreClearedEvents() = runBlocking<Unit> {
        val before = listeningJournal(listOf(ListeningEvent("old", song, 10, 20_000, 180_000)))
        journal.atomicWrite(before)
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use {
            assertEquals(1, it.snapshots.value.events.size)
            it.clearListening()
            assertTrue(it.snapshots.value.events.isEmpty())
        }
        // Recreate the disk state between replacing catalog.json and deleting the journal.
        journal.atomicWrite(before)
        assertTrue(loadLibraryFiles(path, journal).events.isEmpty())
    }

    @Test fun clearingHistoryRejectsOldJournalsAndAcceptsNewCheckpoints() = runBlocking<Unit> {
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            library.played(song)
            val previous = readCatalog(path).generation
            assertTrue(previous.isNotEmpty())
            library.clearHistory()
            val current = readCatalog(path).generation
            assertNotEquals(previous, current)
            val event = ListeningEvent("event", song, 10, 20_000, 180_000)
            journal.atomicWrite(listeningJournal(listOf(event), previous))
            assertTrue(loadLibraryFiles(path, journal).events.isEmpty())
            val fresh = event.copy(id = "new", startedAt = System.currentTimeMillis() + 1)
            journal.atomicWrite(listeningJournal(listOf(fresh), current))
            assertEquals(listOf(fresh), loadLibraryFiles(path, journal).events)
        }
    }

    @Test fun repeatedPlaybackSkipsUnchangedHistoryButUpdatesMetadataAndOrder() = runBlocking<Unit> {
        val others = List(1_000) { song.copy(id = "other-$it") }
        path.writeCatalog(Catalog(CollectionState(history = others)))
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            library.played(song)
            val first = readCatalog(path)
            assertEquals(listOf(song) + others.take(999), first.view.history)
            repeat(12) { library.played(song.copy()) }
            assertEquals(first.generation, readCatalog(path).generation)
            val edited = song.copy(title = "更新后的标题")
            library.played(edited)
            val updated = readCatalog(path)
            assertNotEquals(first.generation, updated.generation)
            assertEquals(listOf(edited) + others.take(999), updated.view.history)
            library.played(others[812])
            assertEquals(listOf(others[812], edited, others.first()), library.state.value.history.take(3))
        }
        val saved = readCatalog(path).view.history
        assertEquals(1_000, saved.size)
        assertEquals(1_000, saved.distinctBy { it.key }.size)
        assertEquals(others[812], saved.first())
    }

    @Test fun clearingRecentsPreservesBothListeningReportsAndTheSyncWatermark() = runBlocking<Unit> {
        val local = ListeningEvent("local", song, 100, 20_000, 180_000)
        val remote = local.copy(id = "other", track = song.copy(id = "other"), device = "phone", deviceName = "手机")
        val catalog = Catalog(CollectionState(history = listOf(song)), events = listOf(local),
            remote = listOf(remote), clearedAt = 10)
        Files.writeString(path, catalog.json().toString())
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            assertEquals(listOf(song), library.state.value.history)
            library.clearHistory()
            assertTrue(library.state.value.history.isEmpty())
            assertEquals(listOf(local), library.snapshots.value.events)
            assertEquals(listOf(remote), library.snapshots.value.remote)
            assertEquals(10L, library.snapshots.value.clearedAt)
        }
        val restarted = readCatalog(path)
        assertEquals(listOf(local), restarted.events)
        assertEquals(listOf(remote), restarted.remote)
        assertTrue(restarted.projection().history.isEmpty())
    }

    @Test fun onlyProgressForTheCurrentSaveCanResumeAnInterruptedDownload() {
        val job = Download(uuid(), song.copy(sourceId = "source", path = null), DownloadStatus.RUNNING, bytes = 20, total = 100)
        val catalog = Catalog(CollectionState(), tasks = listOf(Task(job, Selection(), root.toString())), generation = uuid())
        path.atomicWrite(catalog.json().toString().toByteArray())
        val samples = mapOf(job.id to TransferSample(64, 100))
        fun restoredBytes() = loadLibraryFiles(path, journal, transfer).tasks.single().job.bytes
        transfer.atomicWrite(transferJournal(samples, uuid()))
        assertEquals(20L, restoredBytes())
        transfer.atomicWrite(transferJournal(samples, catalog.generation))
        assertEquals(64L, restoredBytes())
    }

    @Test fun failedCatalogWritePreservesThePreviousCheckpoint() = runBlocking<Unit> {
        val event = ListeningEvent("event", song, 10, 20_000, 180_000)
        journal.atomicWrite(listeningJournal(listOf(event)))
        DesktopLibrary(root, root) { _, _, _ -> error("offline") }.use { library ->
            Files.createDirectory(path)
            assertFailsWith<java.io.IOException> { library.clearListening() }
            assertEquals(listOf(event), library.snapshots.value.events)
            assertEquals(listOf(event), parseListeningJournal(Files.readAllBytes(journal)))
            Files.delete(path)
        }
        assertEquals(listOf(event), readCatalog(path).events)
    }

    @Test fun staleProgressCannotOverwritePublishedFileSize() {
        val file = Files.write(root.resolve("song.wav"), ByteArray(100))
        val id = uuid()
        val job = Download(id, song.copy(sourceId = "source", path = null), DownloadStatus.COMPLETE,
            bytes = 100, total = 100, file = file.toString())
        val catalog = Catalog(CollectionState(), tasks = listOf(Task(job, Selection(), root.toString(), exportable = true)))
        path.atomicWrite(catalog.json().toString().toByteArray())
        transfer.atomicWrite(transferJournal(mapOf(id to TransferSample(42, 80))))
        val restarted = loadLibraryFiles(path, journal, transfer).tasks.single().job
        assertEquals(DownloadStatus.COMPLETE, restarted.status)
        assertEquals(Files.size(file), restarted.bytes)
        assertEquals(Files.size(file), restarted.total)
    }
}

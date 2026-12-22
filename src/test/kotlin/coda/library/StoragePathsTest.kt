// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import coda.online.MediaCache
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class StoragePathsTest {
    private val temp = Files.createTempDirectory("coda-storage-")
    private val data = Files.createDirectory(temp.resolve("profile"))
    private val parent = Files.createDirectory(temp.resolve("我的 音乐"))
    private val all = StorageArea.entries.toSet()
    private val art = "1".repeat(64) + ".jpg"
    private val lyric = "auto-offset-" + "2".repeat(32) + ".json"
    private val spool = uuid().lowercase() + ".spool"

    @AfterTest fun clear() { temp.toFile().deleteRecursively() }

    private fun file(directory: Path, name: String, size: Int): Path {
        Files.createDirectories(directory)
        return Files.write(directory.resolve(name),ByteArray(size))
    }

    @Test fun onePickUsesDedicatedChildrenAndAppliesOnlyOnRestart() {
        val paths = StoragePaths(data)
        assertTrue(paths.locations().values.none { it.fallback || it.pending })
        paths.select(all,parent)
        val pending = paths.locations()
        for ((area,entry) in pending) {
            assertEquals(area.defaultPath(data),paths.current(area))
            assertEquals(parent,entry.preferred.parent)
            assertTrue(entry.pending)
        }
        assertEquals(all.size,pending.values.map { it.preferred }.distinct().size)
        assertEquals(all.size,Files.list(parent).use { it.count().toInt() })
        val after = StoragePaths(data)
        assertFalse(after.invalid)
        for ((area,entry) in after.locations()) {
            assertFalse(entry.pending || entry.fallback)
            assertEquals(pending.getValue(area).preferred,entry.path)
            assertNotNull(entry.available)
        }
        after.select(setOf(StorageArea.Covers),null)
        assertTrue(after.locations().getValue(StorageArea.Covers).pending)
        after.select(setOf(StorageArea.Covers),parent)
        assertTrue(after.locations().values.none { it.pending })
        assertEquals(4,after.folders.size)
        after.select(setOf(StorageArea.Lyrics),null)
        val reset = StoragePaths(data)
        assertEquals(data.resolve("lyrics"),reset.current(StorageArea.Lyrics))
        assertEquals(after.offlineId,reset.offlineId)
        assertEquals(after.current(StorageArea.Media),reset.current(StorageArea.Media))
    }

    @Test fun installTreeAndManagedFilesAreNotSelectableAsUserDestinations() = runBlocking<Unit> {
        val install = Files.createDirectory(temp.resolve("Coda"))
        val internal = Files.createDirectory(install.resolve("app"))
        val paths = StoragePaths(data,install)
        assertFailsWith<IllegalArgumentException> { paths.select(all,install) }
        assertFailsWith<IllegalArgumentException> { paths.select(all,internal) }
        assertTrue(paths.folders.isEmpty())
        paths.select(all,parent)
        val root = Files.createDirectory(data.resolve("library"))
        DesktopLibrary(root,temp,null,paths) { _,_,_ -> error("offline") }.use { library ->
            library.downloadDir(parent.toString())
            assertFailsWith<IllegalArgumentException> { library.downloadDir(internal.resolve("export").toString()) }
            assertFalse(Files.exists(internal.resolve("export")))
            for (location in paths.locations().values) {
                assertFailsWith<IllegalArgumentException> { library.downloadDir(location.default.toString()) }
                assertFailsWith<IllegalArgumentException> { library.downloadDir(location.preferred.toString()) }
            }
            assertEquals(parent.toString(),library.state.value.downloadDir)
        }
    }

    @Test fun undoRestoresTheOriginalMarkerEvenWhenThePreferredDiskIsAbsent() {
        val area = StorageArea.Offline
        StoragePaths(data).select(setOf(area),parent)
        val original = StoragePaths(data)
        val parked = Files.move(parent,temp.resolve("parked"))
        val fallback = StoragePaths(data)
        assertTrue(fallback.locations().getValue(area).fallback)
        val next = Files.createDirectory(temp.resolve("second"))
        fallback.select(all,next)
        assertTrue(fallback.locations().getValue(area).pending)
        fallback.undo(area)
        val restored = fallback.locations().getValue(area)
        assertTrue(restored.fallback)
        assertEquals(original.current(area),restored.preferred)
        assertFalse(Files.exists(parent))
        Files.move(parked,parent)
        val restarted = StoragePaths(data)
        assertEquals(original.offlineId,restarted.offlineId)
        assertEquals(next,restarted.current(StorageArea.Media).parent)
    }

    @Test fun scanningAndClearingAcrossOldAndNewLocationsNeverTouchesUserOrActiveFiles() = runBlocking<Unit> {
        val user = file(parent,art,2048)
        val userLyrics = file(parent,lyric,2048)
        val userMusic = file(parent,spool,2048)
        StoragePaths(data).select(all,parent)
        val first = StoragePaths(data)
        val externalCovers = first.current(StorageArea.Covers)
        val online = file(externalCovers,art,11)
        val local = file(externalCovers.resolve("local"),art,12)
        val unrecognized = file(externalCovers,"user-$art",800)
        val nested = file(externalCovers.resolve("other"),art,800)
        val text = file(first.current(StorageArea.Lyrics),lyric,15)
        val index = file(first.current(StorageArea.Lyrics).resolve("amll"),"raw-lyrics-index.jsonl",22)
        val stale = file(first.current(StorageArea.Media),spool,35)
        val privateFile = file(first.current(StorageArea.Offline),uuid() + ".media",61)
        val pinned = file(data.resolve("lyrics"),"chosen-example.json",45)
        val offlineCover = file(data.resolve("pictures"),"offline-$art",30)
        val defaultArt = file(data.resolve("library/covers"),art,5)
        val directory = Files.createDirectory(temp.resolve("next"))
        first.select(setOf(StorageArea.Media,StorageArea.Covers),directory)
        val current = StoragePaths(data)
        assertTrue(current.localCover(local))
        assertFalse(current.localCover(user))
        assertFalse(current.localCover(online))
        val active = file(current.current(StorageArea.Media),spool,80)
        val currentArt = file(current.current(StorageArea.Covers),art,25)
        val stats = storageSnapshot(data,10,current)
        assertFalse(stats.partial)
        assertEquals(115L,stats.bytes(StorageArea.Media))
        assertEquals(45L,stats.cleanable(StorageArea.Media))
        assertEquals(83L,stats.bytes(StorageArea.Covers))
        assertEquals(53L,stats.cleanable(StorageArea.Covers))
        assertEquals(82L,stats.bytes(StorageArea.Lyrics))
        assertEquals(37L,stats.cleanable(StorageArea.Lyrics))
        assertEquals(61L,stats.bytes(StorageArea.Offline))
        assertEquals(0L,stats.cleanable(StorageArea.Offline))
        assertFails { current.clearGenerated(StorageArea.Offline) }
        for (area in all - StorageArea.Offline) current.clearGenerated(area)
        assertTrue(listOf(user,userMusic,userLyrics,active,pinned,unrecognized,nested,privateFile,offlineCover,defaultArt)
            .all { Files.isRegularFile(it) })
        assertTrue(listOf(local,online,text,index,stale,currentArt).none { Files.exists(it) })
        MediaCache(active.parent.toFile(),current.managed(StorageArea.Media)).use { assertFalse(Files.exists(active)) }
        assertTrue(Files.isRegularFile(userMusic))
    }

    @Test fun unavailableDiskFallsBackAndACollidingDirectoryIsNeverClaimed() = runBlocking<Unit> {
        StoragePaths(data).select(all,parent)
        val first = StoragePaths(data)
        val dir = first.current(StorageArea.Covers)
        val parked = Files.move(dir,temp.resolve("parked"))
        val unrelated = file(dir,art,200)
        val missing = StoragePaths(data)
        assertEquals(data.resolve("pictures"),missing.current(StorageArea.Covers))
        assertTrue(missing.locations().getValue(StorageArea.Covers).fallback)
        assertFalse(missing.locations().getValue(StorageArea.Media).fallback)
        assertTrue(storageSnapshot(data,0,missing).partial)
        missing.clearGenerated(StorageArea.Covers)
        assertTrue(Files.isRegularFile(unrelated))
        Files.move(dir,temp.resolve("unrelated"))
        Files.move(parked,dir)
        assertEquals(dir,StoragePaths(data).current(StorageArea.Covers))
    }

    @Test fun refuseLinksEvenAfterSelectionAndDoNotPublishInvalidEdits() = runBlocking<Unit> {
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val paths = StoragePaths(data)
        assertFails { paths.select(all,data) }
        assertFails { paths.select(all,Path.of("relative")) }
        assertFails { paths.select(all,Files.createSymbolicLink(temp.resolve("link"),parent)) }
        assertFails { paths.select(all,file(parent,"file",1)) }
        assertTrue(paths.folders.isEmpty())
        paths.select(all,parent)
        val dir = paths.locations().getValue(StorageArea.Covers).preferred
        assertFails { paths.select(all,dir) }
        val kept = file(parent,art,234)
        val live = StoragePaths(data)
        val local = Files.createSymbolicLink(dir.resolve("local"),parent)
        assertTrue(storageSnapshot(data,0,live).partial)
        assertFalse(live.localCover(local.resolve(art)))
        assertFails { live.clearGenerated(StorageArea.Covers) }
        assertTrue(Files.isRegularFile(kept))
        Files.delete(local)
        Files.move(dir,temp.resolve("moved"))
        Files.createSymbolicLink(dir,parent)
        live.clearGenerated(StorageArea.Covers)
        assertTrue(Files.isRegularFile(kept))
        assertTrue(StoragePaths(data).locations().getValue(StorageArea.Covers).fallback)
    }

    @Test fun changingTheOfflineLocationDoesNotDetachPreviousJobsOrTrustAnotherDisk() = runBlocking<Unit> {
        val root = Files.createDirectories(data.resolve("library"))
        val area = StorageArea.Offline
        StoragePaths(data).select(setOf(area),parent)
        val first = StoragePaths(data)
        val folder = first.current(area)
        fun task(songId: String, directory: Path, storageId: String?): Task {
            val id = uuid()
            val path = file(directory,"$id.media",12)
            val job = Download(id,Song("music",songId,"track"),DownloadStatus.COMPLETE,file = path.toString())
            return Task(job,Selection(),temp.toString(),storageId = storageId)
        }
        val old = task("old",root.resolve("offline"),null)
        val moved = task("moved",folder,first.offlineId)
        val untrusted = task("outside",temp,first.offlineId)
        val row = Catalog(CollectionState(),tasks = listOf(old,moved,untrusted))
        Files.writeString(root.resolve("catalog.json"),row.json().toString())
        first.select(setOf(area),null)
        fun open() = DesktopLibrary(root,temp,null,StoragePaths(data)) { _,_,_ -> error("no network") }
        open().use { library ->
            assertEquals(old.job.file,library.offline(old.job.song))
            assertEquals(moved.job.file,library.offline(moved.job.song))
            assertNull(library.offline(untrusted.job.song))
            assertTrue(library.state.value.downloads.all { it.file == null })
            assertFails { library.deleteDownload(untrusted.job.id,true) }
            assertTrue(Files.exists(Path.of(untrusted.job.file!!)))
            val backup = temp.resolve("backup.json")
            library.backup(backup.toString())
            assertFalse(Files.readString(backup).contains(first.offlineId!!))
            assertFalse(Files.readString(backup).contains("Coda-Offline-"))
        }
        val removed = Files.move(parent,temp.resolve("removed"))
        open().use { library ->
            assertNull(library.offline(moved.job.song))
            assertFailsWith<OfflineStorageUnavailable> { library.download(moved.job.song) }
            assertEquals(DownloadStatus.COMPLETE,library.state.value.downloads.single { it.id == moved.job.id }.status)
            assertFails { library.deleteDownload(moved.job.id,true) }
        }
        Files.move(removed,parent)
        open().use { library -> assertEquals(moved.job.file,library.offline(moved.job.song)) }
        Files.delete(Path.of(moved.job.file!!))
        open().use { library ->
            val missing = library.state.value.downloads.single { it.id == moved.job.id }
            assertEquals(DownloadStatus.FAILED,missing.status)
            assertEquals("下载文件已移走",missing.error)
            val result = library.enqueueDownloads(listOf(moved.job.song to Selection()),false)
            assertEquals(1,result.added)
        }
    }

    @Test fun missingVolumeIsReportedWithoutResolvingOrDeferringForMeteredNetwork() = runBlocking<Unit> {
        val root = Files.createDirectories(data.resolve("library"))
        StoragePaths(data).select(setOf(StorageArea.Offline),parent)
        val live = StoragePaths(data)
        val song = Song("music","test","track")
        var calls = 0
        DesktopLibrary(root,temp,null,live) { _,_,_ -> calls++; error("unexpected resolver") }.use { library ->
            val detached = Files.move(parent,temp.resolve("detached"))
            var checks = 0
            library.connectionCost = { ++checks > 1 }
            library.download(song,waitForUnmetered = true)
            val failed = withTimeout(5000) {
                library.state.first { it.downloads.single().status == DownloadStatus.FAILED }.downloads.single()
            }
            assertEquals(OfflineStorageUnavailable().message,failed.error)
            assertEquals(0,calls)
            assertEquals(1,checks)
            assertFalse(Files.exists(parent))
            Files.move(detached,parent)
            library.deleteDownload(failed.id,true)
            assertTrue(library.state.value.downloads.isEmpty())
        }
    }

    @Test fun corruptPathsAndUnrecognizedTaskIdsFailClosed() {
        val config = Files.writeString(data.resolve("storage-locations.json"),"invalid")
        val paths = StoragePaths(data)
        assertTrue(paths.invalid)
        assertEquals(data.resolve("stream"),paths.current(StorageArea.Media))
        assertFails { paths.select(all,parent) }
        assertEquals("invalid", Files.readString(config))
        val task = Task(Download(uuid(),Song("p","1","track"), DownloadStatus.QUEUED),
            Selection(),parent.toString(),storageId = "../other")
        assertFails { task.offlineDirectory(data.resolve("library"),paths,true) }
    }
}

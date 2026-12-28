// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import kotlinx.coroutines.runBlocking
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class CollectionSafetyTest {
    private val root = Files.createTempDirectory("CodaSafety")
    private val bin = Path.of("/usr/bin")
    private val music = Files.createDirectory(root.resolve("music"))
    private val backup = root.resolve("backup.json")
    private fun library(name: String) = DesktopLibrary(root.resolve(name), bin) { _, _, _ -> error("offline") }

    @AfterTest fun clear() { root.toFile().deleteRecursively() }

    private fun wav(file: Path, samples: Int = 4800): Path {
        val size = samples * 2
        return Files.write(file, ByteBuffer.allocate(size + 44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(size + 36).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(size)
        }.array())
    }

    private suspend fun makeBackup(file: Path): Song = library("source").use { source ->
        val track = source.scan(listOf(file.toString())).single()
        source.favorite(track, true)
        source.played(track)
        source.add(source.createPlaylist("测试"), listOf(track))
        source.backup(backup.toString())
        track
    }

    @Test fun previousCopyUsesTheReviewedContentsEvenAfterRestart() = runBlocking<Unit> {
        val original = Song("source", "1", "原有")
        val replacement = Song("source", "2", "替换")
        val source = BackupSource.File(backup.toString())
        library("source").use {
            it.favorite(replacement, true)
            it.backup(backup.toString())
        }
        library("target").use { store ->
            val api: Library = store
            api.favorite(original, true)
            val missing = assertFailsWith<IllegalStateException> { api.previewRestore(BackupSource.Previous) }
            assertEquals("还没有恢复前的副本", missing.message)
            api.restore(source, api.previewRestore(source))
        }
        library("target").use { store ->
            val api: Library = store
            val previous = BackupSource.Previous
            val preview = api.previewRestore(previous)
            assertEquals(replacement, api.state.value.favorites.single())
            api.restore(previous, preview)
            assertEquals(original, api.state.value.favorites.single())
            assertFailsWith<IllegalArgumentException> { api.restore(previous, preview) }
            assertEquals(original, api.state.value.favorites.single())
            api.restore(previous, api.previewRestore(previous))
            assertEquals(replacement, api.state.value.favorites.single())
        }
    }

    @Test fun portableRestoreUsesUniqueDigestAndCanUndoAllThreeLists() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffprobe"))) return@runBlocking
        val original = makeBackup(wav(music.resolve("a.wav")))
        assertFalse(Files.readString(backup).contains("a.wav"))
        val moved = Files.move(Path.of(original.path!!), music.resolve("b.wav"))
        library("target").use { store ->
            val local = store.scan(listOf(moved.toString())).single()
            assertNotEquals(original.key, local.key)
            val previous = Song("test", "other", "其他")
            store.favorite(previous, true)
            store.played(previous)
            store.add(store.createPlaylist("原有歌单"), listOf(previous))
            val preview = store.previewRestore(backup.toString())
            assertEquals(1, preview.matched)
            assertEquals(0, preview.unresolved)
            assertFailsWith<IllegalStateException> { store.previewRestore(BackupSource.Previous) }
            assertEquals(previous, store.state.value.favorites.single())
            store.restore(backup.toString(), preview)
            with(store.state.value) {
                assertEquals(local, favorites.single())
                assertEquals(local, history.single())
                assertEquals(local, playlists.single().songs.single())
            }
            val rollback = BackupSource.Previous
            store.restore(rollback, store.previewRestore(rollback))
            with(store.state.value) {
                assertEquals(previous, favorites.single())
                assertEquals(previous, history.single())
                assertEquals(previous, playlists.single().songs.single())
            }
        }
    }

    @Test fun legacyBackupNeverUsesEmbeddedPathsOrSilentlyDropsRows() = runBlocking<Unit> {
        val song = Song("local", uuid(), "怀旧", path = "/untrusted/path", cover = "/untrusted/art")
        val json = CollectionState(favorites = listOf(song)).collection()
        Files.writeString(backup, json.toString())
        library("target").use { store ->
            val before = Song("test", "first", "旧收藏")
            store.favorite(before, true)
            val preview = store.previewRestore(backup.toString())
            assertEquals(1, preview.unresolved)
            assertFailsWith<IllegalArgumentException> { store.restore(backup.toString()) }
            assertEquals(before, store.state.value.favorites.single())
            store.restore(backup.toString(), preview)
            val kept = store.state.value.favorites.single()
            assertEquals(song.key, kept.key)
            assertNull(kept.cover)
            assertNull(kept.path)
            assertNull(store.offline(kept))
        }
    }

    @Test fun manualMatchUsesChosenFileAcrossListsAndMergesExistingTrack() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffprobe"))) return@runBlocking
        val pending = Song("local", uuid(), "旧备份")
        val saved = CollectionState(favorites = listOf(pending), history = listOf(pending),
            playlists = listOf(Playlist(uuid(), "精选", listOf(pending))))
        Files.writeString(backup, saved.collection().toString())
        val path = wav(music.resolve("file.wav")).toString()
        library("target").use { store ->
            store.restore(backup.toString(), store.previewRestore(backup.toString()))
            val local = store.scan(listOf(path)).single()
            store.favorite(local, true)
            store.linkLocal(pending, path)
            with(store.state.value) {
                assertEquals(local, favorites.single())
                assertEquals(local, history.single())
                assertEquals(local, playlists.single().songs.single())
            }
        }
        library("target").use { assertEquals(path, it.state.value.favorites.single().path) }
    }

    @Test fun ambiguousDigestStaysPendingAcrossRestartThenRebindsAfterRescan() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffprobe"))) return@runBlocking
        val first = wav(music.resolve("one.wav"))
        val original = makeBackup(first)
        val duplicate = Files.copy(first, music.resolve("two.wav"))
        library("target").use { store ->
            store.scan(listOf(music.toString()))
            val preview = store.previewRestore(backup.toString())
            assertEquals(1, preview.unresolved)
            store.restore(backup.toString(), preview)
            assertNull(store.state.value.history.single().path)
        }
        Files.delete(duplicate)
        library("target").use { store ->
            assertNull(store.state.value.favorites.single().path)
            val bound = store.scan().single()
            assertNotEquals(original.key, bound.key)
            assertEquals(first.toString(), bound.path)
            with(store.state.value) {
                assertEquals(bound, favorites.single())
                assertEquals(bound, history.single())
                assertEquals(bound, playlists.single().songs.single())
            }
            assertTrue(store.snapshots.value.pendingDigests.isEmpty())
        }
    }

    @Test fun staleConfirmationAndFailedSafetyCopyLeaveCurrentCatalogIntact() = runBlocking<Unit> {
        val song = Song("test", "1", "原有")
        library("target").use { store ->
            store.backup(backup.toString())
            val old = store.previewRestore(backup.toString())
            store.favorite(song, true)
            assertFailsWith<IllegalArgumentException> { store.restore(backup.toString(), old) }
            val next = store.previewRestore(backup.toString())
            Files.writeString(backup, CollectionState(history = listOf(song)).collection().toString())
            assertFailsWith<IllegalArgumentException> { store.restore(backup.toString(), next) }
            Files.createDirectory(root.resolve("target/before-restore.json"))
            assertFailsWith<java.io.IOException> { store.restore(backup.toString(), store.previewRestore(backup.toString())) }
            assertEquals(listOf(song), store.state.value.favorites)
        }
        library("target").use { assertEquals(listOf(song), it.state.value.favorites) }
    }

    @Test fun renameWithReplacementSwapAndInPlaceEditPreserveReferences() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffprobe"))) return@runBlocking
        val a = wav(music.resolve("A.wav"))
        val b = music.resolve("B.wav")
        library("target").use { store ->
            val first = store.scan(listOf(music.toString())).single()
            store.add(store.createPlaylist("当前"), listOf(first))
            store.favorite(first, true)
            store.updateLocal(first, title = "已编辑")
            Files.move(a, b)
            wav(a, 9600)
            val second = store.scan().single { it.path == a.toString() }
            assertNotEquals(first.key, second.key)
            val saved = store.state.value.favorites.single()
            assertEquals("已编辑", saved.title)
            assertEquals(b.toString(), saved.path)
            assertEquals(first.durationMs, saved.durationMs)
            assertEquals(saved, store.state.value.playlists.single().songs.single())
            val tmp = Files.move(a, root.resolve("move"))
            Files.move(b, a)
            Files.move(tmp, b)
            val swapped = store.scan().associateBy { it.key }
            assertEquals(b.toString(), swapped.getValue(second.key).path)
            assertEquals(a.toString(), swapped.getValue(first.key).path)
            wav(a, 14400)
            assertEquals(first.key, store.scan(listOf(a.toString())).single().key)
            assertEquals("已编辑", store.state.value.favorites.single().title)
        }
    }

    @Test fun displacedSongCanReturnAfterRestoreWithAnotherSongInItsOldPlace() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffprobe"))) return@runBlocking
        val a = wav(music.resolve("A.wav"))
        val b = wav(music.resolve("B.wav"), 7200)
        library("target").use { store ->
            val original = store.scan(listOf(music.toString())).single { it.path == a.toString() }
            store.favorite(original, true)
            store.backup(backup.toString())
            val outside = Files.move(a, root.resolve("elsewhere.wav"))
            Files.move(b, a)
            assertNotEquals(original.key, store.scan().single().key)
            val preview = store.previewRestore(backup.toString())
            assertEquals(1, preview.unresolved)
            store.restore(backup.toString(), preview)
            store.scan()
            assertNull(store.state.value.favorites.single().path)
            val returned = Files.move(outside, music.resolve("C.wav"))
            store.scan()
            val linked = store.state.value.favorites.single()
            assertEquals(original.key, linked.key)
            assertEquals(returned.toString(), linked.path)
        }
    }

    @Test fun oneNewFileChecksOnlyRelevantOldPathsAndDoesNotStealLiveCopies() {
        val old = (1..1000).associate { index ->
            val path = music.resolve("$index.wav")
            path to Entry(Song("local", "$index", "旧歌", path = path.toString()), "digest$index", 0, 0, false)
        }
        val target = root.resolve("new.wav")
        val new = old.values.first().copy(digest = "new")
        assertTrue(matchMoves(mapOf(target to new), old) { error("unrelated path $it") }.isEmpty())
        val changes = mapOf(target to new.copy(digest = "digest7"))
        val visited = mutableListOf<Path>()
        assertTrue(matchMoves(changes, old) { visited.add(it); false }.isEmpty())
        assertEquals(listOf(music.resolve("7.wav")), visited)
        assertEquals("7", matchMoves(changes, old) { true }.getValue(target).song.id)
    }

    @Test fun retryingAnUnavailableDirectoryKeepsTheOriginalWatchList() = runBlocking<Unit> {
        val subfolder = music.resolve("album")
        library("target").use { store ->
            store.scanReport(listOf(music.toString()))
            val initial = store.state.value.folders
            assertEquals(listOf(music.toString()), initial)
            val failed = store.retryScan(listOf(subfolder.toString()))
            assertEquals(1, failed.failures.size)
            Files.createDirectory(subfolder)
            val retry = store.retryScan(failed.failures.map { it.path })
            assertTrue(retry.failures.isEmpty())
            assertEquals(initial, store.state.value.folders)
        }
    }

    @Test fun scanCountsOnlyThisImportAndRetryUsesOriginalFailedPaths() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffprobe"))) return@runBlocking
        val first = wav(music.resolve("a.wav"))
        val broken = Files.writeString(music.resolve("b.wav"), "broken")
        val other = Files.writeString(music.resolve("skip.txt"), "other")
        library("target").use { store ->
            val paths = listOf(first, broken, other).map { it.toString() }
            val report = store.scanReport(paths)
            assertEquals(1, report.added)
            assertEquals(1, report.skipped)
            assertEquals(listOf(broken.toString()), report.failures.map { it.path })
            assertContains(report.failures.single().reason, "音频")
            assertNull(store.state.value.scanWarning)
            val retry = store.scanReport(report.failures.map { it.path })
            assertTrue(retry.songs.isEmpty())
            assertEquals(0, retry.added)
            wav(broken, 7200)
            assertEquals(1, store.scanReport(retry.failures.map { it.path }).added)
            assertEquals(3, store.scanReport(paths).skipped)
            assertEquals(2, store.state.value.local.size)
        }
    }

    @Test fun bulkFavoritesMatchSequentialOrderAndPlaylistChangesAreAtomic() = runBlocking<Unit> {
        val songs = List(100) { Song("test", "$it", "歌曲$it") }
        val last = songs[15].copy(title = "最新")
        val input = songs + last
        library("target").use { store ->
            store.favorite(input, true)
            assertEquals(listOf(last) + songs.asReversed().filterNot { it.key == last.key }, store.state.value.favorites)
            store.favorite(songs.drop(2), false)
            assertEquals(songs.take(2).asReversed(), store.state.value.favorites)
            val id = store.createPlaylist("播放列表")
            store.add(id, songs)
            store.remove(id, songs.drop(2))
            assertEquals(songs.take(2), store.state.value.playlists.single().songs)
            assertFailsWith<IllegalArgumentException> { store.remove("deleted", songs) }
            assertEquals(songs.take(2), store.state.value.playlists.single().songs)
        }
        library("target").use { assertEquals(songs.take(2), it.state.value.playlists.single().songs) }
    }

    @Test fun pathlessLibraryRowsDoNotAbortScanOrFolderRemoval() = runBlocking<Unit> {
        val pending = Entry(Song("local", "pending", "待匹配"), "pending", 1, 1, missing = false)
        val keptPath = music.resolve("kept.wav")
        val kept = Entry(Song("local", "kept", "留下", path = keptPath.toString()), "kept", 1, 1, missing = false)
        val folder = music.toString()
        val catalog = Catalog(CollectionState(downloadDir = root.toString(), folders = listOf(folder)), listOf(pending, kept))
        val home = root.resolve("pathless")
        Files.createDirectories(home)
        Files.writeString(home.resolve("catalog.json"), catalog.json().toString())
        DesktopLibrary(home, bin) { _, _, _ -> error("offline") }.use { store ->
            store.scan()
            assertEquals(setOf("pending", "kept"), store.snapshots.value.entries.map { it.song.id }.toSet())
            store.removeFolder(folder)
            assertEquals(listOf("pending"), store.snapshots.value.entries.map { it.song.id })
            assertTrue(store.state.value.folders.isEmpty())
            val unmatched = store.snapshots.value.entries.single().song
            val failure = assertFailsWith<IllegalStateException> { store.updateLocal(unmatched, title = "改名") }
            assertEquals("本地歌曲不存在或已变更", failure.message)
        }
    }

    @Test fun matchMovesIgnoresLibraryRowsWithoutALocalPath() {
        val pending = Entry(Song("local", "pending", "待匹配"), "digest", 0, 0, missing = true)
        val target = root.resolve("new.wav")
        val fresh = Entry(Song("local", "fresh", "新歌", path = target.toString()), "digest", 0, 0, false)
        assertTrue(matchMoves(mapOf(target to fresh), emptyMap(), listOf(pending)) { error("pathless row $it") }.isEmpty())
    }
}

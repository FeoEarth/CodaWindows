// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Resolver
import coda.ui.storageSize
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class StorageTest {
    private val folder = Files.createTempDirectory("coda-storage")
    private val root = Files.createDirectory(folder.resolve("data"))
    private val generated = "f".repeat(64) + ".jpg"
    private val lyric = "auto-offset-" + "7".repeat(32) + ".json"

    private fun file(path: String, bytes: Int): Path {
        val target = root.resolve(path)
        Files.createDirectories(target.parent)
        return Files.write(target,ByteArray(bytes))
    }

    @AfterTest fun close() { folder.toFile().deleteRecursively() }

    @Test fun sizesSeparateDiskUsageApplicationDataAndRemovableFiles() = runBlocking<Unit> {
        file("stream/live.spool",100)
        file("stream/idle.spool",50)
        file("pictures/$generated",20)
        val offline = file("pictures/offline-$generated",40)
        val custom = file("library/covers/user-example.jpg",41)
        file("library/covers/$generated",2)
        file("lyrics/$lyric",21)
        val pinned = file("lyrics/chosen-song.json",4)
        val imported = file("lyrics/auto-custom.json",5)
        val download = file("library/offline/song.media",250)
        file("library/catalog.json",13)
        Files.write(folder.resolve("elsewhere.flac"),ByteArray(1000))
        val stats = storageSnapshot(root,50)
        assertFalse(stats.partial)
        assertEquals(546L,stats.dataBytes)
        assertEquals(150L,stats.bytes(StorageArea.Media))
        assertEquals(50L,stats.cleanable(StorageArea.Media))
        assertEquals(103L,stats.bytes(StorageArea.Covers))
        assertEquals(22L,stats.cleanable(StorageArea.Covers))
        assertEquals(30L,stats.bytes(StorageArea.Lyrics))
        assertEquals(21L,stats.cleanable(StorageArea.Lyrics))
        assertEquals(250L,stats.bytes(StorageArea.Offline))
        assertEquals(0L,stats.cleanable(StorageArea.Offline))
        GeneratedAsset.Cover.clear(root.resolve("pictures"))
        GeneratedAsset.Cover.clear(root.resolve("library/covers"))
        GeneratedAsset.Lyrics.clear(root.resolve("lyrics"))
        val after = storageSnapshot(root,0)
        assertEquals(503L,after.dataBytes)
        assertTrue(listOf(offline,custom,pinned,imported,download).all { Files.isRegularFile(it) })
        assertTrue(StorageArea.entries.all { after.cleanable(it) == 0L })
    }

    @Test fun clearingGeneratedCoversAlonePreservesThePlaybackCache() = runBlocking<Unit> {
        val library = root.resolve("library")
        val generatedFile = file("library/covers/$generated",40)
        val custom = file("library/covers/user-cover.jpg",13)
        DesktopLibrary(library,folder,Resolver { _, _, _ -> error("no network") }).use { data ->
            var cleared = false
            data.clearMediaCache = { cleared = true }
            data.clearGeneratedCovers()
            assertFalse(cleared)
            assertTrue(Files.notExists(generatedFile))
            assertTrue(Files.isRegularFile(custom))
            data.clearCache()
            assertTrue(cleared)
        }
    }

    @Test fun neitherTheScanNorCleanupFollowsDirectoryOrFileLinks() = runBlocking<Unit> {
        org.junit.Assume.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val other = Files.createDirectory(folder.resolve("other"))
        val kept = Files.write(other.resolve(generated),ByteArray(1024))
        val pictures = Files.createSymbolicLink(root.resolve("pictures"),other)
        val covers = Files.createDirectories(root.resolve("library/covers"))
        val alias = Files.createSymbolicLink(covers.resolve(generated),kept)
        assertEquals(0L,storageSnapshot(root,0).dataBytes)
        assertFailsWith<IllegalArgumentException> { GeneratedAsset.Cover.clear(pictures) }
        GeneratedAsset.Cover.clear(covers)
        assertTrue(Files.isSymbolicLink(alias))
        assertEquals(1024L,Files.size(kept))
    }

    @Test fun capacityBarUsesDiskSpaceAndTinyFilesNeverRoundToZeroMiB() {
        assertEquals(.75f,DeviceCapacity(400,100).usedFraction)
        assertEquals(0f,DeviceCapacity(400,400).usedFraction)
        assertFails { DeviceCapacity(0,0) }
        assertFails { DeviceCapacity(10,12) }
        assertEquals("0 B",storageSize(0))
        assertEquals("320 B",storageSize(320))
        assertTrue(storageSize(4_096).endsWith("KiB"))
        assertTrue(storageSize(1_048_576).endsWith("MiB"))
        assertTrue(storageSize(3_221_225_472L).endsWith("GiB"))
    }
}

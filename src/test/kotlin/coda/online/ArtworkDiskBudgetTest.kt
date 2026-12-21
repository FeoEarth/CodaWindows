// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.*

class ArtworkDiskBudgetTest {
    private val directory = Files.createTempDirectory("artwork-budget").toFile()
    private fun file(id: Int) = directory.resolve(id.toString().padStart(64, '0') + ".jpg")
    @AfterTest fun remove() { directory.deleteRecursively() }

    @Test fun byteLimitEvictsOlderUnusedCoversBeforeHotOrActiveOnes() {
        for (i in 1..4) file(i).apply {
            writeBytes(ByteArray(25))
            assertTrue(setLastModified(1_700_000_000_000L + i * 10_000L))
        }
        val offline = directory.resolve("offline-" + file(2).name).apply { writeBytes(ByteArray(500)) }
        val other = directory.resolve("album.jpg").apply { writeBytes(ByteArray(500)) }
        val budget = ArtworkDiskBudget(directory, 100) { it != file(2).toPath() && it.toFile().delete() }
        val saved = file(1).lastModified()
        budget.hit(file(1).name)
        budget.write(file(5), ByteArray(24))
        assertTrue(file(1).exists() && file(2).exists() && file(4).exists() && file(5).exists())
        assertFalse(file(3).exists())
        assertEquals(saved, file(1).lastModified())
        assertEquals(500L, offline.length())
        assertEquals(500L, other.length())
        budget.write(file(6), ByteArray(50))
        assertTrue(file(2).exists() && file(5).exists() && file(6).exists())
        assertFalse(file(1).exists() || file(4).exists())
    }

    @Test fun concurrentWritersAreIncludedInTheByteBudget() {
        val budget = ArtworkDiskBudget(directory, 64 * 1024L)
        Executors.newFixedThreadPool(4).use { pool ->
            val jobs = List(64) { id -> pool.submit { budget.write(file(id), ByteArray(4096) { id.toByte() }) } }
            jobs.forEach { it.get() }
        }
        val survivors = (0..63).filter { file(it).exists() }
        assertTrue(survivors.size in 12..16)
        for (id in survivors) assertTrue(file(id).readBytes().all { it == id.toByte() })
    }

    @Test fun neverEvictsLinkedFilesOrFollowsASubstitutedDirectory() {
        val target = directory.resolve("keep").apply { writeBytes(ByteArray(512)) }
        try {
            Files.createSymbolicLink(file(1).toPath(), target.toPath())
        } catch (_: java.nio.file.FileSystemException) {
            return // Creating a symlink may require a Windows privilege.
        }
        try {
            val budget = ArtworkDiskBudget(directory, 32)
            budget.write(file(2), ByteArray(32))
            budget.write(file(3), ByteArray(32))
            assertTrue(Files.isSymbolicLink(file(1).toPath()))
            assertEquals(512L, target.length())
            val elsewhere = directory.resolve("elsewhere").apply { mkdir() }
            val link = directory.resolve("redirect").toPath()
            Files.createSymbolicLink(link, elsewhere.toPath())
            try {
                val keep = elsewhere.resolve(file(4).name).apply { writeBytes(ByteArray(32)) }
                assertFailsWith<IllegalArgumentException> { ArtworkDiskBudget(link.toFile(), 1).reserve() }
                assertTrue(keep.isFile)
            } finally { Files.deleteIfExists(link) }
        } finally { file(1).delete() }
    }
}

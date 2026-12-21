// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import coda.Diagnostics
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlin.test.*

class LyricLookupTest {
    @Test fun missingTimeoutAndProviderFailureAreDistinct() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("lyric-lookup").toFile()
        val log = Diagnostics(folder)
        try {
            val missing = lyricLookup<String?>(log,"match",8000) { null }
            assertTrue(missing.isSuccess)
            assertNull(missing.getOrThrow())
            val timeout = lyricLookup<Unit>(log,"match",10) { awaitCancellation() }
            assertIs<TimeoutCancellationException>(timeout.exceptionOrNull())
            val failure = IOException("private-lyric")
            assertIs<IOException>(lyricLookup<Unit>(log,"amll",8000) { throw failure }.exceptionOrNull())
            val rows = log.read()
            assertEquals(2,rows.size)
            assertTrue(rows.any { "lyrics.match.timeout" in it && "reason=timeout" in it })
            assertTrue(rows.any { "lyrics.amll.failed" in it })
            assertFalse(rows.any { "private-lyric" in it })
        } finally {
            log.close()
            folder.deleteRecursively()
        }
    }

    @Test fun cancellationFromTheCallerEscapesTheLookup() = runBlocking<Unit> {
        val cancelled = CancellationException("skip")
        assertFailsWith<CancellationException> {
            lyricLookup<Unit>(null,"match",8000) { throw cancelled }
        }
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(20) {
                lyricLookup<Unit>(null,"match",8000) { awaitCancellation() }
                fail("outer cancellation must not be converted into a failed source")
            }
        }
    }

    @Test fun releasePreservesRecentReadsAndDiskFallbackDuringNetworkBackoff() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("amll-fallback").toFile()
        try {
            val payload = """{"rawLyricFile":"a.ttml","metadata":[["musicName",["Song","Alias"]],["artists",["A","B"]],["ncmMusicId",["1"]],["qqMusicId",["two"]]]}"""
            val file = folder.resolve("raw-lyrics-index.jsonl")
            file.writeText(payload)
            val now = file.lastModified() + 90_000_000
            var calls = 0
            val storage = AmllStorage(folder, now = { now }) { _, _ -> calls++; null }
            val before = System.nanoTime()
            val first = assertNotNull(storage.index())
            assertEquals(2, calls)
            storage.releaseCached(before)
            assertSame(first, storage.index())
            storage.releaseCached()
            val next = assertNotNull(storage.index())
            assertNotSame(first, next)
            assertEquals(2, calls)
            assertEquals("A / B", next.direct(Track("two", "", "", "", sourceId = "qq", remoteKey = "two"))?.artist)
            assertEquals(1, next.search("Alias").size)
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test fun amllIndexParsesBeyondThirtyThousandEntriesAndReusesDiskCache() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("amll-index").toFile()
        try {
            val payload = buildString {
                for (i in 1..30_005) {
                    append("""{"rawLyricFile":"f$i.ttml","metadata":[["musicName",["Song $i"]],["ncmMusicId",["$i"]]]}""")
                    append('\n')
                }
            }.toByteArray()
            val direct = AmllIndex.parse(payload)
            assertEquals(30_005, direct.entries.size)
            assertNotNull(direct.direct(Track("1", "Song 1", "", "", sourceId = "netease", remoteKey = "1")))

            var calls = 0
            val now = System.currentTimeMillis() + 5_000L
            val storage = AmllStorage(folder, now = { now }) { _, _ ->
                calls++
                payload
            }
            assertEquals(30_005, assertNotNull(storage.index()).entries.size)
            val disk = AmllStorage(folder, now = { now }) { _, _ -> error("unexpected network call") }
            assertEquals(30_005, assertNotNull(disk.index()).entries.size)
            assertEquals(1, calls)
        } finally {
            folder.deleteRecursively()
        }
    }
}

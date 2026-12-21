// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.Song
import coda.plugins.PluginFailure
import kotlin.test.*
import kotlinx.coroutines.*

class PersonalRadioTest {
    private val tail = Song("fm", "1", "播放中", accountId = "owner", installation = "version")
    private val version = Triple(tail.installation, 17L, tail.accountId)

    @Test fun skipsTheRecentWindowAndRetriesEmptyOrTransientBatchesOnly() = runBlocking {
        var reads = 0
        val next = tail.copy(id = "2")
        val tracks = personalRadioBatch(tail, setOf(tail.key), { version }, 0) {
            when (++reads) {
                1 -> throw java.net.SocketTimeoutException()
                2 -> listOf(tail, tail.copy(accountId = "wrong"), tail.copy(installation = "wrong"))
                else -> listOf(next, tail, next) + List(40) { tail.copy(id = "extra-$it") }
            }
        }
        assertEquals(3, reads)
        assertEquals(30, tracks.size)
        assertEquals(next, tracks.first())
        assertEquals(30, tracks.distinctBy { it.key }.size)
        reads = 0
        assertTrue(personalRadioBatch(tail, emptySet(), { version }, 0) { reads++; emptyList() }.isEmpty())
        assertEquals(3, reads)
        reads = 0
        assertFailsWith<PluginFailure> {
            personalRadioBatch(tail, emptySet(), { version }, 0) {
                reads++
                throw PluginFailure("permission-denied", "private")
            }
        }
        assertEquals(1, reads)
    }

    @Test fun accountOrInstallationChangesNeverAppendAStaleBatch() = runBlocking {
        var current = version.copy(third = "new-account")
        var reads = 0
        assertTrue(personalRadioBatch(tail, emptySet(), { current }, 0) { reads++; listOf(tail) }.isEmpty())
        assertEquals(0, reads)
        current = version
        val result = personalRadioBatch(tail, emptySet(), { current }, 0) {
            reads++
            current = version.copy(second = version.second + 1)
            listOf(tail.copy(id = "new"))
        }
        assertTrue(result.isEmpty())
        assertEquals(1, reads)
    }
}

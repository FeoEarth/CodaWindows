// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.ui.graphics.luminance
import coda.core.PlatformState
import coda.core.Source
import kotlin.test.*
import java.nio.file.Files
import kotlinx.coroutines.*

class AccountSelectionTest {
    private fun source(id: String, account: String?) = Source(id, id, "owner", emptySet(), account)
    private fun state(vararg sources: Source) = PlatformState(sources = sources.toList())

    @Test fun accountCardSupportsMissingAndBrightPluginPalettes() {
        for (palette in listOf(emptyList(), listOf("invalid"), listOf("#FFFFFF"), listOf("dddddd", "00ff00", "ffff00", "0000ff"))) {
            for (active in listOf(false, true)) {
                val colors = accountCardColors("source", palette, active)
                assertEquals(4, colors.size)
                assertTrue(colors.all { it.luminance() <= .17f })
            }
        }
        assertEquals(accountCardColors("source", emptyList(), true), accountCardColors("source", listOf("invalid"), true))
        assertNotEquals(accountCardColors("source", emptyList(), true), accountCardColors("source", emptyList(), false))
    }

    @Test fun firstRegistrationAndMetadataAreNotSwitches() {
        val session = AccountSelection(state())
        val a = source("a", "u1")
        val b = source("b", null)
        assertTrue(session.accepts(state(a)))
        assertTrue(session.accepts(state(b, a.copy(name = "新名称"))))
        assertTrue(session.accepts(state(a)))
        assertFalse(session.accepts(state(a.copy(account = "u2"))))
        assertFalse(session.accepts(state(a)), "旧操作不得在切回原账户后重新生效")
    }

    @Test fun loginLogoutAndActiveSourceRemovalInvalidateAllOldActions() {
        val guest = source("a", null)
        val signedIn = guest.copy(account = "one")
        assertFalse(AccountSelection(state(guest)).accepts(state(signedIn)))
        assertFalse(AccountSelection(state(signedIn)).accepts(state(guest)))
        assertFalse(AccountSelection(state(signedIn)).accepts(state()))
        assertFalse(AccountSelection(state(signedIn)).accepts(state(source("b", "one"))))
    }

    @Test fun accountTasksAndLikesCanBeRetiredWithoutCancellingTheWindow() = runBlocking {
        val before = source("one", "first")
        val after = before.copy(account = "next")
        val previous = AccountTasks(state(before), this)
        val pending = previous.scope.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }
        val song = coda.core.Song("one", "a", "曲目", accountId = "first")
        previous.favorites.changed(before, song, true)
        assertEquals(true, previous.favorites.includes(before, song))
        assertFalse(previous.selection.accepts(state(after)))
        previous.scope.cancel()
        pending.join()
        assertTrue(pending.isCancelled)
        assertTrue(isActive)
        val current = AccountTasks(state(after), this)
        try {
            assertTrue(current.scope.isActive)
            assertTrue(current.selection.accepts(state(after)))
            assertNull(current.favorites.includes(before, song))
            assertFalse(previous.selection.accepts(state(before)))
        } finally { current.scope.cancel() }
    }

    @Test fun saveConfirmationUsesTheFileThatWillBeWritten() {
        val dir = Files.createTempDirectory("report-test").toFile()
        try {
            val card = dir.resolve("report.png").apply { createNewFile() }
            assertEquals(card, saveDestination(dir.resolve("report"), "Coda.png"))
            assertTrue(saveDestination(dir.resolve("report"), "Coda.png").exists())
            assertEquals("REPORT.PNG", saveDestination(dir.resolve("REPORT.PNG"), "Coda.png").name)
            assertEquals("logs.zip", saveDestination(dir.resolve("logs"), "Coda.zip").name)
            assertEquals("data.json", saveDestination(dir.resolve("data."), "Coda.json").name)
        } finally { dir.deleteRecursively() }
    }
}

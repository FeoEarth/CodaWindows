// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Native
import com.sun.jna.WString
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import org.junit.Assume.assumeTrue

class TrayTest {
    /** Opt in on an interactive Windows desktop with the packaged launcher and DLL. */
    @Test fun shellAcceptsLauncherIconAndDesktopDetachesOnExit() {
        assumeTrue(System.getenv("CODA_TEST_TRAY") == "1")
        val stage = Path.of(requireNotNull(System.getenv("CODA_TEST_WINDOWS_HOME")))
        val dll = Native.load(stage.resolve("bin/coda_system.dll").toString(), WindowsNative::class.java)
        val key = Mailbox().key
        val ready = CompletableFuture<Unit>()
        val added = CompletableFuture<Boolean>()
        val commands = LinkedBlockingQueue<String>()
        val empty = WString("")
        fun post(op: String, value: String = "") =
            dll.codaPost(key, WString(op), WString(value), empty, empty, empty, 0, 0, 0) != 0
        val sta = thread(isDaemon = true) {
            dll.codaDesktop(key) { type, data ->
                when (type.toString()) {
                    "ready" -> ready.complete(Unit)
                    "command" -> commands.add(data.toString())
                    "tray" -> added.complete(data.toString() == "1")
                }
                1
            }
        }
        try {
            ready.get(10, TimeUnit.SECONDS)
            assertTrue(post("tray", stage.resolve("Coda.exe").toString()))
            assertTrue(added.get(5, TimeUnit.SECONDS))
            assertTrue(post("tooltip", "测试歌曲 · 艺术家"))
            for (command in listOf(TOGGLE_LYRICS, UNLOCK_LYRICS)) {
                assertTrue(post("action", command))
                assertEquals(command, commands.poll(3, TimeUnit.SECONDS))
            }
        } finally {
            post("exit")
            sta.join(5000)
        }
        assertFalse(sta.isAlive)
        assertFalse(post("tooltip", "Coda"))
    }
}

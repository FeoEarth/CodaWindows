// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import com.sun.jna.Native
import com.sun.jna.WString
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.test.*
import org.junit.Assume.assumeTrue

class SmtcTest {
    // Use a disposable interactive Windows session. An independent GSMTC
    // client checks what other applications see, not just our DisplayUpdater.
    @Test fun externalSessionSeesCodaAndAnIndependentThumbnail() {
        assumeTrue(System.getenv("CODA_TEST_SMTC") == "1")
        val stage = Path.of(requireNotNull(System.getenv("CODA_TEST_WINDOWS_HOME")))
        val dll = Native.load(stage.resolve("bin/coda_system.dll").toString(), WindowsNative::class.java)
        val key = Mailbox().key
        val ready = CompletableFuture<Boolean>()
        val sta = thread(isDaemon = true) {
            dll.codaDesktop(key) { type, value ->
                if (type.toString() == "ready") ready.complete(value.toString() == "1")
                1
            }
        }
        val post = { op: String, a: String, b: String, c: String, d: String, x: Long, y: Long, z: Long ->
            dll.codaPost(key, WString(op), WString(a), WString(b), WString(c), WString(d), x, y, z) != 0
        }
        val media = SystemMedia(post)
        val title = "Coda-" + UUID.randomUUID()
        val file = Files.createTempFile("封面 #100% ", ".jpg")
        try {
            assertTrue(ready.get(10, TimeUnit.SECONDS))
            assertTrue(ImageIO.write(BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB), "jpg", file.toFile()))
            media.update(title, "Coda", "Test", true, 0, 60000, null, 1)
            observe(title, false)
            media.update(title, "Coda", "Test", false, 1000, 60000, file.toString(), 1)
            Files.delete(file)
            media.update(title, "Coda", "Test", true, 2000, 60000, file.toString(), 1)
            observe(title, true)
            media.update("$title-next", "Coda", "Test", true, 0, 60000, null, 1)
            observe("$title-next", false)
        } finally {
            post("exit", "", "", "", "", 0, 0, 0)
            sta.join(5000)
            Files.deleteIfExists(file)
        }
        assertFalse(sta.isAlive)
    }

    private fun observe(title: String, withCover: Boolean) {
        val observer = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-File",
            "scripts/windows-smtc.ps1", title, if (withCover) "present" else "absent").inheritIO().start()
        try {
            assertTrue(observer.waitFor(25, TimeUnit.SECONDS), "Timed out reading global media controls")
            assertEquals(0, observer.exitValue(), "GSMTC thumbnail expected: $withCover")
        } finally {
            if (observer.isAlive) observer.destroyForcibly()
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.cloud

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.*
import kotlin.test.*

class DriveStorageTest {
    @Test fun brokenPipeIsDetachedEvenIfChildStillReportsAlive() = runBlocking {
        class Child(payload: String) : Process() {
            var killed = false
            private val pipe = payload.byteInputStream()
            override fun getInputStream() = pipe
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun getErrorStream(): InputStream = InputStream.nullInputStream()
            override fun waitFor() = 0
            override fun exitValue(): Int = throw IllegalThreadStateException()
            override fun destroy() { killed = true }
        }
        val root = Files.createTempDirectory("drive-test").toFile()
        val broken = Child("not-json\n")
        val good = Child("{\"ok\":true}\n")
        var launches = 0
        try {
            val executable = root.resolve("stub").apply { createNewFile() }
            DriveSession(root, executable) { if (++launches == 1) broken else good }.use { session ->
                assertFailsWith<java.io.IOException> { session.login("test", "test", false) }
                assertTrue(broken.killed && broken.isAlive)
                assertEquals(DriveState.SIGNED_OUT, session.state.value)
                session.login("test", "test", false)
                assertEquals(2, launches)
                assertEquals(DriveState.ACTIVE, session.state.value)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun driveRetainsConflictTokenAndRejectsEscapesAndPartialReads() {
        val requests = mutableListOf<JSONObject>()
        val storage = DriveStorage("/音乐 同步") { input ->
            requests += input
            when (input.getString("op")) {
                "list" -> JSONObject("""{"items":[{"name":"../secret","dir":false},{"name":"index.json","dir":false,"etag":"version_1","size":4}]}""")
                "read" -> JSONObject().put("data","YQ==")
                else -> JSONObject()
            }
        }
        val root = storage.root
        val entry = storage.list(root).single()
        assertTrue(requests.single().getBoolean("fresh"))
        assertEquals("/音乐 同步/index.json",entry.key)
        assertFails { storage.read(entry,16) }
        assertFails { storage.replace(root,"../secret",entry,byteArrayOf(1)) }
        storage.replace(root,"index.json",entry,byteArrayOf(2))
        assertEquals("version_1",requests.last().getString("etag"))
        storage.delete(entry)
        assertEquals("version_1",requests.last().getString("etag"))
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.update

import coda.Diagnostics
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import java.util.prefs.Preferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.*

class ReleaseTest {
    @Test fun failedCheckCanRetryAndOnlySuccessThrottlesAutomaticChecks() = runBlocking {
        val prefs = Preferences.userRoot().node("update-test-" + java.util.UUID.randomUUID())
        try {
            var calls = 0
            val store = UpdateStore(prefs, version = current) { _, _, _ ->
                if (++calls == 1) throw java.io.IOException("offline")
                null
            }
            store.automatic(true)
            store.check(background = true)
            assertEquals(1, calls)
            assertNull(prefs.get("updates.checked", null))
            store.check(background = true)
            assertTrue(prefs.getLong("updates.checked", 0) > 0)
            store.check(background = true)
            assertEquals(2, calls)
            store.check()
            assertEquals(3, calls)
        } finally { prefs.removeNode() }
    }

    @Test fun competingForegroundUpdateReportsBusyWithoutStartingAnotherRequest() = runBlocking {
        val prefs = Preferences.userRoot().node("update-test-" + java.util.UUID.randomUUID())
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            var calls = 0
            val store = UpdateStore(prefs, version = current) { _, _, _ ->
                calls++
                started.complete(Unit)
                check(release.await(6, TimeUnit.SECONDS))
                null
            }
            store.automatic(true)
            val job = launch { store.check(background = true) }
            withTimeout(3000) { started.await() }
            val pending = store.state.value
            store.check(background = true)
            assertEquals(pending, store.state.value)
            store.check()
            assertTrue(store.state.value.busy)
            assertTrue(store.state.value.message.contains("稍后重试"))
            release.countDown()
            job.join()
            assertEquals(1, calls)
            assertFalse(store.state.value.busy)
            assertTrue(store.state.value.message.contains("最新版本"))
        } finally {
            release.countDown()
            prefs.removeNode()
        }
    }

    @Test fun invalidImportClearsPreviouslyVerifiedPackage() = runBlocking<Unit> {
        val folder = Files.createTempDirectory("update").toFile()
        val prefs = Preferences.userRoot().node("update-test-" + java.util.UUID.randomUUID())
        try {
            Diagnostics(folder).use { log ->
                val store = UpdateStore(prefs, log)
                val file = folder.resolve("private-name.zip").toPath()
                store.state.value = store.state.value.copy(verified = Verified(file, digest, 3, later))
                store.local(file)
                assertNull(store.state.value.verified)
                assertFalse(store.state.value.busy)
                val entries = log.read()
                assertTrue(entries.any { "update.import.failed" in it })
                assertTrue(entries.none { "private-name" in it })
            }
        } finally {
            prefs.removeNode()
            folder.deleteRecursively()
        }
    }

    @Test fun installedLocationFollowsTheRegisteredDirectoryAndRequiresMarker() {
        val local = Files.createTempDirectory("安装位置")
        try {
            val standard = Files.createDirectories(local.resolve("Programs/Coda"))
            val custom = Files.createDirectories(local.resolve("其他 程序/Coda"))
            val data = Files.createDirectories(local.resolve("Coda"))
            assertFalse(installedHome(custom, local, custom.toString()))
            for (dir in listOf(standard, custom, data)) Files.createFile(dir.resolve("coda-install.marker"))
            assertTrue(installedHome(standard, local, null))
            assertTrue(installedHome(custom, local, custom.toString()))
            assertFalse(installedHome(standard, local, custom.toString()))
            assertFalse(installedHome(custom, local, null))
            assertFalse(installedHome(data, local, data.toString()))
        } finally { local.toFile().deleteRecursively() }
    }

    private fun version(s: String) = requireNotNull(Version.parse(s))
    private val current = version("v0.1.0-alpha.1")
    private val later = version("0.1.0")
    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    private fun asset(id: Long, name: String) = JSONObject()
        .put("id", id).put("name", name).put("state", "uploaded").put("size", 123)
        .put("browser_download_url", "https://other.invalid/untrusted")
    private fun release(tag: String, installed: Boolean = true) = JSONObject().put("tag_name", tag)
        .put("assets", JSONArray().put(asset(12, filename(version(tag), installed))).put(asset(16, "SHA256SUMS")))

    @Test fun compareNumericChannels() {
        val rows = listOf("0.1.0-alpha.1", "0.1.0-alpha.11", "0.1.0-beta.2", "0.1.0-rc.1", "v0.1.0", "0.2.0", "0.11.0")
        assertEquals(rows.map(::version), rows.reversed().map(::version).sorted())
        listOf("1", "1.2", "../1.2.3", "vv1.2.3", "01.2.3", "v1.2.3-alpha", "v1.2.3-rc.4.exe").forEach {
            assertNull(Version.parse(it))
        }
    }

    @Test fun newestMatchingNonDraftNoDowngrade() {
        val feed = JSONArray().put(release("2.0.0").put("draft", true)).put(release("v0.1.0"))
            .put(release("0.2.0-rc.2")).put(release("0.0.9")).toString()
        assertEquals(later, latestRelease(feed, current, false, true)?.version)
        assertEquals("0.2.0-rc.2", latestRelease(feed, current, true, true)?.version?.name)
        assertNull(latestRelease(feed, later, false, true))
        val zip = JSONArray().put(release("v0.1.0", false)).toString()
        assertFailsWith<UpdateError> { latestRelease(zip, current, false, true) }
        assertEquals(12, latestRelease(zip, current, false, false)?.payload?.id)
    }

    @Test fun ambiguousOrIncompleteReleaseFailsClosed() {
        val item = release("0.1.0")
        fun read() = latestRelease(JSONArray().put(item).toString(), current, true, true)
        val assets = item.getJSONArray("assets")
        assets.put(asset(123, "SHA256SUMS"))
        assertFailsWith<UpdateError> { read() }
        assets.remove(2)
        assets.getJSONObject(0).put("size", MAX_PACKAGE + 1)
        assertFailsWith<UpdateError> { read() }
        assets.remove(1)
        assertFailsWith<UpdateError> { read() }
        assertFailsWith<UpdateError> { latestRelease("[]", current, false, true) }
    }

    @Test fun publicReleaseRequestsDoNotRequireCredentials() {
        val repo = "https://api.github.com/repos/FeoEarth/CodaWindows/releases"
        val feed = updateRequest("$repo?per_page=100".toHttpUrl(), false, null)
        val asset = updateRequest("$repo/assets/123".toHttpUrl(), true, null)
        assertNull(feed.header("Authorization"))
        assertNull(asset.header("Authorization"))
        assertFalse(version("v0.1.0").preview)
    }

    @Test fun authorizationIsBoundToExactRepoAndNotCdn() {
        val repo = "https://api.github.com/repos/FeoEarth/CodaWindows/releases"
        val asset = "$repo/assets/123"
        val token = "test-value"
        assertEquals("Bearer $token", updateRequest(asset.toHttpUrl(), true, token).header("Authorization"))
        assertNull(updateRequest("https://release-assets.githubusercontent.com/data?opaque=test".toHttpUrl(), true, token)
            .header("Authorization"))
        listOf(asset.replace("https:", "http:"), asset.replace("github.com", "github.com.other.invalid"),
            asset.replace("github.com", "github.com:9999"), asset.replace("FeoEarth", "Other"),
            "$asset?token=unexpected", "https://objects.githubusercontent.com.example.com/file").forEach {
            assertFailsWith<UpdateError> { updateRequest(it.toHttpUrl(), true, token) }
        }
    }

    @Test fun exactNameAndShaRequired() {
        val name = filename(later, true)
        val line = "$digest  $name"
        assertEquals(digest, checksum("$line\r\n", name))
        assertEquals(digest, checksum("$digest *$name", name))
        listOf("$line\n$line", "$line.private", "$digest  ../$name", "not-a-hash  $name").forEach {
            assertFailsWith<UpdateError> { checksum(it, name) }
        }
        for (bytes in listOf("ab", "abd", "abcd")) {
            assertFailsWith<UpdateError> { transfer(bytes.byteInputStream(), ByteArrayOutputStream(), 3, digest) }
        }
    }

    @Test fun localVerificationAndPostDownloadTamper() {
        val root = Files.createTempDirectory("coda-update-")
        try {
            val files = Packages(root.resolve("updates"), true)
            val input = Files.writeString(root.resolve(filename(later, true)), "abc")
            assertFailsWith<UpdateError> { files.importLocal(input, current) }
            Files.writeString(root.resolve("SHA256SUMS"), "$digest  ${input.fileName}\n")
            assertFailsWith<UpdateError> { files.importLocal(input, later) }
            val verified = files.importLocal(input, current)
            files.recheck(verified)
            assertFailsWith<UpdateError> { files.copy(later, digest, 3, "bad".byteInputStream()) }
            assertEquals("abc", Files.readString(verified.file))
            assertEquals(1L, Files.list(verified.file.parent).use { it.count() })
            Files.writeString(verified.file, "xyz")
            assertFailsWith<UpdateError> { files.recheck(verified) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun backupRequiresPinnedManifestAndNoUnknownExecutables() {
        val dir = Files.createTempDirectory("coda-backup-")
        try {
            Files.createDirectories(dir.resolve("runtime/bin"))
            Files.writeString(dir.resolve("Coda.exe"), "abc")
            Files.writeString(dir.resolve("runtime/bin/javaw.exe"), "abc")
            val manifest = dir.resolve("payload.sha256")
            val base = "$digest  ./Coda.exe\n$digest  ./runtime/bin/javaw.exe\n"
            Files.writeString(manifest, base)
            assertFailsWith<UpdateError> { verifyBackup(dir, manifestHash(dir)) }
            Files.writeString(dir.resolve("runtime/bin/CodaVM.exe"), "abc")
            Files.writeString(manifest, base + "$digest  ./runtime/bin/CodaVM.exe\n")
            val expected = manifestHash(dir)
            verifyBackup(dir, expected)
            val extra = Files.writeString(dir.resolve("extra.dll"), "abc")
            assertFailsWith<UpdateError> { verifyBackup(dir, expected) }
            Files.delete(extra)
            Files.writeString(dir.resolve("Coda.exe"), "def")
            assertFailsWith<UpdateError> { verifyBackup(dir, expected) }
            Files.writeString(dir.resolve("payload.sha256"), "$digest  ./../other.exe\n")
            assertFailsWith<UpdateError> { verifyBackup(dir, expected) }
            assertFailsWith<UpdateError> { verifyBackup(dir, manifestHash(dir)) }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun storeStartedOperationSurvivesNavigationScopeCancellation() = runBlocking {
        val prefs = Preferences.userRoot().node("update-test-" + java.util.UUID.randomUUID())
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val store = UpdateStore(prefs, version = current) { _, _, _ ->
                entered.complete(Unit)
                check(release.await(6, TimeUnit.SECONDS))
                Release(later, Asset("Coda-0.1.0-windows-x64-installer.exe", 1, 10, null), Asset("SHA256SUMS", 2, 10, null), "")
            }
            store.use {
                val navJob = kotlinx.coroutines.Job()
                val navScope = kotlinx.coroutines.CoroutineScope(navJob)
                navScope.launch { it.startCheck() }
                withTimeout(3000) { entered.await() }
                navJob.cancel()
                assertTrue(it.state.value.busy)
                release.countDown()
                withTimeout(3000) {
                    while (it.state.value.busy) kotlinx.coroutines.delay(10)
                }
                assertEquals(later, it.state.value.release?.version)
            }
        } finally {
            release.countDown()
            prefs.removeNode()
        }
    }
}

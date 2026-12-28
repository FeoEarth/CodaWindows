// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.file.*
import kotlin.test.*

class LibraryTest {
    private val root = Files.createTempDirectory("CodaLibrary")
    private val bin = Path.of("/usr/bin")
    private val track = Song("provider", "42", "远山", "晨光", "海岸", 90000, raw = """{"cookie":"secret","audioUrl":"https://a?token=secret"}""")
    private val other = track.copy(sourceId = "other")
    private fun library(dir: String) = DesktopLibrary(root.resolve(dir), bin) { _, _, _ -> error("offline") }

    @AfterTest fun clear() { root.toFile().deleteRecursively() }

    @Test fun persistenceAndBackup() = runBlocking<Unit> {
        val backup = root.resolve("copy.json").toString()
        library("a").use {
            it.favorite(track, true)
            it.favorite(other, true)
            it.played(track)
            val list = it.createPlaylist("出发")
            it.add(list, listOf(track, other, track))
            it.backup(backup)
            assertFalse(Files.readString(Path.of(backup)).contains("secret"))
            it.deletePlaylist(list)
            it.clearHistory()
            it.restore(backup)
        }
        library("a").use {
            assertEquals(track.key, it.state.value.history.single().key)
            assertEquals(2, it.state.value.favorites.size)
            assertEquals(2, it.state.value.playlists.single().songs.size)
        }
    }

    @Test fun mergeOfflineEditsAndTombstones() = runBlocking<Unit> {
        val dir = root.toString()
        library("a").use { a ->
            library("b").use { b ->
                val key = PortableSettingsCodec.TRANSLATION
                a.preferences = { mapOf(key to true) }
                var setting = false
                b.preferences = { mapOf(key to setting) }
                b.applyPreferences = { setting = it[key] as Boolean }
                val id = a.createPlaylist("歌单")
                a.add(id, listOf(track))
                a.favorite(track, true)
                a.sync(dir)
                b.sync(dir)
                assertTrue(setting)
                assertEquals(track.key, b.state.value.favorites.single().key)
                val before = Files.readString(root.resolve("b/device.json"))
                b.sync(dir)
                assertEquals(before, Files.readString(root.resolve("b/device.json")))
                b.add(id, listOf(other))
                a.remove(id, track)
                a.favorite(track, false)
                a.sync(dir)
                b.sync(dir)
                a.sync(dir)
                for (device in listOf(a, b)) {
                    assertTrue(device.state.value.favorites.isEmpty())
                    assertEquals(other.key, device.state.value.playlists.single().songs.single().key)
                }
                b.deletePlaylist(id)
                b.sync(dir)
                a.sync(dir)
                assertTrue(a.state.value.playlists.isEmpty())
            }
        }
    }

    @Test fun handoffPreservesDuplicatesAndBindsAccount() = runBlocking<Unit> {
        val dir = root.toString()
        library("a").use { a ->
            library("b").use { b ->
                val items = listOf(QueueItem(track), QueueItem(other), QueueItem(track))
                a.playback = { Playback(items, items.last().id, positionMs = 12500, repeat = Repeat.ONE) }
                a.account = { "provider" to "abc" }
                b.account = a.account
                a.sync(dir)
                b.sync(dir)
                val id = b.state.value.devices.single()
                assertTrue(b.handoffs.first().getValue(id).contains("远山"))
                val received = b.receive(id)
                assertEquals(items.map { it.song.key }, received.queue.map { it.song.key })
                assertEquals(received.queue.last().id, received.currentId)
                assertEquals(12500L, received.positionMs)
                assertEquals(Repeat.ONE, received.repeat)
                a.playback = { Playback(items, items.first().id) }
                a.sync(dir)
                assertFails { b.receive(id) }
                b.sync(dir)
                b.account = { "provider" to "def" }
                assertTrue(b.handoffs.first().isEmpty())
                assertFails { b.receive(id) }
                b.sync(dir)
                assertTrue(b.state.value.devices.isEmpty())
            }
        }
    }

    @Test fun subscriptionsAreOptInAndManual() = runBlocking<Unit> {
        val dir = root.toString()
        library("a").use { a ->
            library("b").use { b ->
                val url = "https://example.org/index.json"
                val local = mutableListOf(url, "https://example.org/?token=secret", "https://127.0.0.1/")
                val imported = mutableListOf<String>()
                a.subscriptions = { local.toList() }
                a.syncSubscriptions = { true }
                b.subscriptions = { imported.toList() }
                b.applySubscriptions = { add, remove ->
                    imported.removeAll(remove.toSet())
                    imported.addAll(add)
                }
                a.sync(dir)
                b.sync(dir)
                assertTrue(imported.isEmpty())
                b.syncSubscriptions = { true }
                b.sync(dir)
                assertEquals(listOf(url), imported)
                local.remove(url)
                a.sync(dir)
                b.sync(dir)
                assertTrue(imported.isEmpty())
            }
        }
    }

    @Test fun syncExcludesPrivateDataAndKeepsSourceBinding() = runBlocking<Unit> {
        library("a").use { a ->
            val loggedIn = track.copy(accountId = "hidden")
            val local = track.copy(sourceId = "local", path = "/hidden/song.flac")
            val private = track.copy(kind = "cloud", id = "private")
            for (song in listOf(loggedIn, local, private)) a.favorite(song, true)
            a.sync(root.toString())
            a.sync(root.toString())
            assertEquals(loggedIn.key, a.state.value.favorites.single { it.kind == "song" && it.sourceId == "provider" }.key)
            Files.walk(root.resolve("Coda")).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach {
                    val text = Files.readString(it)
                    for (word in listOf("hidden", "secret", "private")) assertFalse(text.contains(word))
                }
            }
            library("b").use { b ->
                b.sync(root.toString())
                assertEquals(track.key, b.state.value.favorites.single().key)
            }
        }
    }

    @Test fun swiftListening() {
        // Swift fixture from FeoEarth/CodaAndroid, listening-swift-v1.json.
        val fixture = JSONObject("""{"format":1,"events":[{"d":90,"id":"07001EAF-B90E-4BEB-A40B-3DDEAF42B0B4","t":12345,"at":725760000.125,"s":31.625},{"t":12345,"id":"0867B43E-DF48-4845-A0D2-CF74234EE211","at":725760100.125,"d":90,"s":5.25}],"tracks":[{"name":"远山","al":{"id":123,"name":"海岸"},"ar":[{"id":987,"name":"晨光"}],"tns":[],"mv":0,"id":12345,"dt":90000,"fee":0,"no":0,"alia":[]}],"device":{"kind":"mac","id":"2A7A6256-29EA-4818-B8A4-F2D3A8D9C2FC","name":"Test Mac"},"updatedAt":725760150.123456}""")
        val device = fixture.getJSONObject("device").getString("id")
        val result = ListeningSnapshotCodec.decode(fixture, device, uuid())
        assertEquals(31625L, result.events.first().heardMs)
        assertEquals("远山", result.events.last().track.title)
        assertEquals(2, result.events.size)
    }

    private fun sample(): Path {
        val target = root.resolve("测试.flac")
        val proc = ProcessBuilder("ffmpeg", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=450:duration=2",
            "-f", "lavfi", "-i", "color=red:s=80x80:d=0.03", "-map", "0:0", "-map", "1:0", "-c:a", "flac",
            "-c:v", "mjpeg", "-disposition:v", "attached_pic", "-metadata", "title=冬天", "-metadata", "artist=作者", target.toString()).inheritIO().start()
        assertEquals(0, proc.waitFor())
        return target
    }

    @Test fun batchRestoreRejectsStaleKeysAndPersistsAllChangesTogether() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffmpeg"))) return@runBlocking
        val file = sample()
        val copy = Files.copy(file, root.resolve("另一首.flac"))
        library("a").use { a ->
            val keys = a.scan(listOf(file.toString(), copy.toString())).map { it.key }.toSet()
            assertEquals(2, keys.size)
            a.setHidden(keys, true)
            assertFailsWith<IllegalArgumentException> { a.setHidden(keys + "missing", false) }
            assertTrue(a.snapshots.value.entries.all { it.hidden })
            a.setHidden(keys, false)
        }
        library("a").use { assertEquals(2, it.state.value.local.size) }
    }

    @Test fun customTagsHiddenAndPartialRescan() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffmpeg"))) return@runBlocking
        val file = sample()
        val image = root.resolve("art.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(100, 150, 1), "png", image.toFile())
        val before = Files.readAllBytes(file)
        library("a").use { a ->
            val song = a.scan(listOf(file.toString())).single()
            a.updateLocal(song, "自定名称", "甲", "乐队", image)
            a.hidden(song, true)
            a.clearCache()
            assertTrue(a.scan().isEmpty())
            assertContentEquals(before, Files.readAllBytes(file))
        }
        library("a").use { a ->
            val song = a.snapshots.value.entries.single().song
            assertEquals("自定名称", song.title)
            assertTrue(Files.exists(Path.of(song.cover!!)))
            a.hidden(song, false)
            val other = Files.createDirectories(root.resolve("other"))
            Files.writeString(other.resolve("bad.flac"), "invalid")
            assertTrue(a.scan(listOf(other.toString())).isEmpty())
            assertEquals(song, a.state.value.local.single())
            a.updateLocal(song, reset = true)
            assertEquals("冬天", a.state.value.local.single().title)
        }
    }

    @Test fun domainGatesAndCloudStorage() = runBlocking<Unit> {
        val folder = Files.createDirectory(root.resolve("cloud"))
        library("a").use { a ->
            a.cloudStorage = { FolderStorage(folder) }
            a.accounts = { listOf(Account("example", "private-account-id", "小星", null)) }
            a.favorite(track, true)
            a.syncDomain("library", false)
            a.sync(":icloud:")
            val id = JSONObject(Files.readString(root.resolve("a/device.json"))).getString("device")
            val remote = folder.resolve("Coda/Devices").resolve(id)
            assertFalse(Files.exists(remote.resolve("windows-library.json")))
            assertFalse(Files.exists(remote.resolve("windows-profiles.json")))
            a.syncDomain("profiles", true)
            a.sync(":icloud:")
            val text = Files.readString(remote.resolve("windows-profiles.json"))
            assertTrue("小星" in text)
            assertFalse("private-account-id" in text)
            library("b").use { b ->
                b.syncDomain("profiles", true)
                b.sync(folder.toString())
                assertTrue(b.deviceProfiles.value.single().contains("小星"))
            }
        }
    }

    @Test fun waitingCanBePaused() = runBlocking<Unit> {
        DesktopLibrary(root.resolve("a"), bin) { _, _, _ -> throw java.net.UnknownHostException() }.use { a ->
            a.download(track)
            val row = withTimeout(8000) { a.state.first { it.downloads.single().status == DownloadStatus.WAITING } }
            a.pauseDownload(row.downloads.single().id)
            assertEquals(DownloadStatus.PAUSED, a.state.value.downloads.single().status)
        }
    }

    @Test fun scanMoveAndMissing() = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffmpeg"))) return@runBlocking
        library("a").use { a ->
            val file = sample()
            val song = a.scan(listOf(root.toString())).single()
            assertEquals("冬天", song.title)
            assertEquals("作者", song.artist)
            assertEquals(2000L, song.durationMs)
            val art = Path.of(requireNotNull(song.cover))
            assertTrue(Files.size(art) > 0)
            a.clearCache()
            assertFalse(Files.exists(art))
            a.scan()
            assertTrue(Files.exists(art))
            a.favorite(song, true)
            val moved = Files.move(file, root.resolve("renamed.flac"))
            assertEquals(song.key, a.scan().single().key)
            assertEquals(moved.toString(), a.offline(song))
            assertEquals(moved.toString(), a.state.value.favorites.single().path)
            Files.delete(moved)
            assertTrue(a.scan().isEmpty())
            assertNull(a.offline(song))
            assertNotNull(a.state.value.scanWarning)
        }
    }

    @Test fun conditionalRangeResume() = runBlocking<Unit> {
        val data = ByteArray(1024) { it.toByte() }
        val task = Task(Download(uuid(), track, DownloadStatus.RUNNING), Selection(), root.toString())
        Files.write(task.part(), data.take(100).toByteArray())
        Files.writeString(task.tag(), "export:\"version\"")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") {
            if (it.requestHeaders.getFirst("If-Range") != "\"version\"" || it.requestHeaders.getFirst("Range") != "bytes=100-") {
                it.sendResponseHeaders(400, -1)
                it.close()
            } else {
                it.responseHeaders.add("Content-Range", "bytes 100-1023/1024")
                it.responseHeaders.add("ETag", "\"version\"")
                it.sendResponseHeaders(206, 924)
                it.responseBody.use { output -> output.write(data, 100, 924) }
            }
        }
        server.start()
        try {
            task.transfer({ _, _, _ -> Stream("http://127.0.0.1:${server.address.port}/") }) { _, _ -> }
            assertContentEquals(data, Files.readAllBytes(task.part()))
        } finally { server.stop(0) }
    }

    @Test fun protectedMp4FailureRemovesStaging() = runBlocking<Unit> {
        val data = java.nio.ByteBuffer.allocate(24).putInt(8).put("ftyp".toByteArray())
            .putInt(16).put("moov".toByteArray()).putInt(8).put("pssh".toByteArray()).array()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") {
            it.sendResponseHeaders(200, data.size.toLong())
            it.responseBody.use { output -> output.write(data) }
        }
        server.start()
        try {
            DesktopLibrary(root.resolve("a"), bin) { _, _, _ ->
                Stream("http://127.0.0.1:${server.address.port}/", exportable = false)
            }.use { a ->
                a.downloadDir(root.resolve("music").toString())
                a.download(track)
                withTimeout(15000) { a.state.first { it.downloads.single().status == DownloadStatus.FAILED } }
                assertNull(a.offline(track))
                for (dir in listOf("music", "a/offline"))
                    assertTrue(Files.list(root.resolve(dir)).use { it.findAny().isEmpty })
            }
        } finally { server.stop(0) }
    }

    @Test fun downloadAndDelete() = verifyDestination(true)
    @Test fun privateDownload() = verifyDestination(false)
    @Test fun customPrivateDownloadAndDelete() = verifyDestination(false,custom = true)
    @Test fun customStagingKeepsTheExportFolderSeparate() = verifyDestination(true,custom = true)

    private fun verifyDestination(export: Boolean, custom: Boolean = false) = runBlocking<Unit> {
        if (!Files.isExecutable(bin.resolve("ffmpeg"))) return@runBlocking
        val data = Files.readAllBytes(sample())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") {
            it.sendResponseHeaders(200, data.size.toLong())
            it.responseBody.use { output -> output.write(data) }
        }
        server.start()
        val gate = CompletableDeferred<Unit>()
        try {
            val paths = if (custom) {
                val profile = Files.createDirectory(root.resolve("profile"))
                StoragePaths(profile).select(setOf(StorageArea.Offline),Files.createDirectory(root.resolve("custom")))
                StoragePaths(profile)
            } else null
            DesktopLibrary(root.resolve("a"), bin, null,paths) { _, _, _ ->
                gate.await()
                Stream("http://127.0.0.1:${server.address.port}/", exportable = export)
            }.use { a ->
                a.downloadDir(root.resolve("music").toString())
                a.download(track)
                val id = a.state.value.downloads.single().id
                a.pauseDownload(id)
                assertEquals(DownloadStatus.PAUSED, a.state.value.downloads.single().status)
                gate.complete(Unit)
                a.retryDownload(id)
                val result = withTimeout(15000) { a.state.first { it.downloads.single().status in
                    setOf(DownloadStatus.COMPLETE, DownloadStatus.FAILED) } }
                assertEquals(DownloadStatus.COMPLETE, result.downloads.single().status)
                val file = Path.of(requireNotNull(a.offline(track)))
                assertContentEquals(data, Files.readAllBytes(file))
                val destination = if (export) root.resolve("music") else paths?.current(StorageArea.Offline) ?: root.resolve("a/offline")
                assertEquals(destination, file.parent)
                if (paths != null) {
                    val task = readCatalog(root.resolve("a/catalog.json")).tasks.single()
                    assertEquals(if (export) null else paths.offlineId,task.storageId)
                    assertFalse(Files.exists(root.resolve("a/offline")))
                }
                assertEquals(if (export) file.toString() else null, result.downloads.single().file)
                if (!export) assertTrue(Files.list(root.resolve("music")).use { it.findAny().isEmpty })
                var cleared = false
                a.clearMediaCache = { cleared = true }
                a.clearCache()
                assertTrue(cleared)
                assertEquals(file.toString(), a.offline(track))
                // The pending confirmation was opened before the worker finished.
                assertFalse(a.cancelDownload(id))
                if (!export) a.deleteDownload(id, false)
                assertEquals(id, a.state.value.downloads.single().id)
                assertEquals(file.toString(), a.offline(track))
                if (custom && !export) {
                    Files.delete(file)
                    assertNull(a.offline(track))
                    val added = a.enqueueDownloads(listOf(track to Selection()),false)
                    assertEquals(1,added.added)
                    withTimeout(15000) { a.state.first { it.downloads.single().status == DownloadStatus.COMPLETE } }
                    assertEquals(id,a.state.value.downloads.single().id)
                    assertContentEquals(data,Files.readAllBytes(file))
                }
                a.deleteDownload(id, true)
                assertFalse(Files.exists(file))
            }
        } finally { server.stop(0) }
    }

    @Test fun deferredDownloadDoesNotResolveOrOccupyASlotAndPersists() = runBlocking<Unit> {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val resolver = Resolver { _,_,_ -> calls.incrementAndGet(); error("controlled failure") }
        val dir = root.resolve("deferred")
        withTimeout(5000) {
            DesktopLibrary(dir, bin, resolver).use { library ->
                library.connectionCost = { true }
                library.download(track,waitForUnmetered = true)
                library.download(other,waitForUnmetered = true)
                library.download(track.copy(id = "explicit"))
                val jobs = library.state.first { state ->
                    state.downloads.count { it.status == DownloadStatus.WAITING } == 2 &&
                        state.downloads.any { it.status == DownloadStatus.FAILED }
                }.downloads
                assertEquals(1,calls.get())
                val waiting = jobs.first { it.status == DownloadStatus.WAITING }
                assertTrue(waiting.waitForUnmetered)
                library.pauseDownload(waiting.id)
                library.connectionCost = { false }
                library.resumeUnmetered()
                library.state.first { it.downloads.count { d -> d.status == DownloadStatus.FAILED } == 2 }
                assertEquals(2,calls.get())
                assertEquals(DownloadStatus.PAUSED, library.state.value.downloads.single { it.id == waiting.id }.status)
            }
            DesktopLibrary(dir,bin,resolver).use { library ->
                library.connectionCost = { null }
                val paused = library.state.value.downloads.single { it.status == DownloadStatus.PAUSED }
                assertTrue(paused.waitForUnmetered)
                library.retryDownload(paused.id)
                library.state.first { it.downloads.any { d -> d.status == DownloadStatus.WAITING } }
                assertEquals(2,calls.get())
                library.retryDownload(paused.id,false)
                library.state.first { it.downloads.all { d -> d.status == DownloadStatus.FAILED } }
                assertEquals(3,calls.get())
            }
        }
    }

    @Test fun updateLocalRejectsRemovedTrackWithDomainError() = runBlocking<Unit> {
        library("missing-local").use { a ->
            val failure = assertFailsWith<IllegalArgumentException> {
                a.updateLocal(Song("local", "absent", "不存在", path = root.resolve("missing.mp3").toString()), title = "新标题")
            }
            assertTrue(failure.message.orEmpty().contains("不存在"))
        }
    }
}

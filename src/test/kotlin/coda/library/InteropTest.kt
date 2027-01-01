// SPDX-License-Identifier: AGPL-3.0-or-later
// Original Swift Codable fixtures from FeoEarth/CodaAndroid, HandoffInteropTest.
package coda.library

import coda.core.*
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.*
import kotlin.test.*

class InteropTest {
    private val root = Files.createTempDirectory("Interop")
    private val id = "E764532D-350C-4526-B3C7-F30BB0388942"
    private fun fixture(name: String) = requireNotNull(javaClass.getResource("/library/$name.json")).readText()
    private fun library(name: String) = DesktopLibrary(root.resolve(name), root) { _, _, _ -> error("offline") }
    @AfterTest fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun swiftCheckpointAndQueueRoundTrip() = runBlocking<Unit> {
        val record = JSONObject(fixture("offer"))
        val snapshot = JSONObject(fixture("queue"))
        val dir = Files.createDirectories(root.resolve("Coda/Devices/$id/Queues"))
        val queueFile = dir.resolve(record.getJSONObject("payload").getString("queueRevision") + ".json")
        Files.writeString(queueFile, fixture("queue"))
        Files.writeString(dir.parent.resolve("playback.json"), fixture("offer"))
        Files.writeString(root.resolve("Coda/repository.json"), """{"application":"Coda","schemaVersion":1}""")
        library("win").use { win ->
            win.activeAccounts = { mapOf("other" to "a", "netease" to "65241") }
            win.sync(root.toString())
            val result = win.receive(id)
            assertEquals(listOf("ABC-700:old", "ABC-700:old", "475", "Mid0001"), result.queue.map { it.song.id })
            assertEquals(result.queue[1].id, result.currentId)
            assertEquals(29087, result.positionMs)
            assertTrue(result.shuffle)
            assertEquals(Repeat.ONE, result.repeat)
            assertTrue("Media0001" in result.queue.last().song.raw!!)
            assertTrue("R71" in result.song!!.raw!!)
            assertEquals(-40981045517441538L, HandoffCodec.trackRecord(result.song!!).getLong("id"))
            // v0.1.7 wraps a queue in SyncRecord, in contrast to the pre-existing Swift sample.
            val wrapped = JSONObject(record.toString()).put("payload", snapshot)
            Files.writeString(queueFile, wrapped.toString())
            win.playback = { result }
            win.sync(root.toString())
            assertEquals(result.song, win.receive(id).song)
            val own = JSONObject(Files.readString(root.resolve("win/device.json"))).getString("device")
            val folder = root.resolve("Coda/Devices/$own")
            val pointer = JSONObject(Files.readString(folder.resolve("playback.json")))
            assertTrue(pointer.getJSONObject("revision").getLong("counter") > 71)
            val payload = pointer.getJSONObject("payload")
            assertEquals(65241, payload.getInt("accountID"))
            assertEquals("one", payload.getString("repeatMode"))
            val queue = JSONObject(Files.readString(folder.resolve("Queues/${payload.getString("queueRevision")}.json")))
            assertEquals(own, queue.getJSONObject("revision").getString("deviceID"))
            assertTrue(queue.getJSONArray("tracks").similar(queue.getJSONObject("payload").getJSONArray("tracks")))
            System.getenv("CODA_HANDOFF_TEST_DIR")?.let {
                val target = Files.createDirectories(Path.of(it))
                Files.writeString(target.resolve("offer.json"), pointer.toString())
                Files.writeString(target.resolve("queue.json"), queue.toString())
            }
            wrapped.getJSONObject("revision").put("counter", 999)
            Files.writeString(queueFile, wrapped.toString())
            assertFails { win.receive(id) }
            win.activeAccounts = { mapOf("other" to "65241") }
            assertFails { win.receive(id) }
        }
    }

    @Test fun playlistUsesSwiftQueueWithoutChangingThePlayerOrPublishingPrivateTracks() = runBlocking<Unit> {
        library("win").use { win ->
            win.activeAccounts = { mapOf("netease" to "65241") }
            win.sync(root.toString())
            val list = win.createPlaylist("分享")
            val tracks = listOf(Song("netease","41","one"), Song("demo","42","two"))
            win.add(list, tracks)
            val destination = win.accountDestination()
            val selected = win.state.value.playlists.single()
            assertFails { win.sharePlaylist(selected, "changed") }
            win.sharePlaylist(selected, destination)
            assertNull(win.playback())
            val own = JSONObject(Files.readString(root.resolve("win/device.json"))).getString("device")
            val file = root.resolve("Coda/Devices/$own/playback.json")
            val pointer = Files.readString(file)
            val payload = JSONObject(pointer).getJSONObject("payload")
            assertEquals(65241, payload.getInt("accountID"))
            assertFalse(payload.has("androidAccountBinding"))
            library("peer").use { peer ->
                peer.activeAccounts = win.activeAccounts
                peer.sync(root.resolve("Coda").toString())
                assertEquals(tracks.map { it.key }, peer.receive(own).queue.map { it.song.key })
            }
            win.add(list, listOf(Song("local","43","private",path = "hidden")))
            assertFails { win.sharePlaylist(selected, destination) }
            assertFails { win.sharePlaylist(win.state.value.playlists.single(), destination) }
            assertEquals(pointer, Files.readString(file))
            win.syncDomain("playback", false)
            assertFails { win.sharePlaylist(win.state.value.playlists.single(), destination) }
        }
    }

    @Test fun swiftPreferencesAndConcurrentEdits() = runBlocking<Unit> {
        val folder = Files.createDirectories(root.resolve("Coda/Devices/$id"))
        val incoming = JSONObject(fixture("offer"))
        val fields = JSONObject()
        fields.put("settings.wifiPlaybackQuality", JSONObject("""{"value":{"string":{"_0":"lossless"}}}""")
            .put("revision", incoming.getJSONObject("revision")))
        incoming.put("payload", JSONObject().put("fields", fields))
        Files.writeString(folder.resolve("preferences.json"), incoming.toString())
        library("w").use { win ->
            var quality = "standard"
            win.preferences = { mapOf("settings.audioQuality" to quality) }
            win.applyPreferences = { quality = it.getValue("settings.audioQuality") as String }
            win.sync(root.toString())
            assertEquals("lossless", quality)
            val before = Files.readString(root.resolve("w/device.json"))
            win.sync(root.toString())
            assertEquals(before, Files.readString(root.resolve("w/device.json")))
            // A same-author same-stamp mutation cannot replace a valid local ledger entry.
            fields.getJSONObject("settings.wifiPlaybackQuality").getJSONObject("value")
                .getJSONObject("string").put("_0","hires")
            Files.writeString(folder.resolve("preferences.json"), incoming.toString())
            assertFails { win.sync(root.toString()) }
            assertEquals("lossless", quality)
            incoming.getJSONObject("revision").put("counter", 200)
            Files.writeString(folder.resolve("preferences.json"), incoming.toString())
            quality = "higher"
            win.sync(root.toString())
            assertEquals("higher", quality)
            val stamp = JSONObject(Files.readString(root.resolve("w/device.json")))
            assertTrue(stamp.getLong("counter") > 200)
        }
    }

    @Test fun privateMarkersSurviveDiskRedaction() {
        for (raw in listOf("""{"data":{"_kind":"cloud"}}""", """{"_drive":"https://example.org/private"}""",
            " ".repeat(131073))) {
            val song = Song("test", "123", "private", raw = raw)
            assertFails { HandoffCodec.trackRecord(song) }
            assertFails { HandoffCodec.trackRecord(song.toDisk().fromDisk()) }
        }
    }

    @Test fun swiftSongAndDigestFixtures() {
        val songs = JSONArray(fixture("songs")).map { requireNotNull(HandoffCodec.readTrack(it as JSONObject)) }
        assertEquals(listOf("149", "abcdef123", "783", "m0000007"), songs.map { it.id })
        val rows = JSONArray(fixture("songs"))
        songs.forEachIndexed { i, song ->
            assertEquals(rows.getJSONObject(i).getLong("id"), HandoffCodec.trackRecord(song).getLong("id"))
        }
        // SyncedAccountCodecTest.swiftDigestRestoresMissingUseridAndIgnoresDisplayMetadata
        assertEquals(sha256("""{"session":"sample\/path","userid":"007"}"""),
            syncDigest(JSONObject().put("userid","007").put("session","sample/path")))
        val fixture = JSONObject(fixture("listening-swift-v1"))
        val device = fixture.getJSONObject("device").getString("id")
        val decoded = ListeningSnapshotCodec.decode(fixture, device, uuid())
        val encoded = ListeningSnapshotCodec.encode(device, decoded.name, 0, decoded.events.asSequence())
        assertTrue(encoded.getJSONArray("events").similar(fixture.getJSONArray("events")))
    }

    @Test fun swiftPluginSwitchEditIsReviewableEvenWhenThePackageIsAlreadyInstalled() = runBlocking<Unit> {
        val digest = "b".repeat(64)
        val pkg = JSONObject("""{"version":"1.0.0","approved":true,"states":{"demo":"enabled"},"origin":{"file":{"_0":"demo.zip"}}}""")
            .put("digest", digest)
        val value = JSONObject().put("package", pkg)
        library("win").use { win ->
            win.syncPackages = { mapOf("demo" to value) }
            win.packageEnvelope = { _, _ -> JSONObject().put("main.js", "YQ==") }
            win.syncDomain("packages", true)
            win.sync(root.toString())
            val incoming = JSONObject(fixture("offer"))
            val remote = JSONObject(value.toString())
            remote.getJSONObject("package").getJSONObject("states").put("demo", "matchOnly")
            val edit = JSONObject().put("revision", incoming.getJSONObject("revision")).put("value", remote)
            incoming.put("payload", JSONObject().put("entries", JSONObject().put("demo", edit)))
            val folder = Files.createDirectories(root.resolve("Coda/Devices/$id"))
            Files.writeString(folder.resolve("plugins.json"), incoming.toString())
            win.sync(root.toString())
            assertTrue(win.sharedPlugins.value.single().value.similar(remote))
            assertEquals("enabled", pkg.getJSONObject("states").getString("demo"))
            win.syncPackages = { mapOf("demo" to remote) }
            win.sync(root.toString())
            assertTrue(win.sharedPlugins.value.isEmpty())
        }
    }

    @Test fun sharedPluginEnvelopeRequiresExplicitReview() = runBlocking<Unit> {
        val digest = "a".repeat(64)
        val value = JSONObject().put("package", JSONObject().put("version","1.0.0").put("digest",digest)
            .put("approved",false).put("states",JSONObject()).put("origin",JSONObject().put("file",JSONObject().put("_0","sample.zip"))))
        val body = JSONObject().put("main.js","YQ==") // SyncRepositoryTest package payload
        library("a").use { a ->
            a.syncPackages = { mapOf("sample" to value) }
            a.packageEnvelope = { _, _ -> body }
            a.syncDomain("packages", true)
            a.sync(root.toString())
        }
        library("b").use { b ->
            b.syncPackages = { emptyMap() }
            var received = false
            b.receivePackage = { id, offer, data ->
                assertEquals("sample", id)
                assertTrue(offer.similar(value))
                assertTrue(data.similar(body))
                received = true
            }
            b.syncDomain("packages", true)
            b.sync(root.toString())
            assertFalse(received)
            b.reviewPlugin(b.sharedPlugins.value.single())
            assertTrue(received)
        }
    }
}

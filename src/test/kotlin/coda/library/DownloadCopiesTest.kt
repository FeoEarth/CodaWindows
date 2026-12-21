// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import coda.online.Gateway
import coda.online.LxRegistry
import coda.online.MediaCache
import coda.online.Streams
import coda.playback.DesktopPlayer
import coda.playback.Output
import coda.plugins.PluginCipher
import coda.plugins.PluginHost
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

class DownloadCopiesTest {
    @Test fun preferHighestOrdinaryTierAndPreserveAliases() {
        val offered = listOf("128k","sky","jyeffect","flac","hires")
        assertEquals("hires",preferredTier(offered,"highest"))
        assertEquals("flac",preferredTier(offered,"lossless"))
        assertEquals("128k",preferredTier(offered,"standard"))
        assertEquals("sky",preferredTier(offered,"spatial"))
        assertEquals("master",preferredTier(offered + "master","highest"))
        assertNull(preferredTier(listOf("sky","jyeffect"),"highest"))
    }

    @Test fun explicitOrNetworkDownloadPreference() {
        val prefs = java.util.prefs.Preferences.userRoot().node("coda-test/" + UUID.randomUUID())
        try {
            prefs.put("audioQuality","highest")
            prefs.put("audioQualityMetered","standard")
            assertEquals("highest",downloadPreference(prefs,false))
            assertEquals("standard",downloadPreference(prefs,true))
            prefs.put("downloadQuality","lossless")
            assertEquals("lossless",downloadPreference(prefs,true))
        } finally { prefs.removeNode() }
    }

    @Test fun indexedCopiesFollowTheCatalogAndKeepAccountAndInstallationChecks() {
        val root = Files.createTempDirectory("copies-index")
        val song = Song("test", "shared", "title", accountId = "a", installation = "original")
        try {
            val offline = Files.createDirectories(root.resolve("offline"))
            fun copy(id: String, track: Song, status: DownloadStatus = DownloadStatus.COMPLETE): Task {
                val file = Files.createFile(offline.resolve("$id.media"))
                return Task(Download(id, track, status, file = file.toString()), Selection(), root.toString())
            }
            val tasks = List(80) { copy(UUID.randomUUID().toString(), song.copy(id = "other$it")) } +
                listOf(song.copy(sourceId = "other"), song.copy(accountId = ""), song.copy(kind = "album"),
                    song.copy(installation = "replacement")).map { copy(UUID.randomUUID().toString(), it) } +
                copy(UUID.randomUUID().toString(), song.copy(title = "edited"))
            val catalog = Catalog(CollectionState(), tasks = tasks)
            assertEquals(5, catalog.downloadCandidates(song).size)
            assertTrue(catalog.copy(tasks = tasks.dropLast(5)).downloadCandidates(song).isEmpty())
            Files.writeString(root.resolve("catalog.json"), catalog.json().toString())
            DesktopLibrary(root, Path.of("/usr/bin")) { _, _, _ -> error("offline") }.use { library ->
                val path = requireNotNull(tasks.last().job.file)
                assertEquals(path, library.offline(song))
                Files.delete(Path.of(path))
                assertNull(library.offline(song))
            }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun exactCopyAndFallbackAfterMove(): Unit = runBlocking {
        val root = Files.createTempDirectory("copies")
        val song = Song("source","one","曲目",durationMs = 4000,accountId = "me")
        val offline = Files.createDirectories(root.resolve("offline"))
        fun task(quality: String): Task {
            val id = UUID.randomUUID().toString()
            val file = offline.resolve("$id.media")
            val size = 96000 * 4
            Files.write(file,ByteBuffer.allocate(size + 44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(size+36).put("WAVEfmt ".toByteArray()).putInt(16)
                putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
                put("data".toByteArray()).putInt(size)
            }.array())
            return Task(Download(id,song,DownloadStatus.COMPLETE,file = file.toString(),quality = quality),
                Selection(quality,song.sourceId),root.toString())
        }
        try {
            val low = task("standard")
            val high = task("lossless")
            val tasks = listOf(low,high)
            Files.writeString(root.resolve("catalog.json"),Catalog(CollectionState(),tasks = tasks).json().toString())
            val bin = System.getenv("CODA_TEST_WINDOWS_HOME")?.let { Path.of(it, "bin") } ?: Path.of("/usr/bin")
            DesktopLibrary(root,bin) { _,_,_ -> error("offline") }.use { library ->
                val jobs = library.state.value.downloads
                assertTrue(jobs.all { it.file == null })
                assertEquals(listOf("standard","lossless"),jobs.map { it.quality })
                assertEquals(high.job.file,library.offline(song))
                assertNull(library.offline(song.copy(accountId = "other")))
                assertNull(library.offline(song.copy(installation = "replacement")))
                PluginHost(root.resolve("plugins").toFile(),PluginCipher(ByteArray(32))).use { host ->
                    val gate = Gateway(host,LxRegistry(root.resolve("lx").toFile()))
                    MediaCache(root.resolve("cache").toFile()).use { cache ->
                        Streams(gate,cache) { "standard" }.use { streams ->
                            streams.downloaded = library::downloadedAudio
                            streams.offline = library::offline
                            val exact = downloadChoice(low.job.id)
                            assertEquals(low.job.file,streams.resolve(song,exact,false).url)
                            assertFails { streams.resolve(song.copy(id = "other"),exact,false) }
                            DesktopPlayer(root.toFile(),bin.toFile(),streams) { SilentOutput() }.use { player ->
                                player.playDownloads(jobs,append = true)
                                val queue = withTimeout(5000) { player.state.first { it.queue.size == 2 } }
                                assertEquals(exact,queue.selection)
                                assertNotEquals(queue.queue.first().id,queue.queue.last().id)
                                player.playDownloads(jobs.reversed())
                                player.pause()
                                withTimeout(5000) { player.state.first { !it.playing && it.selection == downloadChoice(high.job.id) } }
                                val options = streams.inventory(song)
                                assertEquals(2,options.size)
                                assertEquals(high.job.file,streams.resolve(song,bestQuality(options)!!.selection,false).url)
                                player.restore(Playback(listOf(QueueItem(song,"slot")),"slot",positionMs = 800))
                                player.switchFor("slot",exact)
                                withTimeout(6000) { player.state.first { it.resolvedPin == exact.pin } }
                                val better = downloadChoice(high.job.id)
                                player.switchFor("slot",better)
                                val ready = withTimeout(6000) { player.state.first { it.resolvedPin == better.pin } }
                                assertFalse(ready.playing)
                                assertEquals(800L,ready.positionMs)
                            }
                            assertFalse(Files.readString(root.resolve("playback.json")).contains("download:"))
                            Files.delete(Path.of(low.job.file!!))
                            assertEquals(high.job.file,library.offline(song))
                            assertFails { streams.resolve(song,exact,false) }
                            assertEquals(high.job.file,streams.resolve(song,Selection(),false).url)
                        }
                    }
                }
            }
        } finally { root.toFile().deleteRecursively() }
    }

    private class SilentOutput : Output {
        override val capacity = 1920
        override fun pending() = 0
        override fun write(pcm: FloatArray, frames: Int) {}
        override fun play(run: Boolean) {}
        override fun close() {}
    }
}

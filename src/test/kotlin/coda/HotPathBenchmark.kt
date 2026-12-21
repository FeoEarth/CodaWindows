// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.core.CollectionState
import coda.core.Download
import coda.core.DownloadStatus
import coda.core.Playlist
import coda.core.Selection
import coda.core.Song
import coda.core.Source
import coda.library.Catalog
import coda.library.Entry
import coda.library.ListeningEvent
import coda.library.Task
import coda.library.TransferSample
import coda.library.listeningJournal
import coda.library.recordTransfer
import coda.library.withProgress
import coda.library.withTransfers
import coda.online.partitionSongRows
import coda.ui.TrackRows
import coda.ui.stableTrackKeys
import coda.ui.trackRowKey
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HotPathBenchmark {
    @Test fun beforeAndAfter() {
        val thread = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean::class.java)
        thread.isThreadCpuTimeEnabled = true
        val songs = List(8_000) { index ->
            Song("local", "track-$index", "歌曲$index", "歌手${index % 400}", "专辑${index % 80}",
                durationMs = 200_000L + index, path = "C:/Music/Album ${index % 80}/$index.flac")
        }
        val entries = songs.map { Entry(it, "d".repeat(64), 4_000_000, 1_700_000_000_000, false) }
        val lists = List(30) { index -> Playlist("list-$index", "歌单$index", songs.subList(index, index + 20)) }
        val event = ListeningEvent("listen-1", songs[0], 1_000, 20_000, 200_000)
        val catalog = Catalog(
            CollectionState(favorites = songs.take(50), history = songs.take(100), playlists = lists),
            entries,
            tasks = listOf(Task(Download("job", songs[0], DownloadStatus.RUNNING), Selection(), "C:/Music/Coda")),
            events = listOf(event),
        )
        val report = StringBuilder()
        fun line(text: String) {
            report.append(text).append('\n')
            println(text)
        }

        repeat(2) { catalog.json().toString(); listeningJournal(catalog.events) }
        val full = median { timed(thread) { catalog.json().toString().toByteArray() } }
        val journal = median { timed(thread) { listeningJournal(catalog.events) } }
        val fullBytes = catalog.json().toString().toByteArray().size
        val journalBytes = listeningJournal(catalog.events).size
        line("listening.songs=8000")
        line("listening.full.cpuMs=${fmt(full.cpuMs)} wallMs=${fmt(full.wallMs)} allocKiB=${fmt(full.allocKiB)} bytes=$fullBytes")
        line("listening.journal.cpuMs=${fmt(journal.cpuMs)} wallMs=${fmt(journal.wallMs)} allocKiB=${fmt(journal.allocKiB)} bytes=$journalBytes")
        assertTrue(journal.wallMs * 8 < full.wallMs, "journal wall ${journal.wallMs} full ${full.wallMs}")
        assertTrue(journal.allocKiB * 8 < full.allocKiB, "journal alloc ${journal.allocKiB} full ${full.allocKiB}")
        assertTrue(journalBytes * 20 < fullBytes, "journal bytes $journalBytes full $fullBytes")

        // Measure in-memory progress, including the task merge, without filesystem latency.
        val history = List(999) { index ->
            Task(Download("done-$index", songs[index], DownloadStatus.COMPLETE), Selection(), "C:/Music/Coda")
        }
        val downloads = catalog.copy(tasks = history + catalog.tasks)
        val view = downloads.projection()
        val ticks = 400
        val expected = view.downloads.last().copy(bytes = ticks * 1024L, total = 8_000_000)
        fun snapshotRun(): Timed {
            val state = MutableStateFlow(view)
            val result = timed(thread) {
                repeat(ticks) { step ->
                    state.value = state.value.withProgress("job", (step + 1L) * 1024, expected.total)
                }
            }
            assertEquals(expected, state.value.downloads.last())
            return result
        }
        fun transferRun(mergeEveryTick: Boolean): Timed {
            val progress = MutableStateFlow(emptyMap<String, TransferSample>())
            var current = downloads
            val result = timed(thread) {
                repeat(ticks) { step ->
                    val sample = TransferSample((step + 1L) * 1024, expected.total)
                    progress.recordTransfer("job", sample)
                    if (mergeEveryTick) current = current.withTransfers(mapOf("job" to sample))
                }
                current = current.withTransfers(progress.value)
            }
            assertEquals(expected, current.tasks.last().job)
            assertEquals(expected.bytes, progress.value.getValue("job").bytes)
            return result
        }
        repeat(2) { snapshotRun(); transferRun(true); transferRun(false) }
        line("download.ticks=$ticks tasks=${downloads.tasks.size}")
        fun logTransfer(name: String, sample: Timed) {
            line("download.$name.cpuMs=${fmt(sample.cpuMs)} wallMs=${fmt(sample.wallMs)} allocKiB=${fmt(sample.allocKiB)}")
        }
        logTransfer("snapshot", median { snapshotRun() })
        logTransfer("mergeEveryTick", median { transferRun(true) })
        logTransfer("mergeOnSave", median { transferRun(false) })

        val library = songs
        val inserted = listOf(songs[0].copy(id = "new")) + library
        val shifted = library.size
        val stableBefore = stableTrackKeys(library).toSet()
        val stableAfter = stableTrackKeys(inserted)
        val kept = stableAfter.count { it in stableBefore }
        line("list.songs=${library.size}")
        line("list.indexKeysRewritten=$shifted")
        line("list.stableKeysRewritten=${stableAfter.size - kept}")
        assertEquals(1, stableAfter.size - kept)

        // Rebuild the same lazy layout 20 times, querying 40 two-column keys each time.
        fun listRun(reuse: Boolean): Timed {
            val rows = TrackRows(library)
            var checksum = 0
            val result = timed(thread) {
                repeat(20) { pass ->
                    val keys = if (reuse) rows.identities else stableTrackKeys(library)
                    repeat(40) { index -> checksum += trackRowKey(keys, pass * 40 + index, 2).hashCode() }
                }
            }
            assertEquals((0 until 800).sumOf { trackRowKey(rows.identities, it, 2).hashCode() }, checksum)
            return result
        }
        val rebuild = median { listRun(false) }
        val reuse = median { listRun(true) }
        line("list.rebuild.cpuMs=${fmt(rebuild.cpuMs)} allocKiB=${fmt(rebuild.allocKiB)}")
        line("list.reuse.cpuMs=${fmt(reuse.cpuMs)} allocKiB=${fmt(reuse.allocKiB)}")

        val sources = List(8) { index ->
            Source("source-$index", "平台$index", "plugin", setOf("getLikedSongs"), account = "acc", installation = "inst")
        }
        val visible = List(40) { index -> "source-${index % sources.size}" }
        val passes = 50
        repeat(3) { visible.forEach { id -> sources.find { it.id == id } } }
        val linear = median {
            timed(thread) {
                repeat(passes) { visible.forEach { id -> sources.find { it.id == id } } }
            }
        }
        val index = sources.associateBy { it.id }
        val indexed = median {
            timed(thread) {
                repeat(passes) { visible.forEach { id -> index[id] } }
            }
        }
        line("lookup.rows=40 passes=$passes sources=${sources.size}")
        line("lookup.linear.cpuMs=${fmt(linear.cpuMs)} wallMs=${fmt(linear.wallMs)} allocKiB=${fmt(linear.allocKiB)}")
        line("lookup.index.cpuMs=${fmt(indexed.cpuMs)} wallMs=${fmt(indexed.wallMs)} allocKiB=${fmt(indexed.allocKiB)}")
        assertTrue(indexed.wallMs < linear.wallMs, "index ${indexed.wallMs} linear ${linear.wallMs}")

        // Measure only the classification step, excluding plugin I/O and metadata decoding.
        val payload = List(8_000) { i ->
            when {
                i % 50 == 0 -> JSONObject().put("fileName", "file-$i")
                i % 5 == 0 -> JSONObject().put("song", JSONObject().put("id", i))
                else -> JSONObject().put("id", i)
            }
        }
        fun originalPartition(): Pair<List<JSONObject>, List<JSONObject>> {
            val tracks = payload.filter { it.has("id") || it.optJSONObject("song") != null }
            return tracks to payload.filterNot { it in tracks }
        }
        val expectedPartition = originalPartition()
        repeat(3) { assertEquals(expectedPartition, partitionSongRows(payload)) }
        val scanned = median { timed(thread) { assertEquals(160, originalPartition().second.size) } }
        val partitioned = median { timed(thread) { assertEquals(160, partitionSongRows(payload).second.size) } }
        line("catalog.rows=${payload.size} files=${expectedPartition.second.size}")
        line("catalog.scan.cpuMs=${fmt(scanned.cpuMs)} wallMs=${fmt(scanned.wallMs)} allocKiB=${fmt(scanned.allocKiB)}")
        line("catalog.partition.cpuMs=${fmt(partitioned.cpuMs)} wallMs=${fmt(partitioned.wallMs)} allocKiB=${fmt(partitioned.allocKiB)}")

        // Offline queue lookup only. No disk access, download checks or decoding.
        val pending = List(512) { i -> songs[i].copy(id = "stale-$i", path = null) } + songs.last()
        fun priorPath(track: Song): String? {
            val entry = catalog.entriesByKey[track.key]?.takeIf { it.song.sameIdentity(track) }
                ?: catalog.entries.firstOrNull { it.song.sameIdentity(track) }
            return if (entry?.missing == true) null else entry?.song?.path ?: track.path
        }
        repeat(3) { assertEquals(pending.map(::priorPath), pending.map(catalog::localPath)) }
        val fallback = median { timed(thread) { assertEquals(songs.last().path, pending.firstNotNullOf(::priorPath)) } }
        val byKey = median { timed(thread) { assertEquals(songs.last().path, pending.firstNotNullOf(catalog::localPath)) } }
        line("offline.songs=${songs.size} misses=${pending.size - 1}")
        line("offline.fallback.cpuMs=${fmt(fallback.cpuMs)} wallMs=${fmt(fallback.wallMs)} allocKiB=${fmt(fallback.allocKiB)}")
        line("offline.byKey.cpuMs=${fmt(byKey.cpuMs)} wallMs=${fmt(byKey.wallMs)} allocKiB=${fmt(byKey.allocKiB)}")
        line(raster(thread))
        val out = java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "coda-hot-path-benchmark.txt")
        java.nio.file.Files.writeString(out, report.toString())
        line("report=$out")
    }

    private fun raster(thread: com.sun.management.ThreadMXBean): String = try {
        val bitmap = org.jetbrains.skia.Bitmap()
        check(bitmap.allocN32Pixels(320, 180))
        val image = org.jetbrains.skia.Image.makeFromBitmap(bitmap)
        val frames = 45
        org.jetbrains.skia.Surface.makeRasterN32Premul(960, 540).use { surface ->
            val canvas = surface.canvas
            val destination = org.jetbrains.skia.Rect.makeWH(320f, 180f)
            val redraw = median {
                timed(thread) {
                    repeat(frames) {
                        canvas.clear(0)
                        repeat(24) { canvas.drawImageRect(image, destination) }
                    }
                }
            }
            val cached = median {
                timed(thread) {
                    repeat(frames) {
                        canvas.clear(0)
                        canvas.drawImageRect(image, destination)
                    }
                }
            }
            "raster.frames=$frames redraw24.cpuMs=${fmt(redraw.cpuMs)} wallMs=${fmt(redraw.wallMs)} allocKiB=${fmt(redraw.allocKiB)} " +
                "cached1.cpuMs=${fmt(cached.cpuMs)} wallMs=${fmt(cached.wallMs)} allocKiB=${fmt(cached.allocKiB)}"
        }
    } catch (failure: Throwable) {
        "raster.unavailable=${failure.javaClass.simpleName}:${failure.message?.replace('\n', ' ')?.take(180)}"
    }
}

private class Timed(val wallMs: Double, val cpuMs: Double, val allocKiB: Double)

private fun timed(thread: com.sun.management.ThreadMXBean, block: () -> Unit): Timed {
    val id = Thread.currentThread().threadId()
    val cpu0 = thread.getThreadCpuTime(id)
    val alloc0 = thread.getThreadAllocatedBytes(id)
    val start = System.nanoTime()
    block()
    val wall = (System.nanoTime() - start) / 1_000_000.0
    val cpu = (thread.getThreadCpuTime(id) - cpu0) / 1_000_000.0
    val alloc = (thread.getThreadAllocatedBytes(id) - alloc0) / 1024.0
    return Timed(wall, cpu, alloc)
}

private fun median(sample: () -> Timed): Timed {
    val runs = List(5) { sample() }.sortedBy { it.wallMs }
    return runs[runs.size / 2]
}

private fun fmt(value: Double) = String.format(Locale.US, "%.3f", value)

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.Writer
import java.nio.file.*

internal data class Entry(val song: Song, val digest: String, val size: Long, val modified: Long, val missing: Boolean,
    val hidden: Boolean = false, val edited: Boolean = false, val custom: Boolean = false)
internal data class Task(val job: Download, val selection: Selection, val directory: String, val digest: String = "", val exportable: Boolean = false,
                         val waitingForCost: Boolean = false, val storageId: String? = null)
// Download jobs and the visible state are both updated under the library's
// writer lock. Preserve scan previews and projected fields such as masked paths.
internal fun CollectionState.withProgress(id: String, bytes: Long, total: Long): CollectionState {
    val i = downloads.indexOfFirst { it.id == id }
    if (i < 0) return this
    val current = downloads[i]
    if (current.status != DownloadStatus.RUNNING || (current.bytes == bytes && current.total == total)) return this
    val updated = downloads.toMutableList()
    updated[i] = current.copy(bytes = bytes, total = total)
    return copy(downloads = updated)
}

internal data class Catalog(
    val view: CollectionState,
    override val entries: List<Entry> = emptyList(),
    val tasks: List<Task> = emptyList(),
    override val events: List<ListeningEvent> = emptyList(),
    val ledger: JSONObject = JSONObject(),
    override val remote: List<ListeningEvent> = emptyList(),
    override val clearedAt: Long = 0,
    override val disabled: Set<String> = setOf("profiles", "packages"),
    val pendingDigests: Map<String, String> = emptyMap(),
    // Journals belong to one full save. Legacy catalogs and their journals both use "".
    val generation: String = "",
) : LibraryDetails {
    // A cleanup visits every completed download. Group once per immutable
    // snapshot, without retaining a second set of Song keys or caching file
    // existence. Keep original order for ties in download quality.
    private val bySongId by lazy {
        tasks.asSequence().filter { it.job.status == DownloadStatus.COMPLETE }.groupBy { it.job.song.id }
    }

    val entriesByKey by lazy { entries.associateBy { it.song.key } }
    val activeByKey by lazy { entries.asSequence().filterNot { it.missing }.associateBy { it.song.key } }

    // Song.key includes the exact same fields as sameIdentity. A queue may
    // contain thousands of unlinked local rows. Never rescan on an index miss.
    override fun localPath(song: Song): String? {
        val entry = entriesByKey[song.key] ?: return song.path
        if (entry.missing) return null
        return entry.song.path ?: song.path
    }

    fun downloadCandidates(song: Song): List<Task> =
        if (tasks.size < 64) tasks else bySongId[song.id].orEmpty()

    fun projection() = visibleState(null, null)

    // Listening checkpoints replace events only. Keep the lists the shell already
    // shows so a 15s save does not copy every song or invalidate the library.
    fun visibleState(prior: Catalog?, shown: CollectionState?): CollectionState {
        if (prior != null && shown != null && entries === prior.entries && tasks === prior.tasks &&
            view === prior.view) return shown
        // A cancelled scan can leave a preview in shown.local without changing entries.
        val local = if (prior != null && shown != null && entries === prior.entries &&
            !(prior.view.scanning && !view.scanning)) shown.local
            else entries.filterNot { it.missing || it.hidden }.map { it.song }
        val downloads = if (prior != null && shown != null && tasks === prior.tasks) shown.downloads
            else tasks.map { task -> task.job.copy(file = task.job.file.takeIf { task.exportable },
                quality = task.job.quality.ifBlank { task.selection.quality }) }
        val next = view.copy(local = local, downloads = downloads)
        return if (shown != null && next == shown) shown else next
    }

    fun rebind(updated: List<Entry>): Catalog {
        val songs = updated.associateBy { it.song.key }
        fun rebound(list: List<Song>) = list.map { track ->
            val row = songs[track.key]
            if (row == null || row.missing && track.path == null) track else row.song
        }
        return copy(entries = updated, events = events.map { row ->
            songs[row.track.key]?.let { row.copy(track = it.song) } ?: row
        }, view = view.copy(favorites = rebound(view.favorites),
            history = rebound(view.history), playlists = view.playlists.map { it.copy(songs = rebound(it.songs)) }))
    }

    private fun metadata(json: JSONObject) = json.put("generation", generation).put("clearedAt", clearedAt)
        .put("disabled", JSONArray(disabled)).put("folders", JSONArray(view.folders))
        .put("directory", view.downloadDir).put("syncDir", view.syncDir)

    // Retain the object representation for fixtures and direct format comparisons.
    fun json(): JSONObject = metadata(view.collection()).put("pendingDigests", JSONObject(pendingDigests))
        .put("entries", JSONArray(entries.map { it.row() })).put("downloads", JSONArray(tasks.map { it.row() }))
        .put("ledger", ledger).put("events", events.toEvents()).put("remote", remote.toEvents())

    fun writeJson(writer: Writer) = with(writer) {
        write(metadata(JSONObject().put("format", COLLECTION_FORMAT)).toString().dropLast(1))
        write(",\"pendingDigests\":")
        JSONObject(pendingDigests).write(this)
        write(",\"ledger\":")
        ledger.write(this)
        rows("entries", entries) { entry ->
            songRow(entry.song) {
                write(",\"digest\":")
                JSONObject.quote(entry.digest, this)
                write(",\"size\":${entry.size},\"modified\":${entry.modified},\"missing\":${entry.missing}")
                write(",\"hidden\":${entry.hidden},\"edited\":${entry.edited},\"custom\":${entry.custom}")
            }
        }
        rows("downloads", tasks) { it.row().write(this) }
        rows("events", events) { it.row().write(this) }
        rows("remote", remote) { it.row().write(this) }
        songs("favorites", view.favorites)
        songs("history", view.history)
        rows("playlists", view.playlists) {
            write("{\"id\":")
            JSONObject.quote(it.id, this)
            write(",\"name\":")
            JSONObject.quote(it.name, this)
            songs("songs", it.songs)
            write("}")
        }
        write("}")
    }
}

private const val COLLECTION_FORMAT = "CodaWindows/1"

internal inline fun <T> Writer.rows(name: String, rows: List<T>, encode: (T) -> Unit) {
    write(",\"${name}\":[")
    rows.forEachIndexed { index, row ->
        if (index > 0) write(",")
        encode(row)
    }
    write("]")
}

private fun Writer.songs(name: String, songs: List<Song>) = rows(name, songs) { songRow(it) }

private fun Entry.row() = song.toDiskForJson().put("digest", digest).put("size", size).put("modified", modified)
    .put("missing", missing).put("hidden", hidden).put("edited", edited).put("custom", custom)

private fun Task.row() = with(job) {
    JSONObject().put("song", song.toDiskForJson()).put("id", id).put("status", status.name)
        .put("waitForUnmetered", waitForUnmetered).put("servedQuality", quality)
        .put("bytes", bytes).put("total", total).put("file", file).put("error", error)
        .put("accessIssue", accessIssue?.name)
        .put("directory", directory).put("quality", selection.quality)
        .put("storageId", storageId)
        .put("provider", selection.provider).put("digest", digest).put("exportable", exportable)
}

private fun List<ListeningEvent>.toEvents() = JSONArray(map { it.row() })

internal fun CollectionState.collection(portable: Boolean = false): JSONObject {
    fun List<Song>.rows() = JSONArray(map {
        if (portable && it.sourceId == "local") it.copy(path = null, cover = null).toDiskForJson() else it.toDiskForJson()
    })
    return JSONObject().put("format", COLLECTION_FORMAT)
        .put("favorites", favorites.rows()).put("history", history.rows())
        .put("playlists", JSONArray(playlists.map {
            JSONObject().put("id", it.id).put("name", it.name).put("songs", it.songs.rows())
        }))
}

private inline fun <T> JSONObject.mapRows(key: String, convert: (JSONObject) -> T): List<T> {
    val array = getJSONArray(key)
    return List(array.length()) { convert(array.getJSONObject(it)) }
}

internal fun CollectionState.importCollection(
    json: JSONObject, reader: DiskSongReader = DiskSongReader(), sanitize: (Song) -> Song? = { it },
): CollectionState {
    require(json.getString("format") == COLLECTION_FORMAT)
    fun JSONObject.songs(key: String) = getJSONArray(key).asSequence()
        .mapNotNull { sanitize(reader.read(it as JSONObject)) }.distinctBy { it.key }.toList()
    return copy(favorites = json.songs("favorites"), history = json.songs("history").take(1000),
        playlists = json.mapRows("playlists") { it.playlist(it.songs("songs")) }.checkedPlaylists())
}

private fun JSONObject.playlist(songs: List<Song>): Playlist {
    val id = getString("id")
    require(HandoffCodec.uuid(id))
    return Playlist(id, getString("name"), songs)
}

private fun List<Playlist>.checkedPlaylists(): List<Playlist> {
    val ids = HashSet<String>(size)
    require(all { ids.add(it.id) })
    return this
}

internal const val TRANSFER_JOURNAL_FORMAT = "CodaWindows/transfer-1"

internal fun transferJournal(samples: Map<String, TransferSample>, generation: String = ""): ByteArray {
    val rows = JSONObject()
    for ((id, sample) in samples) rows.put(id, JSONObject().put("bytes", sample.bytes).put("total", sample.total))
    return JSONObject().put("format", TRANSFER_JOURNAL_FORMAT).put("generation", generation).put("tasks", rows)
        .toString().toByteArray(Charsets.UTF_8)
}

internal fun parseTransferJournal(bytes: ByteArray, generation: String = ""): Map<String, TransferSample>? = try {
    JSONObject(bytes.toString(Charsets.UTF_8)).transfers(generation)
} catch (_: Exception) {
    null
}

private fun JSONObject.transfers(generation: String): Map<String, TransferSample>? =
    if (optString("format") != TRANSFER_JOURNAL_FORMAT || optString("generation") != generation) null
    else {
        val rows = optJSONObject("tasks") ?: JSONObject()
        buildMap {
            for (id in rows.keySet()) {
                val row = rows.optJSONObject(id) ?: continue
                put(id, TransferSample(row.optLong("bytes"), row.optLong("total")))
            }
        }
    }

internal fun Catalog.withTransfers(samples: Map<String, TransferSample>): Catalog {
    if (samples.isEmpty()) return this
    var changed = false
    val next = tasks.map { task ->
        // On restart readCatalog requeues interrupted downloads. Final sizes belong to the published files.
        if (task.job.status != DownloadStatus.RUNNING && task.job.status != DownloadStatus.QUEUED) return@map task
        val sample = samples[task.job.id] ?: return@map task
        if (task.job.bytes == sample.bytes && task.job.total == sample.total) task
        else {
            changed = true
            task.copy(job = task.job.copy(bytes = sample.bytes, total = sample.total))
        }
    }
    return if (changed) copy(tasks = next) else this
}

internal fun loadLibraryFiles(catalog: Path, journal: Path, transfer: Path? = null): Catalog =
    loadLibraryFiles(catalog, ListeningJournal(journal), transfer)

internal fun loadLibraryFiles(catalog: Path, journal: ListeningJournal, transfer: Path?): Catalog {
    val listened = journal.restore(readCatalog(catalog))
    if (transfer == null || Files.notExists(transfer)) return listened
    val samples = try {
        transfer.readJson().transfers(listened.generation)
    } catch (_: Exception) {
        null
    } ?: return listened
    return listened.withTransfers(samples)
}

// Missing files on a verified disk can be retried. A disconnected disk keeps
// its completed jobs, even if a different volume now occupies the same path.
internal fun Catalog.checkOfflineFiles(storage: StoragePaths?): Catalog {
    if (storage == null || tasks.none { it.storageId != null }) return this
    val verified = mutableMapOf<String,Result<Path>>()
    var changed = false
    val checked = tasks.map { task ->
        val id = task.storageId ?: return@map task
        if (task.exportable || task.job.status != DownloadStatus.COMPLETE) return@map task
        val dir = verified.getOrPut(id) { runCatching { storage.offline(id) } }.getOrNull() ?: return@map task
        val file = dir.resolve("${task.job.id}.media")
        if (task.job.file?.storedPathOrNull() != file || !Files.notExists(file,LinkOption.NOFOLLOW_LINKS)) return@map task
        changed = true
        task.copy(job = task.job.copy(status = DownloadStatus.FAILED, file = null, error = "下载文件已移走"))
    }
    return if (changed) copy(tasks = checked) else this
}

private fun DiskSongReader.task(it: JSONObject): Task {
    val job = Download(it.getString("id"), read(it.getJSONObject("song")), DownloadStatus.valueOf(it.getString("status")),
        it.optLong("bytes"), it.optLong("total"), it.opt("file") as? String, it.opt("error") as? String,
        it.optBoolean("waitForUnmetered"),it.optString("servedQuality"),
        if (it.getString("status") == "FAILED") AccessIssue.entries.firstOrNull { issue -> issue.name == it.optString("accessIssue") }
        else null)
    require(HandoffCodec.uuid(job.id))
    val storageId = it.opt("storageId") as? String
    val completedFile = if (job.status == DownloadStatus.COMPLETE) job.file?.storedPathOrNull() else null
    val next = when {
        job.status == DownloadStatus.RUNNING || job.status == DownloadStatus.WAITING -> job.copy(status = DownloadStatus.QUEUED)
        job.status == DownloadStatus.COMPLETE && completedFile == null ->
            job.copy(status = DownloadStatus.FAILED, file = null, error = "下载文件路径无效")
        // A removable private store can be disconnected at startup. Validate
        // its marker and exact file again at access time rather than losing the job.
        completedFile != null && (storageId == null || it.optBoolean("exportable")) && !Files.isRegularFile(completedFile) ->
            job.copy(status = DownloadStatus.FAILED, error = "下载文件已移走")
        else -> job
    }
    return Task(next, Selection(it.optString("quality"), it.optString("provider")), it.getString("directory"),
        it.optString("digest"), it.optBoolean("exportable"),storageId = storageId)
}

private fun DiskSongReader.entry(it: JSONObject) =
    Entry(read(it), it.getString("digest"), it.getLong("size"), it.getLong("modified"), it.getBoolean("missing"),
        it.optBoolean("hidden"), it.optBoolean("edited"), it.optBoolean("custom"))

private class CatalogReader(private val tokens: JSONTokener) {
    private val reader = DiskSongReader()

    private inline fun <T> rows(convert: (JSONObject) -> T) =
        tokens.readItems { convert(tokens.nextValue() as JSONObject) }

    private fun songs() = rows(reader::read).distinctBy { it.key }

    // Even a single playlist can hold the entire library.
    private fun playlist(): Playlist {
        val meta = JSONObject()
        var tracks: List<Song>? = null
        tokens.readFields { name ->
            if (name == "songs") tracks = songs() else meta.put(name, tokens.nextValue())
        }
        return meta.playlist(requireNotNull(tracks))
    }

    fun read(): Catalog {
        val meta = JSONObject()
        var favorites: List<Song>? = null
        var history: List<Song>? = null
        var playlists: List<Playlist>? = null
        var entries: List<Entry>? = null
        var tasks: List<Task>? = null
        var events: List<ListeningEvent>? = null
        var remote: List<ListeningEvent>? = null
        tokens.readFields { name ->
            when (name) {
                "favorites" -> favorites = songs()
                "history" -> history = songs().take(1000)
                "playlists" -> playlists = tokens.readItems { playlist() }.checkedPlaylists()
                "entries" -> entries = rows(reader::entry)
                "downloads" -> tasks = rows(reader::task)
                "events" -> events = rows(reader::event)
                "remote" -> remote = rows(reader::event)
                else -> meta.put(name, tokens.nextValue())
            }
        }
        require(meta.getString("format") == COLLECTION_FORMAT)
        val state = CollectionState(favorites = requireNotNull(favorites), history = requireNotNull(history),
            playlists = requireNotNull(playlists), folders = meta.getJSONArray("folders").map { it as String },
            downloadDir = meta.getString("directory"), syncDir = meta.optString("syncDir"))
        return Catalog(state, requireNotNull(entries), requireNotNull(tasks), requireNotNull(events), meta.getJSONObject("ledger"),
            requireNotNull(remote), meta.optLong("clearedAt"),
            meta.optJSONArray("disabled")?.filterIsInstance<String>()?.toSet() ?: setOf("profiles", "packages"),
            meta.digests("pendingDigests"), meta.optString("generation"))
    }
}

internal fun readCatalog(path: Path): Catalog {
    if (Files.notExists(path)) return Catalog(CollectionState(
        downloadDir = defaultDownloadFolder().toString()))
    return path.readLibraryDocument { CatalogReader(it).read() }
}

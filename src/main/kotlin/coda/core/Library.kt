// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

import kotlinx.coroutines.flow.StateFlow

data class Playlist(val id: String, val name: String, val songs: List<Song>)
data class ScanFailure(val path: String, val reason: String)
data class ScanReport(
    val songs: List<Song>, val added: Int, val updated: Int, val skipped: Int,
    val failures: List<ScanFailure>, val missing: Int,
)
sealed interface BackupSource {
    data class File(val path: String) : BackupSource
    data object Previous : BackupSource
}

@ConsistentCopyVisibility
data class RestorePreview internal constructor(
    val favorites: Int, val history: Int, val playlists: Int,
    val matched: Int, val unresolved: Int, internal val fingerprint: String,
)
enum class DownloadStatus { QUEUED, WAITING, RUNNING, PAUSED, FAILED, COMPLETE }
data class Download(
    val id: String, val song: Song, val status: DownloadStatus,
    val bytes: Long = 0, val total: Long = 0, val file: String? = null, val error: String? = null,
    val waitForUnmetered: Boolean = false, val quality: String = "",
    val accessIssue: AccessIssue? = null,
)
data class CollectionState(
    val local: List<Song> = emptyList(), val favorites: List<Song> = emptyList(),
    val history: List<Song> = emptyList(), val playlists: List<Playlist> = emptyList(),
    val downloads: List<Download> = emptyList(), val folders: List<String> = emptyList(),
    val downloadDir: String = "", val scanning: Boolean = false, val error: String? = null,
    val devices: List<String> = emptyList(), val syncDir: String = "",
    val scanWarning: String? = null,
)
// Only the task list needs every byte count. The rest of the UI and the
// offline-metadata observer still need moves, state changes and complete files.
internal fun sameDownloadContent(previous: List<Download>, next: List<Download>): Boolean {
    if (previous === next) return true
    return previous.size == next.size && previous.indices.all { i ->
        val a = previous[i]
        val b = next[i]
        a === b || a == b || (a.status == DownloadStatus.RUNNING &&
            a.copy(bytes = b.bytes, total = b.total) == b)
    }
}

interface Library : AutoCloseable {
    val state: StateFlow<CollectionState>
    suspend fun scan(paths: List<String> = emptyList()): List<Song>
    suspend fun scanReport(paths: List<String>): ScanReport
    suspend fun removeFolder(path: String)
    suspend fun favorite(song: Song, enabled: Boolean)
    suspend fun favorite(songs: List<Song>, enabled: Boolean)
    suspend fun played(song: Song)
    suspend fun clearHistory()
    suspend fun createPlaylist(name: String): String
    suspend fun renamePlaylist(id: String, name: String)
    suspend fun deletePlaylist(id: String)
    suspend fun add(id: String, songs: List<Song>)
    suspend fun remove(id: String, song: Song)
    suspend fun remove(id: String, songs: List<Song>)
    suspend fun download(song: Song, selection: Selection = Selection(), waitForUnmetered: Boolean = false)
    suspend fun pauseDownload(id: String)
    suspend fun retryDownload(id: String, waitForUnmetered: Boolean? = null)
    /** A transfer may have completed since the confirmation opened. */
    suspend fun cancelDownload(id: String): Boolean
    suspend fun deleteDownload(id: String, deleteFile: Boolean)
    suspend fun downloadDir(path: String)
    fun offline(song: Song): String?
    suspend fun clearCache()
    suspend fun backup(file: String)
    suspend fun previewRestore(source: BackupSource): RestorePreview
    suspend fun restore(source: BackupSource, expected: RestorePreview? = null)
    suspend fun previewRestore(file: String) = previewRestore(BackupSource.File(file))
    suspend fun restore(file: String, expected: RestorePreview? = null) = restore(BackupSource.File(file), expected)
    suspend fun sync(directory: String)
    suspend fun receive(deviceID: String): Playback
}

// The download id is device-local. Only the resolver receives the physical path.
internal data class DownloadedAudio(val id: String, val path: String, val quality: String)
internal fun downloadChoice(id: String) = Selection(provider = "local",pin = "download:$id")

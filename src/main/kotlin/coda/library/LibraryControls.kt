// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.Account
import coda.core.Library
import coda.core.ScanReport
import coda.core.Selection
import coda.core.Song
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.nio.file.Path

/** Byte counts while a transfer is running. They are not part of the library snapshot. */
internal data class TransferSample(val bytes: Long, val total: Long)

internal fun MutableStateFlow<Map<String, TransferSample>>.recordTransfer(id: String, sample: TransferSample) {
    update { current -> if (current[id] == sample) current else current + (id to sample) }
}

/** Read-only data for the library panels. The catalog remains the only write model. */
internal interface LibraryDetails {
    val entries: List<Entry>
    val events: List<ListeningEvent>
    val remote: List<ListeningEvent>
    val clearedAt: Long
    val disabled: Set<String>

    /** Resolve the catalog link without opening files or checking the disk. */
    fun localPath(song: Song): String?
}

private val noTransferProgress = MutableStateFlow(emptyMap<String, TransferSample>())

internal interface LibraryControls : Library {
    val snapshots: StateFlow<LibraryDetails>
    val transferProgress: StateFlow<Map<String, TransferSample>>
        get() = noTransferProgress

    suspend fun enqueueDownloads(requests: List<Pair<Song, Selection>>, waitForUnmetered: Boolean): DownloadBatch
    suspend fun pauseDownloads(ids: Set<String>): Int
    suspend fun cancelDownloads(ids: Set<String>): DownloadRemoval
    suspend fun retryDownloads(ids: Set<String>, waitForUnmetered: Boolean?): Int

    suspend fun linkLocal(
        pending: Song,
        file: String,
    )

    suspend fun retryScan(paths: List<String>): ScanReport

    suspend fun hidden(song: Song, value: Boolean) = setHidden(setOf(song.key), value)

    suspend fun setHidden(keys: Set<String>, value: Boolean)

    suspend fun updateLocal(
        song: Song,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        art: Path? = null,
        reset: Boolean = false,
    )

    suspend fun clearListening()

    val deviceProfiles: StateFlow<List<String>>
    val sharedPlugins: StateFlow<List<PackageCandidate>>

    val handoffs: Flow<Map<String, String>>

    suspend fun syncDomain(
        key: String,
        enabled: Boolean,
    )

    suspend fun connectDrive(
        storage: () -> SyncStorage,
        active: () -> Boolean,
        commit: () -> Unit,
    )

    suspend fun sharePlaylist(playlist: coda.core.Playlist, destination: String)

    suspend fun reviewPlugin(candidate: PackageCandidate)

    fun accountDestination(): String

    suspend fun reviewAccounts(destination: String): AccountReview

    suspend fun publishAccount(
        review: AccountReview,
        account: Account,
    )

    suspend fun receiveAccount(
        review: AccountReview,
        account: Account,
    )

    suspend fun withdrawAccount(
        review: AccountReview,
        account: Account,
    )
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.cloud.DriveSession
import coda.core.Online
import coda.core.Playback
import coda.core.Song
import coda.library.LibraryControls
import coda.library.StorageArea
import coda.library.StorageSnapshot
import coda.lyrics.LyricControls
import coda.online.ArtworkSource
import coda.online.LoginSharing
import coda.playback.PlaybackControls
import coda.update.UpdateStore
import kotlinx.coroutines.flow.StateFlow
import java.util.prefs.Preferences

// The desktop joins feature contracts. Shared models in core stay independent of the client.
internal interface Desktop : ArtworkSource {
    suspend fun checkLxLatency(
        song: Song,
        id: String,
    ): Long

    fun canMatch(source: String): Boolean = false

    suspend fun prepareSearch(sources: List<String>) {}

    fun transferIdentity(source: String): Triple<String, Long, String>

    suspend fun validateTransfer(source: String): Boolean

    fun transferAppend(source: String): Boolean

    suspend fun storage(): StorageSnapshot
    suspend fun storageLocation(areas: Set<StorageArea>, parent: String?)
    suspend fun undoStorageLocation(area: StorageArea)
    val playbackCacheMiB: StateFlow<Int>

    suspend fun clearCache(kind: StorageArea)

    val player: PlaybackControls
    val library: LibraryControls
    val online: Online
    val preferences: Preferences
    val lyrics: LyricControls
    val logins: LoginSharing
    val drive: DriveSession
    val log: Diagnostics
    val updates: UpdateStore

    suspend fun cover(song: Song): ByteArray?

    suspend fun restore(playback: Playback)

    var autoStart: Boolean

    val registeredKeys: StateFlow<Int?>
    fun hotkeys(enabled: Boolean): Boolean

    fun webVersion(): String?

    fun installWeb()

    suspend fun exportLogs(file: String)

    fun quit()
}

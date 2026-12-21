// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import coda.Diagnostics
import coda.core.Song
import coda.core.Source
import kotlinx.coroutines.flow.Flow

// Installation, revision and account together bind searches and cached candidates.
internal typealias LyricIdentity = Triple<String, Long, String>

internal interface LyricProviders {
    val log: Diagnostics?

    /** Emits the current registry on collection, followed by updates. */
    val lyricSources: Flow<List<Source>>

    fun source(id: String): Source

    fun snapshot(id: String): LyricIdentity

    fun mayMatchLyrics(id: String): Boolean

    suspend fun fetchLyrics(
        song: Song,
        expected: LyricIdentity,
    ): TrackLyrics?
}

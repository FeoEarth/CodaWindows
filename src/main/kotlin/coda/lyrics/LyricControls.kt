// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import kotlinx.coroutines.flow.StateFlow

internal class LyricViewport(lines: List<LyricLine>) {
    val rows = lyricDisplayRows(lines)
    val timeline = LyricPlaybackTimeline(rows)
}

private val emptyViewport = LyricViewport(emptyList())

internal data class Transcript(
    val songKey: String = "",
    val lines: List<LyricLine> = emptyList(),
    val plain: String? = null,
    val instrumental: Boolean = false,
    val source: String = "",
    val offsetMs: Long = 0,
    val loading: Boolean = false,
    val error: String? = null,
) {
    // Share the same immutable lookup across the player, sidebar and desktop
    // window. Its lifetime ends with this transcript, including on sign-out.
    val viewport by lazy { if (lines.isEmpty()) emptyViewport else LyricViewport(lines) }
}

internal interface LyricControls {
    val state: StateFlow<Transcript>
    val target: StateFlow<LyricTarget?>

    fun mayMatch(source: String): Boolean

    fun reload()

    fun offset(
        expected: LyricTarget,
        ms: Long,
    )

    suspend fun search(
        expected: LyricTarget,
        source: String,
        query: String,
    ): LyricResults

    suspend fun prefer(
        expected: LyricTarget,
        source: String,
    )

    suspend fun choose(
        results: LyricResults,
        hit: LyricHit,
    )
}

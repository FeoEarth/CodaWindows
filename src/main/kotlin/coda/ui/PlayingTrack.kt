// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.*
import coda.core.Category
import coda.core.Playback
import coda.core.Song
import java.text.Normalizer

internal val Route.hasTrackLocator get() = page == Page.Playlist || page == Page.Likes ||
    page == Page.Detail && (entry?.category in setOf(Category.PLAYLIST, Category.ALBUM) || member == "getLikedSongs")

private fun String.creditKey() = Normalizer.normalize(this, Normalizer.Form.NFKC)
    .filterNot(Char::isWhitespace).lowercase()

// Only for navigation. A metadata match never grants access to a different source.
internal fun playingTrackIndex(songs: List<Song>, playback: Playback): Int {
    val song = playback.song ?: return -1
    fun Song.exact() = sameIdentity(song) && (installation == song.installation ||
        installation.isEmpty() || song.installation.isEmpty())
    val slot = playback.queue.indexOfFirst { it.id == playback.currentId }
    if (songs.size == playback.queue.size && songs.getOrNull(slot)?.exact() == true) return slot
    val instance = songs.indexOfFirst { it === song }
    if (instance >= 0) return instance
    val exact = songs.indexOfFirst { it.exact() }
    if (exact >= 0 || song.artist.isBlank() || song.title.isBlank()) return exact
    val title = song.title.creditKey()
    val artist = song.artist.creditKey()
    return songs.indexOfFirst { it.sourceId != song.sourceId && it.title.creditKey() == title &&
        it.artist.creditKey() == artist }
}

internal fun CollectionLayout.trackRow(index: Int, prefix: Int) = inlineHeader + prefix + index / columns

// A click can outlive a filter calculation or page fetch. Consume it only once
// the visible ordering is known. Stop on a stalled cursor or a failed request.
@Composable
internal fun Session.LocateTrack(visible: List<Song>?, all: List<Song>, request: Request? = null,
                                 found: (Int) -> Unit) {
    val r = route
    if (!r.locating || visible == null || request?.loading == true) return
    LaunchedEffect(r, visible, request?.round) {
        val playback = player.state.value
        val index = playingTrackIndex(visible, playback)
        when {
            playback.song == null -> notify("当前没有播放歌曲")
            index >= 0 -> found(index)
            r.flowFilter.isNotEmpty() && playingTrackIndex(all, playback) >= 0 -> {
                r.clearFlowFilter()
                return@LaunchedEffect
            }
            request?.error != null -> notify("歌单加载失败，请重试")
            request?.page?.more == true && request.advanced -> {
                request.more()
                return@LaunchedEffect
            }
            request?.page?.more == true -> notify("在已加载的歌曲中未找到当前播放")
            else -> notify("当前播放的歌曲不在此歌单中")
        }
        r.locating = false
    }
}

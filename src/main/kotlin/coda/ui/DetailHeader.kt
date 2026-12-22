// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 MusicLibraryHeaderLayout, PlaylistDetailHero and PlaylistPrimaryActions.
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import kotlin.math.roundToInt
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import coda.core.*
import java.time.Instant
import java.time.ZoneId

internal fun detailArtworkSize(width: Float): Float =
    if (width < 700) (width * .28f).coerceIn(112f, 200f) else (width * .30f).coerceIn(200f, 240f)

private val paneTextAndActions = 228.dp

internal fun paneArtworkSize(innerWidth: Float, height: Float, search: Boolean): Float {
    val chrome = if (search) 76f else 24f
    val textAndActions = if (height < 480f) 196f else paneTextAndActions.value
    return minOf(280f, (innerWidth * .86f).roundToInt().toFloat(), height - chrome - textAndActions).coerceAtLeast(112f)
}

// Center within the space needed by the cover and controls. On tall screens
// centering in the whole pane can put the cover below the last visible song.
internal fun paneHeaderHeight(height: Dp, cover: Dp, search: Boolean): Dp {
    val reserved = if (search) 76.dp else 32.dp
    return (height - reserved).coerceIn(0.dp, cover + paneTextAndActions)
}

internal fun detailMetadata(entry: Entry?, songs: List<Song>, more: Boolean): String {
    val raw = entry?.raw.jsonObjectOrNull()
    fun positive(key: String) = raw?.optLong(key)?.takeIf { it > 0 }
    if (entry?.category == Category.ARTIST) {
        val total = positive("songCount") ?: positive("musicSize")
        val albums = positive("albumCount") ?: positive("albumSize")
        return listOfNotNull(total?.let { "$it 首歌曲" } ?: songs.size.takeIf { it > 0 }?.let { "已载入 $it 首歌曲" },
            albums?.let { "$it 张专辑" }).joinToString(" · ")
    }
    val plays = entry?.let(::playlistCount)
    val count = positive("trackCount")?.coerceAtLeast(songs.size.toLong())
    val minutes = songs.sumOf { it.durationMs.coerceAtLeast(0) } / 60_000
    val complete = !more && (count == null || count == songs.size.toLong())
    return listOfNotNull(
        when {
            entry?.category == Category.PLAYLIST && !more && !complete && songs.isNotEmpty() -> "已载入 ${songs.size} 首歌曲"
            count != null -> "$count 首歌曲"
            more -> "已载入 ${songs.size} 首歌曲"
            songs.isNotEmpty() || entry == null -> "${songs.size} 首歌曲"
            else -> null
        },
        when {
            plays != null -> "$plays 次播放"
            !complete || minutes <= 0 || songs.any { it.durationMs <= 0 } -> null
            minutes >= 60 -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
            else -> "$minutes 分钟"
        },
        (positive("releaseDate") ?: positive("publishTime"))?.takeIf { it in 100_000_000_000L..4_102_444_800_000L }
            ?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate().toString() }
    ).joinToString(" · ")
}

@Composable
internal fun Session.DetailHeader(
    title: String,
    subtitle: String,
    metadata: String,
    image: Song?,
    artist: Boolean,
    tracks: List<Song>,
    loading: Boolean,
    leading: @Composable (Int) -> Unit,
    extra: List<Pair<String, () -> Unit>>,
    selectAll: (() -> Unit)? = null,
    downloads: List<Download>? = null,
    hasSearch: Boolean = !artist,
) {
    val lists by library.state.collectAsState()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp)) {
        val pane = LocalDetailPaneHeight.current
        val cover = if (pane == null) detailArtworkSize(maxWidth.value).dp
            else paneArtworkSize(maxWidth.value, pane.value, hasSearch).dp
        val narrow = if (pane == null) maxWidth < 700.dp else pane < 480.dp
        val stacked = maxWidth < 480.dp
        val hit = if (narrow) 44 else 56
        val info: @Composable () -> Unit = {
            Text(title, fontSize = if (narrow) 19.sp else 21.sp, fontWeight = FontWeight.SemiBold,
                lineHeight = if (narrow) 25.sp else 28.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Line(subtitle, Modifier.padding(top = 7.dp), 13)
            if (metadata.isNotBlank()) Caption(metadata, Modifier.padding(top = 5.dp), 13)
            else if (loading) LinearProgressIndicator(Modifier.padding(top = 8.dp).width(128.dp))
        }
        val controls: @Composable () -> Unit = {
            Row(Modifier.widthIn(max = 328.dp).fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                leading(hit)
                val enabled = tracks.isNotEmpty()
                val dark = colors.background.luminance() < .5f
                val bg = if (dark) Color.White else Color.Black
                Row(Modifier.weight(1f).height(hit.dp).clip(CircleShape)
                    .background(bg.copy(if (enabled) 1f else .28f)).contentAction(enabled) { if (downloads != null) player.playDownloads(downloads) else playFromRoute(tracks) },
                    Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
                    val fg = if (dark) Color.Black else Color.White
                    Icon(R.PlayArrow, null, Modifier.size(21.dp), fg)
                    Line("播放", size = 14, color = fg, weight = FontWeight.Medium)
                }
                var menu by remember { mutableStateOf(false) }
                var choose by remember { mutableStateOf(false) }
                var sorting by remember { mutableStateOf(false) }
                Box(Modifier.clip(CircleShape).background(colors.onSurface.copy(.055f))) {
                    Glyph(R.MoreHoriz, "更多操作", hit = hit, size = 22) { choose = false; sorting = false; menu = true }
                    CodaMenu(menu, { menu = false }, Modifier.heightIn(max = 360.dp)) {
                        if (sorting) {
                            Menu("返回", R.ChevronLeft) { sorting = false }
                            val liked = route.member == "getLikedSongs" || route.page == Page.Likes ||
                                (route.resolvedEntry ?: route.entry)?.let { entry ->
                                    entry.category == Category.PLAYLIST && entry.raw.jsonObjectOrNull()?.optBoolean("isLiked") == true
                                } == true
                            for (index in listOf(0, 5, 1, 3, 2, 4)) {
                                val label = when {
                                    liked && index == 0 -> "添加时间（由新到旧）"
                                    liked && index == 5 -> "添加时间（由旧到新）"
                                    else -> trackSortLabels[index]
                                }
                                Menu(label, checked = route.sort == index) {
                                    menu = false
                                    route.changeTrackSort(index)
                                }
                            }
                        } else if (choose) {
                            Menu("返回", R.ChevronLeft) { choose = false }
                            Menu("新建歌单", R.Add) { menu = false; create(tracks) }
                            lists.playlists.forEach { list ->
                                Menu(list.name) {
                                    menu = false
                                    work("已加入歌单") { library.add(list.id, tracks) }
                                }
                            }
                        } else {
                            if (hasSearch) Menu("排序方式", R.SwapVert) { sorting = true }
                            Menu("随机播放", R.Shuffle, enabled) { menu = false; if (downloads != null) player.playDownloads(downloads.shuffled()) else playFromRoute(tracks.shuffled(), radio = false) }
                            Menu("加入播放队列", R.AddToQueue, enabled) {
                                menu = false
                                if (downloads != null) {
                                    player.playDownloads(downloads, append = true)
                                    notify("已加入播放队列")
                                } else enqueueFromRoute(tracks, announce = true)
                            }
                            Menu("选择全部歌曲", R.SelectAll, enabled) {
                                menu = false
                                if (selectAll != null) selectAll() else route.selected.include(tracks)
                            }
                            Menu("加入歌单", Mirror.PlaylistAdd, enabled) { choose = true }
                            val onlineTracks = tracks.filter { it.sourceId != "local" }
                            if (downloads == null && onlineTracks.isNotEmpty()) Menu("下载已载入的歌曲", R.Download, busy == 0) {
                                menu = false
                                ask("下载 ${onlineTracks.size} 首歌曲？", title, "下载") {
                                    requestDownloads(onlineTracks)
                                }
                            }
                            if (extra.isNotEmpty()) HorizontalDivider()
                            extra.forEach { (label, action) -> Menu(label) { menu = false; action() } }
                        }
                    }
                }
            }
        }
        if (pane != null) {
            Column(Modifier.fillMaxWidth().heightIn(min = paneHeaderHeight(pane, cover, hasSearch)),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Cover(image, Modifier.size(cover).clip(if (artist) CircleShape else RoundedCornerShape(16.dp)),
                    large = true, thumbnail = cover)
                Text(title, Modifier.padding(top = if (narrow) 10.dp else 18.dp), textAlign = TextAlign.Center,
                    fontSize = if (narrow) 18.sp else 20.sp, lineHeight = if (narrow) 23.sp else 26.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) Text(subtitle, Modifier.padding(top = 6.dp), textAlign = TextAlign.Center,
                    fontSize = 13.sp, lineHeight = 18.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (metadata.isNotBlank()) Text(metadata, Modifier.padding(top = 4.dp), color = colors.onSurfaceVariant,
                    fontSize = 13.sp, lineHeight = 18.sp, textAlign = TextAlign.Center,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                else if (loading) LinearProgressIndicator(Modifier.padding(top = 8.dp).width(128.dp))
                Spacer(Modifier.height(if (narrow) 16.dp else 22.dp))
                controls()
            }
        } else Column {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(if (narrow) 16.dp else 24.dp)) {
                Cover(image, Modifier.size(cover).clip(if (artist) CircleShape else RoundedCornerShape(16.dp)),
                    large = true, thumbnail = cover)
                Column(Modifier.weight(1f).heightIn(min = cover), verticalArrangement = Arrangement.SpaceBetween) {
                    Column { info() }
                    if (!stacked) controls()
                }
            }
            if (stacked) {
                Spacer(Modifier.height(12.dp))
                controls()
            }
        }
    }
}

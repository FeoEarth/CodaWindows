// SPDX-License-Identifier: AGPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.*
import coda.core.Entry
import coda.core.Song
import coda.online.RecordingGroup
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first

/** Whole, equally sized columns. Avoid clipping the last visible cover at fractional display scales. */
internal fun shelfWidth(width: Float, count: Int, preferred: Float, maximum: Float, gap: Float): Float {
    val columns = ((width + gap) / (preferred + gap)).roundToInt().coerceIn(1, count.coerceAtLeast(1))
    return ((width + gap) / columns - gap).coerceIn(1f, maximum)
}

// Compose rounds each child and each gap separately. Work in physical pixels
// and round the column down so a fully visible last item cannot start scrolling.
internal fun songRailWidthPx(width: Int, count: Int, density: Float): Int {
    val gap = (24 * density).roundToInt()
    val max = if (count > 1) 560f else 357f
    return shelfWidth(width.toFloat(), count, 357f * density, max * density, gap.toFloat()).toInt()
}

@Composable
internal fun Modifier.contentAction(
    enabled: Boolean = true,
    interaction: MutableInteractionSource = remember { MutableInteractionSource() },
    click: () -> Unit
): Modifier {
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val shade = when {
        !enabled -> Color.Transparent
        pressed -> colors.onSurface.copy(.11f)
        hovered || focused -> colors.onSurface.copy(.058f)
        else -> Color.Transparent
    }
    return background(shade).then(if (enabled) hand else Modifier)
        .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClick = click)
}

/** Anchor at the actual pointer, independent of which cell in a horizontal shelf was clicked. */
@Composable
internal fun ContentMenu(identity: Any, actions: () -> List<Pair<String, () -> Unit>>, content: @Composable () -> Unit) {
    var cursor by remember(identity) { mutableStateOf<IntOffset?>(null) }
    Box(Modifier.onPointerEvent(PointerEventType.Press) { event ->
        if (event.buttons.isSecondaryPressed) {
            cursor = event.changes.firstOrNull()?.position?.round()
            event.changes.forEach { it.consume() }
        }
    }) {
        content()
        cursor?.let { position ->
            Box(Modifier.offset { position }.size(1.dp)) {
                CodaMenu(true, { cursor = null }, Modifier.widthIn(max = 320.dp).heightIn(max = 360.dp)) {
                    actions().forEach { (name, apply) ->
                        Menu(name) { cursor = null; apply() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ContentGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    Column(modifier.fillMaxWidth().clip(shape).background(colors.surface)
        .border(1.dp, colors.outlineVariant.copy(.8f), shape), content = content)
}

@Composable
internal fun ContentMark(icon: ImageVector, size: Int = 38, circle: Boolean = false) {
    Box(Modifier.size(size.dp).clip(if (circle) CircleShape else RoundedCornerShape((size * .27f).dp))
        .background(colors.primary.copy(.11f)), Alignment.Center) {
        Icon(icon, null, Modifier.size((size * .54f).dp), colors.primary)
    }
}

internal fun Entry.artwork() = Song(sourceId, id, title, cover = cover, raw = raw, kind = category.name,
    accountId = accountId, installation = installation)

/** The three-row Mac home rail plays from the whole module, even across column boundaries. */
@Composable
internal fun Session.SongRail(songs: List<Song>, rows: Int = 3, state: LazyListState = rememberLazyListState(),
                              groups: List<RecordingGroup> = emptyList()) {
    if (songs.isEmpty()) return
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = (songs.size + rows - 1) / rows
        val width = with(LocalDensity.current) { songRailWidthPx(constraints.maxWidth, columns, density).toDp() }
        Column {
            LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                items(columns, key = { col -> songs[col * rows].key + ":" + col }, contentType = { "song-rail-column" }) { col ->
                    Column(Modifier.width(width)) {
                        for (i in col * rows until minOf(col * rows + rows, songs.size))
                            Track(songs, i, rail = state, versions = groups.getOrNull(i)?.versions.orEmpty(),
                                divider = i % rows != rows - 1 && i < songs.lastIndex) {
                                playFromRoute(songs, i)
                            }
                    }
                }
            }
            if (state.canScrollForward || state.canScrollBackward)
                HorizontalScrollbar(rememberScrollbarAdapter(state), Modifier.fillMaxWidth())
        }
    }
}

/** First occurrence keeps [Song.key]. Later copies use a marker [Song.key] cannot start with. */
internal fun stableTrackKeys(songs: List<Song>): List<String> {
    if (songs.isEmpty()) return emptyList()
    val seen = HashMap.newHashMap<String, Int>(songs.size)
    return songs.map { song ->
        val key = song.key
        val count = seen.merge(key, 1, Int::plus)!!
        if (count == 1) key else duplicateTrackKey(key, count)
    }
}

/** [Song.key] always starts with a decimal length, so a leading '#' cannot collide with a real key. */
internal fun duplicateTrackKey(key: String, count: Int) = "#$count:$key"

// Keep the index only for the mounted collection, across resize and header changes.
// Some artist pages use a horizontal rail and never request this index.
internal class TrackRows(val songs: List<Song>) {
    val identities by lazy(LazyThreadSafetyMode.NONE) { stableTrackKeys(songs) }
    private var previous: CollectionLayout? = null
    var located by mutableStateOf<Pair<String?, Int>?>(null)
        private set

    fun locate(route: Route, slot: String?, index: Int, prefix: Int = 0) {
        val layout = previous ?: return
        located = slot to index
        route.scroll.requestScrollToItem(layout.trackRow(index, prefix))
    }

    // Only inspect scroll state at a layout breakpoint. The first visible song, not its
    // old visual row number, determines the position in the new column layout.
    fun align(scroll: LazyListState, layout: CollectionLayout) {
        val old = previous
        previous = layout
        if (old == null || old.columns == layout.columns && old.inlineHeader == layout.inlineHeader) return
        val index = scroll.firstVisibleItemIndex
        if (index == 0) return
        val row = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index && it.contentType == "collectionTracks" } ?: return
        val key = row.key
        val first = (if (key is Pair<*, *>) key.first else key) as? String ?: return
        val track = identities.indexOf(first)
        if (track < 0) return
        val target = resizedTrackIndex(index, track, old, layout)
        scroll.requestScrollToItem(target, scroll.firstVisibleItemScrollOffset)
    }
}

@Composable
internal fun rememberTrackRows(songs: List<Song>) = remember(songs) { TrackRows(songs) }

internal fun trackRowKey(identities: List<String>, row: Int, columns: Int): Any {
    val start = row * columns
    val first = identities[start]
    // CollectionLayout uses one or two columns. Preserve both keys without formatting strings on scroll.
    return if (columns == 1 || start == identities.lastIndex) first else first to identities[start + 1]
}

/** Each visual row is lazy. The playback and range-selection indices stay in source order. */
internal fun LazyListScope.collectionTracks(ui: Session, rows: TrackRows, columns: Int) {
    val songs = rows.songs
    val identities = rows.identities
    items((songs.size + columns - 1) / columns, key = { trackRowKey(identities, it, columns) },
        contentType = { "collectionTracks" }) { row ->
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(24.dp)) {
            repeat(columns) { column ->
                val index = row * columns + column
                val highlight = rows.located?.let { it.second == index && it.first == ui.playerDisplay.currentId } == true
                Box(Modifier.weight(1f).then(if (highlight) Modifier.background(colors.primary.copy(.12f), small) else Modifier)) {
                    if (index < songs.size) ui.Track(songs, index) { ui.playFromRoute(songs, index) }
                }
            }
        }
    }
}

// SongCollectionSplitPage.swift and MusicLibraryTrackLayout. Width is the whole client,
// before the list insets. The right pane has its own 700-point column breakpoint.
internal data class CollectionLayout(val width: Float, val split: Boolean, val compact: Boolean) {
    val sidebar: Float = when {
        !split || compact || width < 700f -> 0f
        else -> minOf((width * .32f).roundToInt().coerceIn(312, 384),
            maxOf(280, (width * .45f).roundToInt())).toFloat()
    }
    val columns = if (!compact && width - sidebar >= 700f) 2 else 1
    val inlineHeader = if (sidebar == 0f) 1 else 0
}

internal fun resizedTrackIndex(index: Int, track: Int, old: CollectionLayout, next: CollectionLayout): Int {
    val prefix = index - track / old.columns - old.inlineHeader
    return prefix.coerceAtLeast(0) + next.inlineHeader + track / next.columns
}

internal val LocalDetailPaneHeight = staticCompositionLocalOf<Dp?> { null }

@Composable
internal fun Session.CollectionPage(
    split: Boolean,
    limit: Dp = feedMaxWidth,
    tracks: TrackRows? = null,
    header: @Composable () -> Unit,
    content: LazyListScope.(columns: Int) -> Unit,
) {
    val current = route
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val layout = CollectionLayout(maxWidth.value, split, compactWindow)
        if (tracks != null) SideEffect { tracks.align(current.scroll, layout) }
        if (layout.sidebar == 0f) {
            Feed(current.scroll, limit = limit) {
                item("collectionHeader") { header() }
                content(layout.columns)
            }
        } else {
            val height = (maxHeight - LocalBottomClearance.current).coerceAtLeast(1.dp)
            // Center both panes as a unit. Otherwise the flexible gap between
            // the fixed sidebar and the capped list grows with the monitor.
            Row(Modifier.align(Alignment.TopCenter).widthIn(max = layout.sidebar.dp + limit).fillMaxSize()) {
                // The header stays in place during list scrolling. Low-height windows
                // have a separate overflow scroll so every action remains reachable.
                val scroll = rememberScrollState()
                Box(Modifier.width(layout.sidebar.dp).height(height)) {
                    CompositionLocalProvider(LocalDetailPaneHeight provides height) {
                        Column(Modifier.fillMaxSize().verticalScroll(scroll)
                            .padding(start = 24.dp, end = 16.dp, top = 8.dp)) { header() }
                    }
                    if (scroll.maxValue > 0) VerticalScrollbar(rememberScrollbarAdapter(scroll),
                        Modifier.align(Alignment.CenterEnd).fillMaxHeight())
                }
                Box(Modifier.weight(1f)) {
                    Feed(current.scroll, limit = limit) { content(layout.columns) }
                }
            }
        }
    }
}

// HorizontalPagingScrollView uses an 80-point end marker, even for a short first batch.
internal fun nearShelfEnd(columns: Int, lastIndex: Int, trailingEdge: Int, viewportEnd: Int, margin: Int) =
    columns > 0 && lastIndex == columns - 1 && viewportEnd > 0 && trailingEdge <= viewportEnd + margin

@Composable
internal fun ShelfPaging(state: LazyListState, revision: Any, load: () -> Unit) {
    val margin = with(androidx.compose.ui.platform.LocalDensity.current) { 80.dp.roundToPx() }
    val currentLoad by rememberUpdatedState(load)
    LaunchedEffect(state, revision, margin) {
        // A restored LazyListState may still report the previous page's measurements.
        withFrameNanos { }
        snapshotFlow {
            val info = state.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            last != null && nearShelfEnd(info.totalItemsCount, last.index, last.offset + last.size,
                info.viewportEndOffset, margin)
        }.first { it }
        currentLoad()
    }
}

internal fun catalogColumns(width: Float, side: Int = 178): Int {
    // The scrollable viewport includes the margins outside the card grid.
    val content = minOf(width, feedMaxWidth.value)
    val inset = if (content < 760f) 16 else 24
    return ((content - 2 * inset + 16) / (side + 16)).toInt().coerceAtLeast(1)
}

@Composable
internal fun rememberCatalogColumns(state: LazyListState, side: Int = 178): Int {
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val count by remember(state, density, side) {
        derivedStateOf { catalogColumns(state.layoutInfo.viewportSize.width / density, side) }
    }
    return count
}

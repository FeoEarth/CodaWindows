// SPDX-License-Identifier: AGPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
package coda.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * One in-window menu layer keeps the headings under the pointer when switching groups.
 * The overlay handles outside clicks itself so they cannot activate a song beneath the menu.
 */
@Composable
internal fun Session.DesktopMenus() {
    val menu = commands.menu
    val focus = LocalWindowInfo.current.isWindowFocused
    val modal = ModalGate.active || prompt != null || localEditor != null
    LaunchedEffect(focus, modal) { if (!focus || modal) menu.close() }
    val group = menu.group ?: return
    if (modal) return
    // A single anchored menu replaces the persistent headings across the page title.
    // Use the same anchor for keyboard invocation and when the player or panel is open.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val chrome = windowChrome(maxWidth, maxHeight)
        val margin = chrome.side
        val panelWidth = minOf(280.dp, (maxWidth - margin * 2).coerceAtLeast(0.dp))
        val end = if (full) margin else minOf(chrome.toolbarEnd, maxWidth - panelWidth - margin).coerceAtLeast(0.dp)
        Box(Modifier.fillMaxSize().pointerInput(menu) {
            detectTapGestures { menu.close() }
        }.onPointerEvent(PointerEventType.Scroll) { event -> event.changes.forEach { it.consume() } })
        Surface(Modifier.align(Alignment.TopEnd).padding(top = chrome.top, end = end, bottom = 8.dp)
            .width(panelWidth).presentLayer(above = false).floatingPanel(20.dp, 12.dp),
            color = Color.Transparent, contentColor = colors.onSurface, shape = RoundedCornerShape(20.dp)) {
            Column {
                Row(Modifier.fillMaxWidth().padding(5.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    MenuGroup.entries.forEach { heading ->
                        Heading(menu, heading, (panelWidth - 12.dp) / MenuGroup.entries.size)
                    }
                }
                HorizontalDivider(Modifier.padding(horizontal = 12.dp),color = colors.onSurface.copy(.095f))
                MenuRows(menu, group)
            }
        }
    }
}

@Composable
private fun Heading(menu: ApplicationMenu, heading: MenuGroup, width: Dp) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val active = menu.group == heading
    val bg = when {
        active -> colors.primary.copy(.115f)
        hovered -> colors.onSurface.copy(.065f)
        else -> Color.Transparent
    }
    val tint = if (active) colors.primary else colors.onSurface
    val cap = RoundedCornerShape(16.dp)
    Row(Modifier.width(width).height(32.dp).clip(cap).then(hand)
        .background(bg).then(if (focused) Modifier.border(1.dp, colors.primary, cap) else Modifier)
        // Moving down from the launcher crosses Help before reaching the File rows.
        // Switch this group only on click or mnemonic, never in transit.
        .semantics { stateDescription = if (active) "已展开" else "Alt + " + heading.key.toChar() }
        .clickable(source, indication = null, role = Role.Button) { menu.show(heading) },
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Line(heading.title, size = 13, color = tint, weight = FontWeight.Medium)
        Line(" " + heading.key.toChar(), size = 10, color = if (active) tint else colors.onSurfaceVariant)
    }
}

@Composable
private fun Session.MenuRows(menu: ApplicationMenu, group: MenuGroup) {
    // Menu labels change on playback state transitions, not every output tick.
    val playback by remember(player) {
        player.contentChanges.distinctUntilChanged { old, next ->
            old.song == next.song && old.playing == next.playing && old.radioSource == next.radioSource &&
                old.sleepAtEnd == next.sleepAtEnd && old.sleepUntilMs == next.sleepUntilMs
        }
    }.collectAsState(player.state.value)
    val song = playback.song
    val rows = menuActions(group == MenuGroup.Playback && song != null && Liked(song))
    val state = key(group, menu.timer) { remember { LazyListState() } }
    val chosen = menu.index
    LaunchedEffect(state, chosen, menu.keyboard) {
        if (!menu.keyboard || chosen !in rows.indices) return@LaunchedEffect
        val layout = state.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == chosen }
        when {
            item == null -> state.scrollToItem(chosen)
            item.offset < 0 -> state.scrollBy(item.offset.toFloat())
            item.offset + item.size > layout.viewportEndOffset ->
                state.scrollBy((item.offset + item.size - layout.viewportEndOffset).toFloat())
        }
    }
    Column(Modifier.fillMaxWidth().padding(5.dp)) {
        if (menu.timer) {
            Row(Modifier.fillMaxWidth().height(33.dp).clip(small).action { menu.leaveTimer() }
                .padding(horizontal = 8.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
                Icon(R.ChevronLeft, "返回播放菜单", Modifier.size(18.dp))
                Line(playback.sleepMenuTitle(), size = 13, weight = FontWeight.SemiBold)
            }
            HorizontalDivider(Modifier.padding(vertical = 3.dp), color = colors.outlineVariant)
        }
        // Bound the scroll viewport to the rows. A desktop scrollbar can otherwise
        // request the entire window height even for the three-item Help menu.
        val rowHeight = (32 * rows.size + 9 * rows.count { it.separate }).dp
        Box(Modifier.weight(1f, fill = false).heightIn(max = rowHeight)) {
            LazyColumn(Modifier.fillMaxWidth().padding(end = if (state.canScrollForward || state.canScrollBackward) 6.dp else 0.dp), state) {
                itemsIndexed(rows) { i, action ->
                    if (action.separate) HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = colors.outlineVariant)
                    val selected = chosen == i && action.enabled
                    val color = when {
                        !action.enabled -> colors.onSurface.copy(.38f)
                        selected -> colors.onSecondary
                        else -> colors.onSurface
                    }
                    val source = remember { MutableInteractionSource() }
                    Row(Modifier.fillMaxWidth().height(32.dp).clip(RoundedCornerShape(12.dp))
                        .then(if (selected) Modifier.background(colors.secondary) else Modifier)
                        .then(if (action.enabled) hand else Modifier)
                        .onPointerEvent(PointerEventType.Move) { menu.hover(i) }
                        .semantics { this.selected = selected }
                        .clickable(source, indication = null, enabled = action.enabled, role = Role.Button) {
                            menu.choose(i, action)
                        }.padding(horizontal = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                        Line(action.title, Modifier.weight(1f), 13, color)
                        if (action.timer) Icon(R.ChevronRight, "更多", Modifier.size(16.dp), color)
                        else if (action.keys.isNotEmpty())
                            Line(action.keys, Modifier.widthIn(max = 135.dp), 12,
                                if (action.enabled && !selected) colors.onSurfaceVariant else color)
                    }
                }
            }
            VerticalScrollbar(rememberScrollbarAdapter(state), Modifier.align(Alignment.CenterEnd)
                .matchParentSize().wrapContentWidth(Alignment.End).width(6.dp))
        }
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.7 GlassTabBar.swift, SidebarView.swift and MainWindow.swift.
@file:Suppress("DEPRECATION")
package coda.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.path
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlin.math.roundToInt

internal val LocalBottomClearance = staticCompositionLocalOf { 84.dp }

// Geometry uses the Compose client area, after the native frame and display scaling.
internal class WindowChrome(val width: Dp, height: Dp, wasCompact: Boolean, integrated: Boolean = false) {
    val compact = width < if (wasCompact) 776.dp else 744.dp
    val short = height < 510.dp
    // Allow for feed insets, the category, five actions and the source menu.
    // A short two-row heading can hide the first result under the player.
    val inlineSearchActions = short && width >= 540.dp
    val top = topHeight(height)
    val side = if (compact) 12.dp else 20.dp
    val toolbarEnd = if (integrated) windowControlsInset + (if (compact) 16.dp else 20.dp) else side
    val playlistHit = if (integrated && width <= 360.dp) 28 else 36
    val compactAccount = integrated && width < 510.dp
    // The Mac compact window always stacks its two bars. With an external OS
    // caption keep the short-window fallback to preserve space for the list.
    val stacked = compact && (integrated || !short || width < 484.dp)
    // Coda's Mac window starts at 640 pt. Only shrink the stack below that height.
    private val reduced = stacked && height < 640.dp
    val bottom = when { reduced -> 4.dp; compact -> 6.dp; else -> 12.dp }
    val tabHeight = when { !stacked -> 52.dp; short -> 38.dp; reduced -> 54.dp; else -> 64.dp }
    val gap = when { reduced -> 4.dp; compact -> 8.dp; else -> 10.dp }
    val clearance = bottom + 52.dp + (if (stacked) gap + tabHeight else 0.dp) +
        when { short -> 5.dp; reduced -> 8.dp; else -> 12.dp }
    val bar = minOf(1360.dp, width - side * 2)
    val cell = (((bar.value - gap.value * 2) * .46f - 16f) / 7f).roundToInt().coerceIn(46, 56).dp
    val leading = if (compact && !stacked) minOf(cell * 3 + 8.dp, bar - gap - 310.dp) else cell * 3 + 8.dp
    val trailing = if (compact) 0.dp else cell * 4 + 8.dp
    val playerWidth get() = if (stacked) bar else bar - leading - trailing - gap * (if (compact) 1 else 2)
    companion object {
        fun topHeight(height: Dp) = if (height < 510.dp) 40.dp else 48.dp
    }
}

internal fun Session.windowChrome(width: Dp, height: Dp) =
    WindowChrome(width, height, compactWindow, integrated = titleBar != null)

// Adapted from Wow-CaiCai/Coda 0.1.7 DesignSystem/LibraryStackIcon.swift.
// A transparent double note keeps the glass and the selection visible through the glyph.
private val libraryStack = ImageVector.Builder("LibraryStack", 26.dp, 26.dp, 26f, 26f).apply {
    path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
        moveTo(8.5f, 0f)
        horizontalLineTo(17.5f)
        arcTo(0.75f, 0.75f, 0f, false, true, 17.5f, 1.5f)
        horizontalLineTo(8.5f)
        arcTo(0.75f, 0.75f, 0f, false, true, 8.5f, 0f)
        close()
        moveTo(6.3f, 3f)
        horizontalLineTo(19.7f)
        arcTo(0.75f, 0.75f, 0f, false, true, 19.7f, 4.5f)
        horizontalLineTo(6.3f)
        arcTo(0.75f, 0.75f, 0f, false, true, 6.3f, 3f)
        close()
        moveTo(7f, 6.5f)
        horizontalLineTo(19f)
        quadTo(22.75f, 6.5f, 22.75f, 10.25f)
        verticalLineTo(22.25f)
        quadTo(22.75f, 26f, 19f, 26f)
        horizontalLineTo(7f)
        quadTo(3.25f, 26f, 3.25f, 22.25f)
        verticalLineTo(10.25f)
        quadTo(3.25f, 6.5f, 7f, 6.5f)
        close()
        moveTo(10.2f, 11.6f)
        lineTo(17.5f, 10.1f)
        verticalLineTo(19.35f)
        curveTo(17.5f, 21.5f, 13.3f, 22.2f, 13.3f, 20.1f)
        curveTo(13.3f, 18.8f, 14.8f, 18f, 16.3f, 17.9f)
        verticalLineTo(12.95f)
        lineTo(11.4f, 13.95f)
        verticalLineTo(20.1f)
        curveTo(11.4f, 22.3f, 7.2f, 23f, 7.2f, 20.9f)
        curveTo(7.2f, 19.6f, 8.7f, 18.8f, 10.2f, 18.7f)
        close()
    }
}.build()

internal class Shortcut(val page: Page, val label: String, val icon: ImageVector)
private val tabs = listOf(Shortcut(Page.Home, "推荐", R.Home), Shortcut(Page.Search, "探索", R.Explore),
    Shortcut(Page.Library, "音乐库", libraryStack))
internal val libraryLinks = listOf(Shortcut(Page.Cloud, "云盘", R.Cloud), Shortcut(Page.History, "最近", R.Schedule),
    Shortcut(Page.Downloads, "下载", R.ArrowDownward), Shortcut(Page.Collections, "收藏", R.Star))

internal fun Session.shortcut(page: Page) {
    val state = online.state.value
    if (page == Page.Cloud && state.sources.none { !it.matchOnly && "getCloudTracks" in it.members && !it.account.isNullOrBlank() }) {
        val step = state.platformStep(setOf("getCloudTracks"))
        go(step.page, step.id)
        notify(when (step.page) {
            Page.Account -> "选择已登录的账号，或登录支持云盘的平台"
            Page.Plugins -> "请在插件详情中启用支持云盘的平台"
            else -> "先安装支持云盘的平台插件，再登录查看云盘"
        })
        return
    }
    selectRoot(page, reset = page == Page.Library && !compactWindow)
}

@Composable
internal fun Session.TopChrome(loading: Boolean, chrome: WindowChrome) {
    val compact = chrome.compact
    val bar = titleBar
    val rootTitle = compact && !nav.canPop && tabs.any { it.page == route.page }
    val query = route.keyword.takeIf { route.page == Page.Search && it.isNotBlank() }
    val title = query?.let { "搜索：$it" } ?: route.page.label
    if (bar == null && rootTitle) {
        // AppRootNavigationTitle uses a centered principal item in compact windows.
        Box(Modifier.fillMaxWidth().height(chrome.top), Alignment.Center) {
            Line(title,
                Modifier.padding(horizontal = 112.dp).semantics { heading() },
                size = 15, weight = FontWeight.SemiBold)
            Row(Modifier.align(Alignment.CenterStart).padding(start = chrome.side)) {
                AccountSwitcher(iconOnly = true)
            }
            Row(Modifier.align(Alignment.CenterEnd).padding(end = chrome.side), Arrangement.spacedBy(6.dp),
                Alignment.CenterVertically) {
                if (loading) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                GlassCapsule(Modifier.height(36.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Glyph(R.Settings, "设置  " + commands.label(Command.Settings), size = 18, hit = 36) {
                            runCommand(Command.Settings)
                        }
                        Glyph(Icons.Outlined.Menu, "主菜单  F10", size = 18, hit = 36) { openMainMenu() }
                    }
                }
            }
        }
        return
    }
    Row(Modifier.fillMaxWidth().height(chrome.top).padding(start = chrome.side, end = chrome.toolbarEnd),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (nav.canPop || showingFlow && route.flowBack) {
            GlassCapsule(Modifier.size(36.dp)) { Glyph(R.ChevronLeft, "返回  Alt + ←", size = 21, hit = 36) { back() } }
        } else AccountSwitcher(iconOnly = chrome.compactAccount)
        Box(Modifier.weight(1f).fillMaxHeight().captionGap(bar), Alignment.Center) {
            if (rootTitle && !chrome.compactAccount) {
                Line(title, Modifier.semantics { heading() }, size = 15, weight = FontWeight.SemiBold)
            }
        }
        if (loading && (bar == null || chrome.width >= 360.dp)) CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
        GlassCapsule(Modifier.height(36.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val hit = if (route.hasTrackLocator) chrome.playlistHit else 36
                if (route.hasTrackLocator) {
                    Glyph(R.MyLocation, "定位当前播放", size = 18, hit = hit) { route.locating = true }
                }
                if (!compact && route.canFlow()) {
                    val flow = route.flowOverride ?: flowDefault
                    val icon = when {
                        !flow -> Icons.Outlined.ViewCarousel
                        route.page == Page.Library || route.page == Page.Collections -> Icons.Outlined.GridView
                        else -> Icons.Outlined.FormatListBulleted
                    }
                    val label = if (flow) "切换到一般样式" else "切换到封面流"
                    Glyph(icon, "$label  ${commands.label(Command.Flow)}", size = 18, hit = 36) { runCommand(Command.Flow) }
                }
                if (route.page != Page.Settings) {
                    Glyph(Icons.Outlined.Settings, "设置  " + commands.label(Command.Settings), size = 18, hit = hit) {
                        runCommand(Command.Settings)
                    }
                }
                Glyph(Icons.Outlined.Menu, "主菜单  F10", size = 18, hit = hit) { openMainMenu() }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
internal fun Session.BottomChrome(chrome: WindowChrome, modifier: Modifier) {
    val origin = Modifier.onGloballyPositioned {
        val frame = it.boundsInWindow()
        // GlassCapsule uses CircleShape, whose radius is half the short edge.
        if (!frame.isEmpty) playerOrigin = PlayerOrigin(frame, minOf(frame.width, frame.height) / 2)
    }
    val selected = if (!chrome.compact && nav.root.first == Page.Library && nav.depth == 1 &&
        libraryLinks.any { it.page == route.page }) route.page else nav.root.first
    // Keep the clear gaps between the capsules off the song rows' hit area.
    // Observe the final pass so the player slider, tabs and child buttons get first refusal.
    val bounds = modifier.padding(horizontal = chrome.side).widthIn(max = 1360.dp).fillMaxWidth()
        .onPointerEvent(PointerEventType.Press, PointerEventPass.Final) { event ->
            event.changes.forEach { if (!it.isConsumed) it.consume() }
        }.padding(bottom = chrome.bottom)
    if (chrome.stacked) {
        Column(bounds, verticalArrangement = Arrangement.spacedBy(chrome.gap)) {
            PlayerCapsule(Modifier.fillMaxWidth().height(52.dp), origin, compact = true)
            GlassCapsule(Modifier.fillMaxWidth().height(chrome.tabHeight), GlassRole.Floating) {
                Tabs(tabs, selected, compact = true, inline = chrome.short)
            }
        }
    } else {
        // A short compact window keeps the three tabs next to the player, preserving reading height.
        Row(bounds.height(52.dp), Arrangement.spacedBy(chrome.gap), Alignment.CenterVertically) {
            TabCapsule(tabs, selected, chrome.leading)
            PlayerCapsule(Modifier.fillMaxHeight().weight(1f), origin, chrome.compact)
            if (!chrome.compact) TabCapsule(libraryLinks, selected, chrome.trailing)
        }
    }
}

// A desktop tooltip popup can intercept the first click on a hovered button.
// Keep bottom bar hints in the owner window, outside all pointer hit areas.
internal data class PlayerHint(val label: String, val center: Float)
internal val LocalPlayerHints = staticCompositionLocalOf<MutableState<PlayerHint?>?> { null }

@Composable
private fun <T : Any> DelayedHint(holder: MutableState<T?>, item: T) {
    LaunchedEffect(holder, item) {
        kotlinx.coroutines.delay(550)
        holder.value = item
        try { kotlinx.coroutines.awaitCancellation() }
        finally { if (holder.value === item) holder.value = null }
    }
}

@Composable
internal fun Modifier.playerHint(label: String): Modifier {
    val holder = LocalPlayerHints.current ?: return this
    if (ModalGate.active || LocalInputSession.current?.commands?.menu?.open == true) return this
    var center by remember { mutableFloatStateOf(-1f) }
    if (center >= 0) DelayedHint(holder, PlayerHint(label, center))
    return onGloballyPositioned { center = it.boundsInWindow().center.x }
}

@Composable
private fun Session.PlayerCapsule(modifier: Modifier, origin: Modifier, compact: Boolean) {
    val hint = remember { mutableStateOf<PlayerHint?>(null) }
    Box(modifier) {
        GlassCapsule(Modifier.fillMaxSize().then(origin), GlassRole.Floating) {
            CompositionLocalProvider(LocalPlayerHints provides hint) {
                if (compact) MiniBar() else Controls()
            }
        }
        hint.value?.let { item ->
            Line(item.label, Modifier.layout { measurable, constraints ->
                val text = measurable.measure(constraints)
                layout(constraints.maxWidth, text.height) {
                    val x = item.center - (playerOrigin?.frame?.left ?: 0f) - text.width / 2f
                    text.place(x.roundToInt().coerceIn(0, constraints.maxWidth - text.width), -text.height - 4.dp.roundToPx())
                }
            }.background(colors.inverseSurface, small).padding(horizontal = 10.dp, vertical = 3.dp)
                .clearAndSetSemantics { }, 12, colors.inverseOnSurface)
        }
    }
}

@Composable
private fun Session.TabCapsule(items: List<Shortcut>, selected: Page, width: Dp) {
    val hint = remember { mutableStateOf<Shortcut?>(null) }
    Box(Modifier.fillMaxHeight().width(width)) {
        GlassCapsule(Modifier.fillMaxSize(), GlassRole.Floating) { Tabs(items, selected, compact = false, hint = hint) }
        hint.value?.let { item ->
            val cell = (width - 8.dp) / items.size
            val dx = cell * (items.indexOf(item) - (items.size - 1) / 2f)
            Line(item.label, Modifier.align(Alignment.TopCenter).offset(dx, (-36).dp)
                .background(colors.inverseSurface, small).padding(horizontal = 10.dp, vertical = 5.dp)
                .clearAndSetSemantics { }, 12, colors.inverseOnSurface)
        }
    }
}

// The front follows the pointer. The back catches up on a softer spring.
// Bound the extension even on a jump across multiple items, and keep the
// leading edge anchored so the pill cannot grow past the ends of its rail.
internal fun tabStretch(front: Float, tail: Float) = (front - tail).coerceIn(-.35f, .35f)

@Composable
internal fun TabSelectionPill(modifier: Modifier, scene: GlassScene, lift: Float = 0f) {
    val dark = colors.surface.luminance() < .4f
    val reduced = LocalInputSession.current?.graphics?.glass?.reduceTransparency == true
    val restModifier = when {
        !scene.tier.refracts -> Modifier.background(colors.onSurface.copy(if (dark) .14f else .085f), CircleShape)
        reduced -> Modifier.background(colors.surface.copy(.84f), CircleShape)
            .border(.5.dp, colors.onSurface.copy(if (dark) .14f else .08f), CircleShape)
        dark -> Modifier.background(Color(0xFF16161B).copy(.54f), CircleShape)
            .background(Color.White.copy(.11f), CircleShape)
            .border(.5.dp, Color.White.copy(.12f), CircleShape)
        else -> Modifier.background(Color.White.copy(.64f), CircleShape)
            .border(.5.dp, Color.Black.copy(.06f), CircleShape)
    }
    Box(modifier) {
        Spacer(Modifier.matchParentSize().graphicsLayer { alpha = 1f - lift * .75f }.then(restModifier))
        if (scene.tier.refracts && lift > .01f) {
            GlassFace(Modifier.matchParentSize().graphicsLayer { alpha = lift }, scene, GlassRole.Selection, CircleShape)
        }
    }
}

@Composable
private fun TabSelection(cell: Dp, compact: Boolean, index: Int, pointer: State<Float?>, last: Int) {
    val scene = LocalChromeGlass.current
    val finger = pointer.value
    val target = finger ?: index.toFloat()
    val motion = detailMotion
    val front = if (motion) animateFloatAsState(target, if (finger != null) snap() else
        spring(.84f, 620f, visibilityThreshold = .003f)) else rememberUpdatedState(target)
    val tail = if (motion && scene.tier != GlassTier.Off)
        animateFloatAsState(target, spring(.77f, 285f, visibilityThreshold = .004f)) else front
    val moving by remember(pointer, front, tail) {
        derivedStateOf { pointer.value != null || kotlin.math.abs(front.value - tail.value) > .012f }
    }
    val lift by detailProgress(if (moving) 1f else 0f, if (moving) 90 else 180)
    fun position() = (finger ?: front.value).coerceIn(0f, last.toFloat())
    TabSelectionPill(Modifier.offset { IntOffset((cell * position()).roundToPx(), 0) }.width(cell).fillMaxHeight()
        .padding(horizontal = if (compact) 4.dp else 2.dp, vertical = if (compact) 0.dp else 1.5.dp)
        .graphicsLayer {
            val stretch = tabStretch(position(), tail.value.coerceIn(0f, last.toFloat()))
            val bump = 1f + .035f * lift
            scaleX = (1f + kotlin.math.abs(stretch)) * bump
            scaleY = (1f - kotlin.math.abs(stretch) * .21f) * bump
            translationX = -.5f * stretch * size.width
        }, scene, lift)
}

@Composable
private fun Session.Tabs(items: List<Shortcut>, selected: Page, compact: Boolean, inline: Boolean = false,
                         hint: MutableState<Shortcut?>? = null) {
    BoxWithConstraints(Modifier.fillMaxSize().padding(4.dp)) {
        val motion = detailMotion
        val cell = maxWidth / items.size
        val smallStack = compact && maxHeight < 56.dp
        val iconSize = if (compact) (if (smallStack) 20 else 23) else (cell.value * .37f).roundToInt().coerceIn(19, 23)
        val pointer = remember(items) { mutableStateOf<Float?>(null) }
        var drag by pointer
        val dragging by remember(pointer) { derivedStateOf { pointer.value != null } }
        val index by remember(pointer, selected) {
            derivedStateOf { pointer.value?.roundToInt() ?: items.indexOfFirst { it.page == selected } }
        }
        if (index >= 0) TabSelection(cell, compact, index, pointer, items.lastIndex)
        Row(Modifier.fillMaxSize().selectableGroup().pointerInput(items) {
            fun track(x: Float) {
                // GlassTabBar switches live without reselecting (which would pop the stack).
                // LandscapeChromeBar previews the destination until pointer release.
                val position = tabPosition(x, size.width, items.size)
                drag = position
                val page = items[position.roundToInt()].page
                if (compact && nav.root.first != page) selectRoot(page)
            }
            detectHorizontalDragGestures(
                onDragStart = { track(it.x) }, onDragCancel = { drag = null },
                onDragEnd = {
                    val target = drag?.roundToInt()?.let { items[it] }
                    drag = null
                    if (!compact && target != null) shortcut(target.page)
                },
                onHorizontalDrag = { event, _ -> track(event.position.x) }
            )
        }) {
            items.forEachIndexed { n, item ->
                val source = remember { MutableInteractionSource() }
                val hovered by source.collectIsHoveredAsState()
                val focused by source.collectIsFocusedAsState()
                val pressed by source.collectIsPressedAsState()
                val lift by if (!motion) rememberUpdatedState(1f) else animateFloatAsState(when {
                    pressed && !dragging -> 1.12f
                    n == index && !compact -> 1.06f
                    hovered && !dragging -> 1.04f
                    else -> 1f
                }, spring(dampingRatio = .76f, stiffness = 580f))
                val ink = colors.onSurface
                val highlight by detailProgress(if (hovered && n != index && !dragging) .052f else 0f, 120)
                val tint = when {
                    n != index -> ink.copy(.8f)
                    !LocalChromeGlass.current.tier.refracts -> colors.primary
                    compact -> colors.onPrimaryContainer
                    else -> colors.secondary
                }
                val glyphSize = (if (inline) 17 else iconSize) + if (item.page == Page.Library) 3 else 0
                // Let the layer consume the spring value without rebuilding all tabs.
                val glyph = Modifier.size(glyphSize.dp).graphicsLayer { scaleX = lift; scaleY = lift }
                val slot = Modifier.weight(1f).fillMaxHeight()
                val hit = Modifier.clip(CircleShape).then(hand)
                    .focusRing(focused)
                    .drawBehind { if (highlight > 0f) drawRect(ink, alpha = highlight) }
                    .selectable(item.page == selected, source, indication = null, role = Role.Tab) { shortcut(item.page) }
                if (!compact) {
                    if (hint != null && hovered && !pressed && !dragging) {
                        DelayedHint(hint, item)
                    }
                    Box(slot.then(hit).semantics { contentDescription = item.label }, contentAlignment = Alignment.Center) {
                        Icon(item.icon, null, glyph, tint)
                    }
                } else if (inline) {
                    Row(slot.then(hit), Arrangement.Center, Alignment.CenterVertically) {
                        Icon(item.icon, null, glyph, tint)
                        Spacer(Modifier.width(6.dp))
                        Line(item.label, size = 12, color = tint, weight = FontWeight.Medium)
                    }
                } else {
                    Column(slot.then(hit), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Icon(item.icon, null, glyph, tint)
                        Spacer(Modifier.height(if (smallStack) 1.dp else 3.dp))
                        Line(item.label, size = 10, color = tint, weight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

// A fractional cell index lets the selection follow the pointer between tab centers.
internal fun tabPosition(x: Float, width: Int, count: Int) =
    (x * count / width.coerceAtLeast(1) - .5f).coerceIn(0f, (count - 1).toFloat())

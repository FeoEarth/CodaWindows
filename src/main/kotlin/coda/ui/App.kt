// SPDX-License-Identifier: AGPL-3.0-or-later
@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@file:Suppress("DEPRECATION")
package coda.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.draganddrop.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.unit.*
import coda.Desktop
import coda.core.*
import coda.system.watchTitleBar
import java.awt.Window
import androidx.compose.ui.awt.ComposeWindow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*

@Composable
internal fun CodaApp(app: Desktop, window: Window, showMain: () -> Unit) {
    val scope = rememberCoroutineScope()
    val session = remember(app, window) { Session(app, window, scope, showMain) }
    LaunchedEffect(session) {
        session.online.state.collect {
            session.retainPlatform(it)
            session.accountsChanged(it)
        }
    }
    LaunchedEffect(session) {
        snapshotFlow { session.full }.first { it }
        if (!session.background && !session.graphics.accelerated)
            session.player.prepareForWindowChange(firstPlayer = true)
    }
    // Skiko can switch to software after startup. Observe the actual renderer once per window.
    LaunchedEffect(window) {
        if (window is ComposeWindow) {
            window.onRenderApiChanged { session.graphics.renderer = window.renderApi }
            session.graphics.renderer = window.renderApi
        }
    }
    DisposableEffect(session) {
        val listener = java.util.prefs.PreferenceChangeListener {
            if (it.key == FLUID_KEY) session.graphics.readQuality()
        }
        session.prefs.addPreferenceChangeListener(listener)
        onDispose { session.prefs.removePreferenceChangeListener(listener) }
    }
    val glass = session.windowGlass()
    val modal = ModalGate.needsBackdrop || session.commands.menu.open
    val panel = rememberGlassScene(when {
        !modal -> GlassTier.Off
        // Large sheets are the most expensive surfaces at high DPI.
        glass == GlassTier.Reduced -> GlassTier.Frosted
        else -> glass
    })
    CompositionLocalProvider(LocalAccelerated provides session.graphics.accelerated, LocalSession provides session,
        LocalGlassTier provides glass, LocalPanelGlass provides panel) {
        SessionWindow(session, app, window)
    }
}

private data class BackdropPage(
    val route: Route, val search: Int, val platform: String, val combined: Boolean, val sort: Int,
    val flow: Boolean, val full: Boolean, val queue: Boolean, val lyrics: LyricMode?,
)

// Skia's CPU image filters retain blurred pixels from discarded pages outside
// the Java heap, even when the ordinary resource-cache counter reads zero.
// Opening or closing a panel can invalidate the glass without changing routes.
// Observe the display mode only, never lyric lines or the playback clock.
// Batch releases, let the last transition finish and keep fonts and artwork.
@Composable
private fun Session.TrimOldBackdrops() {
    val renderer = graphics.renderer ?: return
    if (LocalGlassTier.current != GlassTier.Frosted || renderer.accelerated()) return
    LaunchedEffect(this) {
        var discarded = 0
        snapshotFlow {
            val page = route
            BackdropPage(page, page.searchVersion, page.platform, page.combined, page.sort,
                showingFlow, full, queue, lyricDisplay.active)
        }.drop(1).filter { ++discarded >= 16 }.collectLatest {
            delay(500)
            if (pageScrolling || playerDrag != 0f || ModalGate.active) return@collectLatest
            org.jetbrains.skia.Graphics.purgeResourceCache()
            discarded = 0
        }
    }
}

@Composable
private fun SessionWindow(s: Session, app: Desktop, window: Window) {
    DisposableEffect(s) {
        sessions[window] = s
        onDispose { sessions.remove(window) }
    }
    LaunchedEffect(s) { s.player.notices.collect { s.notify(it) } }
    LaunchedEffect(s) {
        s.player.contentChanges.map { (it.currentId != null) to !it.radioSource.isNullOrBlank() }
            .distinctUntilChanged().collect { (hasTrack, radio) ->
                if (!hasTrack && (s.full || s.queue || s.lyricSide)) s.collapse()
                if (radio || !hasTrack) {
                    s.queue = false
                    if (s.panel == PlayerPanel.Queue || !hasTrack) s.panel = s.basePanel
                }
            }
    }
    LaunchedEffect(s) {
        snapshotFlow { s.searches.toList() }.drop(1).collect { saveSearches(s.prefs,it) }
    }
    val dark = when (s.theme) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
    CodaTheme(dark, s) {
        if (!s.terms || !s.onboarded) {
            ScaledWindow(s.displayScale, Modifier.focusInput()) {
                s.Onboarding()
                s.CodaMessages(Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
                PluginReviewHost(s.importDefaults)
            }
            return@CodaTheme
        }
        if (!s.highContrast) DisposableEffect(s, window) {
            val bar = watchTitleBar(window, { s.titleBar?.state = it }) { host -> s.titleBar = host?.let(::TitleBar) }
            onDispose { bar.close() }
        }
        s.TrimOldBackdrops()
        Surface(Modifier.fillMaxSize().retainSceneSize(), color = colors.background, contentColor = colors.onBackground) {
            val keyboard = remember { FocusRequester() }
            LaunchedEffect(s.full, s.route) {
                s.clearScanNotice()
                if (!s.full && s.route.page != Page.Search && !s.showingFlow) keyboard.requestFocus()
            }
            var dropHint by remember { mutableStateOf<String?>(null) }
            val drop = remember(s) {
                object : DragAndDropTarget {
                    override fun onEntered(event: DragAndDropEvent) {
                        dropHint = when {
                            !s.canDrop() -> "请先关闭当前菜单或对话框"
                            event.dragData() !is DragData.FilesList -> "请拖入本地音频、文件夹或插件文件"
                            else -> "松开导入本地音乐或文件夹，插件将先进入审核"
                        }
                    }
                    override fun onExited(event: DragAndDropEvent) { dropHint = null }
                    override fun onEnded(event: DragAndDropEvent) { dropHint = null }
                    override fun onDrop(event: DragAndDropEvent): Boolean {
                        dropHint = null
                        if (!s.canDrop()) return false
                        val files = event.dragData() as? DragData.FilesList ?: return false
                        // The native transferable is valid only during the drop callback.
                        val paths = runCatching { files.readFiles().toList() }.getOrNull()
                        if (paths.isNullOrEmpty()) {
                            s.notify("无法读取拖入的文件，请从本地目录重新选择")
                            return false
                        }
                        s.scope.launch {
                            val batch = withContext(Dispatchers.IO) { droppedFiles(paths) }
                            if (!s.canDrop()) s.notify("请关闭当前菜单或对话框后重新拖入")
                            else s.acceptDrop(batch)
                        }
                        return true
                    }
                }
            }
            // The outer layer includes the player and its chrome. Dialogs and popups
            // render in separate Compose layers and must not sample themselves.
            val backdrop = Modifier.glassSource(LocalPanelGlass.current, colors.background)
            ScaledWindow(s.displayScale, Modifier.focusInput()
                .onPointerEvent(PointerEventType.Press, PointerEventPass.Initial) { s.commands.menu.pointerPressed() }
                .dragAndDropTarget({ true }, drop)
                .focusRequester(keyboard).focusable()) { client ->
                Box(Modifier.fillMaxSize().then(backdrop)) {
                    s.BrowserAndPlayer(client)
                    if (!s.full && (s.queue || s.lyricSide)) key(s.queue) {
                        SidePanelFocus(s) {
                            if (s.queue) s.Queue() else s.SideLyrics()
                        }
                    }
                    s.titleBar?.let { s.WindowButtons(it, Modifier.align(Alignment.TopEnd)) }
                }
                // Player chrome stays dark. Presented sheets follow the app appearance.
                CodaTheme(s.full || dark, s) {
                    s.CodaMessages(Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
                    s.DesktopMenus()
                    dropHint?.let { hint ->
                        Box(Modifier.fillMaxSize().background(colors.surface.copy(.64f))
                            .padding(12.dp).border(2.dp, colors.primary, round), Alignment.Center) {
                            Surface(shape = round, color = colors.primaryContainer) {
                                Text(hint, Modifier.padding(20.dp), color = colors.onPrimaryContainer)
                            }
                        }
                    }
                }
                s.PlayerSheets()
                s.favoriteSong?.let { song ->
                    CodaSheet({ if (!s.favoriteSaving) s.favoriteSong = null }, 440.dp, 540.dp) {
                        s.FavoriteContent(song) { s.favoriteSong = null }
                    }
                }
                s.downloadPrompt?.let { key(it) { s.DownloadConfirmation(it) } }
                s.LocalEditor()
                s.AccessGuidance()
                s.prompt?.let { key(it) { s.Confirm(it) } }
                UpdateChecks(app.updates) { s.go(Page.Update) }
                PluginReviewHost(s.importDefaults)
            }
        }
        // Independent windows have their own coordinate spaces and lifecycle.
        if (s.overlay || s.mini) CompositionLocalProvider(
            LocalGlassTier provides GlassTier.Off, LocalPanelGlass provides NoGlass,
        ) {
            if (s.overlay) s.LyricsWindow()
            if (s.mini) s.MiniPlayer()
        }
    }
}

// The page stays composed under the scrim. Tab and text input belong to the
// visible panel until it closes, even when opened by keyboard from search.
@Composable
private fun SidePanelFocus(session: Session, content: @Composable () -> Unit) {
    val panel = remember { FocusRequester() }
    LaunchedEffect(Unit) { panel.requestFocus() }
    DisposableEffect(session) {
        onDispose {
            if (!session.queue && !session.lyricSide && !session.full && session.route.page == Page.Search)
                session.focusSearch++
        }
    }
    Box(Modifier.fillMaxSize().focusRequester(panel)
        .focusProperties { onExit = { cancelFocusChange() } }.focusGroup()) {
        content()
    }
}

@Composable
private fun Session.BrowserAndPlayer(client: DpSize) {
    // Preserve the route subtree across player visits. In particular, closing the
    // player must not reissue requests, lose text selection or restart a pending edit.
    val motion = detailMotion
    val transition = updateTransition(full, label = "播放器")
    val progress = transition.animateFloat(transitionSpec = {
        if (!motion) snap() else if (targetState) spring(.9f, 220f) else spring(.92f, 280f)
    }, label = "展开") { if (it) 1f else 0f }
    // A reversed transition continues from its current value and velocity.
    // The clip is critically damped independently of the surface transform.
    val mask = transition.animateFloat(transitionSpec = {
        if (!motion) snap() else spring(1f, if (targetState) 220f else 280f)
    }, label = "播放器裁切") { if (it) 1f else 0f }
    val opacity = transition.animateFloat(transitionSpec = {
        if (!motion) snap() else if (targetState) tween(160) else tween(180, delayMillis = 150)
    }, label = "淡入") { if (it) 1f else 0f }
    Box(Modifier.fillMaxSize()) {
        val chrome = windowChrome(client.width, client.height)
        SideEffect { compactWindow = chrome.compact }
        val hidden = if (full) Modifier.clearAndSetSemantics { }
            .focusProperties { onEnter = { cancelFocusChange() } }.focusGroup() else Modifier
        val dragging by remember { derivedStateOf { playerDrag != 0f } }
        Box(Modifier.fillMaxSize().then(hidden).drawWithContent {
            if (mask.value < 1f || progress.value < 1f || opacity.value < 1f || dragging) drawContent()
        }) {
            val covered = transition.currentState && transition.targetState && !transition.isRunning && !dragging
            val scene = rememberGlassScene(LocalGlassTier.current.chrome(covered, pageScrolling))
            CompositionLocalProvider(LocalChromeGlass provides scene) {
                Shell(chrome)
            }
        }
        if (transition.currentState || transition.targetState || transition.isRunning) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(full) {
                if (full) focus.requestFocus()
                else if (route.page == Page.Search && !queue && !lyricSide) focusSearch++
            }
            // The hit region stays at the window size even when the visual mask
            // covers only the capsule. A closing player cannot dispatch actions.
            Box(Modifier.fillMaxSize().pointerInput(full) {
                // The modifier itself blocks hit testing of the page below. Do
                // not consume presses meant for the player or its drag handle.
                if (!full) awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }.focusRequester(focus).focusProperties {
                onExit = { if (full) cancelFocusChange() }
                onEnter = { if (!full) cancelFocusChange() }
            }.focusGroup()) {
                Box(Modifier.fillMaxSize().graphicsLayer {
                    val t = progress.value.coerceIn(0f, 1f)
                    val pose = chrome.playerPose(size.width, size.height, density, t, playerOrigin, mask.value)
                    scaleX = pose.scale
                    scaleY = pose.scale
                    translationX = pose.x
                    translationY = pose.y
                    alpha = opacity.value
                    clip = mask.value < 1f
                    if (clip) shape = PlayerMask(pose.maskHeight, pose.corner)
                }) { NowPlaying() }
            }
        }
    }
}

@Composable
private fun Session.Shell(chrome: WindowChrome) {
    val content = remember(library) {
        library.state.distinctUntilChanged { a, b ->
            a.copy(downloads = b.downloads) == b && sameDownloadContent(a.downloads, b.downloads)
        }
    }
    val data = if (route.page == Page.Pending) library.state.collectAsState().value
        else content.collectAsState(library.state.value).value
    LaunchedEffect(data.playlists) { nav.forgetPlaylists(data.playlists.map { it.id }.toSet()) }
    val flow = showingFlow
    val ground = if (flow) CoverFlowReflection.floorColor(colors.background.luminance() < .5f) else colors.background
    Box(Modifier.fillMaxSize().background(ground)) {
        CompositionLocalProvider(LocalBottomClearance provides chrome.clearance) {
            val mode = nav.root to flow
            var previous by remember { mutableStateOf(mode) }
            val motion = detailMotion
            val appear = remember(mode, motion) { Animatable(if (!motion || previous == mode) 1f else 0f) }
            LaunchedEffect(mode, motion) {
                val duration = if (previous.first == mode.first) 240 else 280
                previous = mode
                if (appear.value < 1f) appear.animateTo(1f, tween(duration, easing = EaseInOut))
            }
            // Fade the composed page as one image. Keep the changing opacity out of
            // the glass source so a tab transition does not invalidate every glass panel.
            Column(Modifier.fillMaxSize().drawWithContent {
                drawContent()
                val veil = 1f - appear.value
                if (veil > 0f) drawRect(ground, alpha = veil)
            }.glassSource(LocalChromeGlass.current, ground)
                .padding(top = chrome.top)) {
                data.error?.let { Line(it, Modifier.padding(horizontal = 28.dp), 13, colors.error) }
                val warning = data.scanWarning
                var dismissed by remember(warning) { mutableStateOf(false) }
                if ((route.page == Page.Library || route.page == Page.LocalSettings) && !data.scanning) {
                    if (warning == null) scanResult?.let { result -> ScanResults(result) }
                    else if (!dismissed) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(warning, Modifier.weight(1f), color = colors.error, fontSize = 13.sp)
                        PanelClose({ dismissed = true }, "关闭扫描提示")
                    }
                }
                PageContent(chrome.width) {
                    SelectionBar()
                    Box(Modifier.fillMaxSize()) { Destination(data, chrome.short, chrome.inlineSearchActions) }
                }
            }
            if (flow) {
                val name = when (route.page) {
                    Page.Playlist -> data.playlists.find { it.id == route.id }?.name
                    Page.Detail -> route.flowTitle.ifBlank {
                        route.resolvedEntry?.title ?: route.entry?.title ?: coda.online.sections[route.member]
                    }
                    else -> null
                }
                val inset = with(androidx.compose.ui.platform.LocalDensity.current) {
                    val gap = titleBar?.gap
                    if (gap == null || gap.isEmpty) 180.dp else maxOf(gap.left.toDp(), chrome.width - gap.right.toDp())
                }
                Box(Modifier.fillMaxWidth().height(chrome.top).padding(horizontal = inset), Alignment.Center) {
                    Line(name?.takeIf(String::isNotBlank) ?: route.page.label, size = 17, weight = FontWeight.SemiBold)
                }
            }
            TopChrome(data.scanning || busy > 0, chrome)
            BottomChrome(chrome, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun Session.Destination(data: CollectionState, short: Boolean, inlineSearchActions: Boolean) {
    val page = route
    key(page) {
        DisposableEffect(page) { onDispose { leavePage(page) } }
        val flow = showingFlow
        val recent = if (page.page == Page.History) recents(data.history) else null
        if (flow && route.page != Page.Detail) LibraryFlow(data, recent)
        else when (route.page) {
            Page.Home -> Home(data)
            Page.Search -> Search(data, short, inlineSearchActions)
            Page.Library, Page.History, Page.Likes, Page.Playlist -> LibraryView(data, recent)
            Page.Downloads, Page.Pending -> Downloads(data)
            Page.Collections, Page.Cloud -> Platforms()
            Page.Reports -> ReportsPanel()
            Page.Transfer -> TransferPanel()
            Page.Matching -> MatchingPanel()
            Page.LyricSources -> LyricSourcesPanel()
            Page.Devices -> PreferenceFeed { item { DevicesPanel(short) } }
            Page.Logs -> LogsPanel()
            Page.iCloud -> SyncPanel()
            Page.Update -> About()
            Page.Storage -> Storage()
            Page.Shortcuts -> KeySettings()
            Page.Detail -> Details()
            Page.Settings -> SettingsHome(page, data.syncDir)
            Page.Appearance -> AppearanceSettings()
            Page.Network -> PlaybackSettings()
            Page.System -> SystemSettings()
            Page.LocalSettings -> LocalSettings(data.folders)
            Page.Mix -> MixSettings()
            Page.Lyrics -> LyricSettings()
            Page.Sync -> SyncSettings(data.syncDir)
            Page.Licenses -> Licenses()
            Page.Account, Page.Plugins, Page.PluginDetail, Page.PluginIndexes, Page.CustomSources -> Sources()
        }
    }
}

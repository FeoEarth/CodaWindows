// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.*
import coda.Desktop
import coda.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.awt.Window
import coda.system.pickFiles

internal enum class Page(val label: String) {
    Home("推荐"), Search("探索"), Library("音乐库"), Likes("我喜欢的音乐"), History("最近播放"),
    Downloads("我的下载"), Playlist("歌单"), Detail("详情"), Plugins("插件"), PluginDetail("插件详情"),
    PluginIndexes("插件源"), CustomSources("自定义音源"), Account("账户"),
    Settings("设置"), Appearance("外观与性能"), Network("播放与网络"), System("启动与托盘"),
    LocalSettings("本地音乐与备份"), Licenses("开源许可"), Sync("同步与接力"), Mix("自动混音"), Lyrics("歌词与显示"),
    Reports("听歌报告"), Transfer("歌单迁移"), Update("关于 Coda"), Logs("运行日志"), Devices("播放设备"),
    LyricSources("歌词来源"), Matching("版本与来源"), iCloud("iCloud 同步"), Storage("存储空间"),
    Shortcuts("快捷键"), Collections("我的收藏"), Cloud("音乐云盘"), Pending("下载任务")
}

// Some browse keys include a whole source or shelf. Bound both maps, including
// entries seeded directly during drill-down, and retain recently used rails.
private class RouteCache<V> : LinkedHashMap<Any, V>(16, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, V>) = size > 64
}

internal class Route(val page: Page, val id: String = "", val song: Song? = null, val entry: Entry? = null, val member: String = "") {
    var resolvedEntry by mutableStateOf<Entry?>(null)
    val matching by lazy { MatchState(song) }
    var scroll = LazyListState()
        private set

    // LazyListState retains the last measured items, their layout nodes and
    // closures. Keep the position when this route remains on a tab stack.
    fun detachLists() {
        fun LazyListState.position() = LazyListState(firstVisibleItemIndex, firstVisibleItemScrollOffset).also {
            selected.moveAnchor(this, it)
        }
        scroll = scroll.position()
        scrolls.replaceAll { _, state -> state.position() }
    }
    var filter by mutableStateOf("")
    var sort by mutableStateOf(0)
    var tab by mutableStateOf("")
    val flowFocus = mutableMapOf<Pair<Int, String>, String>()
    var locating by mutableStateOf(false)
    var flowTitle by mutableStateOf("")
    var flowIndex by mutableIntStateOf(0)
    var flowBack by mutableStateOf(false)
    var flowKind by mutableIntStateOf(0)
    var flowOverride by mutableStateOf<Boolean?>(null)
    val selected = SongSelection()
    val downloadPicks = if (page == Page.Downloads || page == Page.Pending) DownloadSelection() else null
    fun clearSelection() {
        selected.clear()
        downloadPicks?.clear()
    }
    var query by mutableStateOf("")
    var keyword by mutableStateOf("")
    var platform by mutableStateOf("")
    var recentSource by mutableStateOf<RecentSource>(RecentSource.Local)
    var showOlderRecents by mutableStateOf(false)
    var combined by mutableStateOf(true)
    var searchVersion by mutableIntStateOf(0)
    val scrolls: MutableMap<Any, LazyListState> = RouteCache()
    val cached: MutableMap<Any, Request> = RouteCache()
    fun allResults(source: String, category: Int) = Route(Page.Search, source).also {
        it.query = keyword
        it.keyword = keyword
        it.platform = source
        it.combined = false
        it.sort = category
    }
    fun matches(other: Route) = page == other.page && id == other.id && song == other.song &&
        entry == other.entry && member == other.member
}

/** Three tab stacks. Library shortcuts replace the library path, as in MainWindow.applyShortcut. */
internal class Navigation {
    private val stacks = mutableMapOf<Pair<Page,String>, ArrayDeque<Route>>()
    var root by mutableStateOf(Page.Home to "")
        private set
    var route by mutableStateOf(Route(Page.Home))
        private set
    init { stacks[root] = ArrayDeque(listOf(route)) }
    private val stack get() = stacks.getValue(root)
    val canPop get() = route !== stack.first()
    val depth get() = if (canPop) stack.size - 1 else 0
    fun select(page: Page, id: String = "", reset: Boolean = false) {
        val key = page to id
        val routes = stacks.getOrPut(key) { ArrayDeque(listOf(Route(page, id))) }
        if (reset || root == key) while (routes.size > 1) routes.removeLast()
        root = key
        route = routes.last()
    }
    fun push(next: Route) {
        if (route.matches(next) && next.page != Page.Search) return
        if (next.page == Page.Settings && stack.any { it.page == Page.Settings }) {
            while (stack.last().page != Page.Settings) stack.removeLast()
            route = stack.last()
            return
        }
        if (stack.size >= 32) stack.removeAt(1)
        stack.addLast(next)
        route = next
    }
    fun pop(): Boolean {
        if (stack.size <= 1) return false
        stack.removeLast()
        route = stack.last()
        return true
    }
    // Browse and detail keys include the global refresh revision at either end.
    // Search has its own cursor/version and survives refreshes in other tabs.
    fun forgetRevision(revision: Int) {
        for (stack in stacks.values) for (page in stack) {
            page.cached.keys.removeAll { key ->
                key is List<*> && (key.firstOrNull() == revision || key.lastOrNull() == revision)
            }
        }
    }
    // On an account change drop remote entities, selection and cached results.
    // Preserve root layout, queries, scroll and navigation in safe local/settings pages.
    fun renewAccounts() {
        for (pages in stacks.values) {
            val cut = pages.indexOfFirst { it.song != null || it.entry != null ||
                it.page in setOf(Page.Detail, Page.Matching, Page.Transfer, Page.LyricSources) }
            if (cut >= 0) while (pages.size > maxOf(1,cut)) pages.removeLast()
            pages.forEach {
                it.cached.clear()
                if (it.recentSource is RecentSource.Platform) it.selectRecents(RecentSource.Local)
                it.resolvedEntry = null
                it.clearSelection()
                it.flowFocus.clear()
                it.flowBack = false
                it.searchVersion++
            }
        }
        route = stack.last()
    }
    fun forgetPlaylists(available: Set<String>) {
        for (pages in stacks.values) {
            val removed = pages.indexOfFirst { it.page == Page.Playlist && it.id !in available }
            if (removed > 0) while (pages.size > removed) pages.removeLast()
        }
        stacks[root]?.lastOrNull()?.let { route = it }
    }
}

internal class Prompt(val title: String, val info: String, val confirm: String, val initial: String?,
    val password: Boolean, val hint: String, val https: Boolean, val destructive: Boolean, val submit: (String) -> Unit)

/** Registering a source for the first time (including cold startup) is not a login.
 * Losing a known, active source is a logout even if its plugin was removed. */
internal class AccountSelection(state: PlatformState) {
    private fun snapshot(state: PlatformState) =
        state.sources.associate { it.id to it.account?.takeIf(String::isNotBlank) }
    private var observed = snapshot(state)
    private val owners = mutableMapOf<String,Pair<String,String>>().apply {
        state.sources.forEach { put(it.id, it.pluginId to it.installation) }
    }
    private var invalid = false
    fun activated(state: PlatformState) = snapshot(state).filter { (id,next) ->
        id in observed && next != null && observed[id] != next
    }.keys
    fun accepts(state: PlatformState): Boolean {
        if (invalid) return false
        val next = snapshot(state)
        // Remember removed guest sources as well. Reusing an id must never
        // reconnect old route caches to a different installation.
        if (state.sources.any { source ->
                owners[source.id]?.let { it != (source.pluginId to source.installation) } == true
            } || observed.any { (id, previous) -> previous != next[id] }) {
            invalid = true
            return false
        }
        state.sources.forEach { owners[it.id] = it.pluginId to it.installation }
        observed = next
        return true
    }
}

// Account-bound jobs may outlive a route, but never the identity that authorized them.
internal class AccountTasks(state: PlatformState, parent: CoroutineScope) {
    val selection = AccountSelection(state)
    val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    val favorites = FavoriteIndex()
    val memberships = mutableMapOf<Pair<String,Triple<String,Long,String>>, Pair<Long,String>>()
}

// Resolve the queue item only when the queue or current ID changes.
internal fun Flow<Playback>.distinctSongs() =
    distinctUntilChanged { a, b -> a.currentId == b.currentId && a.queue === b.queue }
        .map { it.song }.distinctUntilChanged()

internal val LocalSession = staticCompositionLocalOf<Session?> { null }

internal class Session(val app: Desktop, val window: Window, val scope: CoroutineScope, val showMain: () -> Unit,
                       val nav: Navigation = Navigation(), val aggregation: AggregatePreferences = AggregatePreferences(app.preferences)) {
    val player = app.player
    val library = app.library
    val prefs = app.preferences
    var importDefaults: Set<ImportDefault> by mutableStateOf(ImportDefault.read(prefs))
    val graphics = PlayerGraphicsSettings(prefs)
    var displayScale by mutableStateOf(DisplayScale.read(prefs))
        private set

    fun changeDisplayScale(next: DisplayScale) {
        if (next == displayScale) return
        next.store(prefs)
        displayScale = next
    }

    var terms by mutableStateOf(prefs.getInt("disclaimer.acceptedVersion", 0) >= 1)
    var onboarded by mutableStateOf(prefs.getBoolean("onboarding.completed", false))
    val online = app.online
    var accessGuide by mutableStateOf<AccessHelp?>(null)
    private var accounts by mutableStateOf(AccountTasks(online.state.value, scope))
    val selection get() = accounts.selection
    val accountScope get() = accounts.scope
    val favoriteIndex get() = accounts.favorites
    val memberships get() = accounts.memberships
    private fun current() = accountScope.isActive && selection.accepts(online.state.value)

    var sourceIndex by mutableStateOf(online.state.value.sources.associateBy { it.id })
        private set
    var platformMarks by mutableStateOf(online.state.value.activeMarks())
        private set

    fun retainPlatform(state: PlatformState) {
        val sources = state.sources.associateBy { it.id }
        if (sources != sourceIndex) sourceIndex = sources
        platformMarks = state.activeMarks()
    }

    fun accountsChanged(state: PlatformState) {
        if (selection.accepts(state)) return
        // Login may publish the new identity before its UI coroutine resumes.
        selection.activated(state).forEach { participate(it) }
        cancelEntryPlayback()
        accounts.scope.cancel()
        accounts = AccountTasks(state, scope)
        favoriteSong = null
        favoriteSaving = false
        downloadPrompt = null
        playerSheet = null
        prompt = null
        if (panel == PlayerPanel.Add) panel = basePanel
        nav.renewAccounts()
        refresh++
    }

    private var sourceOrder by mutableStateOf(prefs.get("sourceOrder", "").split(',').filter(String::isNotBlank))
    fun ordered(sources: List<Source>) = sources.sortedBy {
        sourceOrder.indexOf(it.id).takeIf { n -> n >= 0 } ?: Int.MAX_VALUE
    }
    fun moveSource(id: String, delta: Int) {
        val ids = ordered(online.state.value.sources.filterNot { it.matchOnly }).map { it.id }.toMutableList()
        val from = ids.indexOf(id)
        if (from < 0 || from + delta !in ids.indices) return
        ids.add(from + delta, ids.removeAt(from))
        val order = ids + sourceOrder.filter { it !in ids }
        val value = order.joinToString(",")
        if (value.length > java.util.prefs.Preferences.MAX_VALUE_LENGTH || order.any { ',' in it }) {
            notify("来源列表无法保存，请检查来源数量及标识")
            return
        }
        prefs.put("sourceOrder", value)
        sourceOrder = order
    }

    // One observer per window. Rows read only their own playing and favorite flags.
    var background by mutableStateOf(false)
    var playerDisplay by mutableStateOf(player.state.value)
        private set
    var audioRoute by mutableStateOf(player.audioRoute.value)
        private set
    val directOutput get() = audioRoute.mode == coda.playback.OutputMode.Direct
    val currentSong by derivedStateOf(structuralEqualityPolicy()) { playerDisplay.song }
    var favoriteKeys by mutableStateOf(emptySet<String>())
        private set

    init {
        scope.launch {
            var firstPlayback = true
            player.contentChanges.collect {
                if (firstPlayback && it.playing && !it.loading) {
                    firstPlayback = false
                    if (!background && !graphics.accelerated) player.prepareForFirstPlayback()
                }
                playerDisplay = it
            }
        }
        scope.launch { player.audioRoute.collect { audioRoute = it } }
        scope.launch {
            library.state.map { it.favorites }.distinctUntilChanged()
                .map { it.mapTo(hashSetOf()) { song -> song.key } }
                .flowOn(Dispatchers.Default)
                .collect { favoriteKeys = it }
        }
    }

    var notice by mutableStateOf<Notice?>(null)
        private set
    private var dismissal: Job? = null
    fun aggregate(sources: List<Source>) = ordered(sources.filter(aggregation::includes))
    fun participate(id: String, guest: Boolean = false, enabled: Boolean = true) {
        aggregation.set(id,guest,enabled)
    }
    var downloadPrompt by mutableStateOf<DownloadPrompt?>(null)
    var playerSheet by mutableStateOf<PlayerSheet?>(null)
    var favoriteSaving by mutableStateOf(false)
        private set
    fun saveFavorite(write: suspend () -> Unit) {
        if (favoriteSaving || !current()) return
        val owner = selection
        favoriteSaving = true
        work {
            try { write() } finally { if (owner === selection) favoriteSaving = false }
        }
    }
    var favoriteSong by mutableStateOf<Song?>(null)
    fun openFavorite(song: Song) { favoriteSong = song }
    fun openGraphics() = openSheet(PlayerTool.Graphics)
    fun openQuality() = openSheet(PlayerTool.Quality)
    fun openLyricSearch() = openSheet(PlayerTool.LyricSearch)
    private fun openSheet(tool: PlayerTool) {
        val playing = player.state.value
        if (tool == PlayerTool.Quality && (playing.mixPercent != null || playing.switching)) return
        val slot = playing.currentId ?: return
        playerSheet = PlayerSheet(tool,slot,playing.song?.key ?: return)
    }
    var pageScrolling by mutableStateOf(false)
        private set
    private var scrollingFeeds = 0

    fun noteFeedScroll(moving: Boolean) {
        scrollingFeeds = (scrollingFeeds + if (moving) 1 else -1).coerceAtLeast(0)
        pageScrolling = scrollingFeeds > 0
    }
    val art = ArtworkCache(source = app, scope = scope)
    val activity = WindowActivity(prefs)
    val collection = coda.IdleCollection(busy = { player.state.value.let { it.playing || it.loading || it.switching } })
    private var trimJob: Job? = null

    fun leavePage(page: Route) {
        val large = page.scroll.layoutInfo.totalItemsCount >= 1_000
        page.locating = false
        page.detachLists()
        if (!large) return
        trimJob?.cancel()
        trimJob = scope.launch {
            // Wait for navigation animations and new cover requests to settle.
            delay(1_500)
            if (background || pageScrolling || player.state.value.loading) return@launch
            art.trim()
            if (player.state.value.playing) return@launch
            if (Runtime.getRuntime().totalMemory() < 64L * 1024 * 1024) return@launch
            withContext(Dispatchers.Default) { collection.request() }
        }
    }
    val route get() = nav.route
    var basePanel by mutableStateOf(PlayerPanel.Artwork)
        private set
    private var visiblePanel by mutableStateOf(basePanel)
    var panel: PlayerPanel
        get() = visiblePanel
        set(value) {
            if (value == PlayerPanel.Lyrics || value == PlayerPanel.Artwork) basePanel = value
            visiblePanel = value
        }
    val lyricDisplay = LyricDisplay(prefs) {
        if (!background && !graphics.accelerated) player.prepareForWindowChange()
    }
    var lyricSide: Boolean
        get() = lyricDisplay.active == LyricMode.Sidebar
        set(value) = lyricDisplay.set(LyricMode.Sidebar, value)
    var overlay: Boolean
        get() = lyricDisplay.active == LyricMode.Desktop
        set(value) = lyricDisplay.set(LyricMode.Desktop, value)
    var mini by mutableStateOf(false)
    var compactWindow by mutableStateOf((window.width - window.insets.left - window.insets.right) in 1..759)
    private var wideFlow by mutableStateOf(prefs.getBoolean("ui.flow", true))
    var flowDefault: Boolean
        get() = !compactWindow && wideFlow
        set(value) { wideFlow = value; prefs.putBoolean("ui.flow", value) }
    val showingFlow get() = !compactWindow && route.canFlow() && (route.flowOverride ?: wideFlow)
    val visibleSelection get() = !showingFlow &&
        (route.selected.isNotEmpty() || (route.downloadPicks?.size ?: 0) > 0)
    var flowKeys: ((KeyEvent) -> Boolean)? = null
    var selectionKeys: ((KeyEvent) -> Boolean)? = null
    var selectionRows: (() -> List<Song>?)? = null
    val commands = Commands(prefs)
    var binding by mutableStateOf<Command?>(null)
    var lyricToolFocus by mutableStateOf(false)
    var lyricLock by mutableStateOf(prefs.getBoolean("ui.lyricLock", false))
        private set
    fun lockLyrics(locked: Boolean) {
        if (locked) lyricToolFocus = false
        lyricLock = locked
        prefs.putBoolean("ui.lyricLock", locked)
    }
    var lyricCenter by mutableStateOf(prefs.getBoolean("ui.lyricCenter", false))
    var lyricOpacity by mutableIntStateOf(prefs.getInt("ui.lyricOpacity", 75).coerceIn(0,100))
    var lyricDouble by mutableStateOf(prefs.getBoolean("ui.lyricDouble", true))
    var overlaySize by mutableIntStateOf(prefs.getInt("ui.overlaySize", 26).coerceIn(14, 64))
        private set
    fun changeOverlaySize(size: Int) {
        overlaySize = size.coerceIn(14, 64)
        prefs.putInt("ui.overlaySize", overlaySize)
    }
    var cardMode by mutableStateOf(false)
    var queue by mutableStateOf(false)
    var full by mutableStateOf(false)
    var playerOrigin by mutableStateOf<PlayerOrigin?>(null)
    var playerDrag by mutableFloatStateOf(0f)
    var translation by mutableStateOf(prefs.getBoolean("showLyricsTranslation", true))
    var phonetic by mutableStateOf(prefs.getBoolean("ui.phonetic", false))
    var furigana by mutableStateOf(prefs.getBoolean("ui.furigana", false))
    var lyricFont by mutableStateOf(prefs.get("ui.lyricFont", ""))
    var lyricSize by mutableIntStateOf(prefs.getInt("ui.lyricSize", 36).coerceIn(16, 42))
    var karaoke by mutableStateOf(prefs.getBoolean("ui.karaoke", true))
    var localEditor by mutableStateOf<Song?>(null)
    var prompt by mutableStateOf<Prompt?>(null)
    var theme by mutableStateOf(prefs.getInt("ui.theme", 0))
    var releaseHiddenUi by mutableStateOf(false)
    var backgroundEconomy by mutableStateOf(prefs.getBoolean("ui.backgroundEconomy", true))
    val motionEnabled get() = graphics.glass.motion && clientAnimations && !highContrast
    val animateUi get() = motionEnabled && !background && !activity.quiet
    var highContrast by mutableStateOf(false)
    var clientAnimations by mutableStateOf(true)
    var titleBar by mutableStateOf<TitleBar?>(null)
    var keyboardFocus by mutableStateOf(false)
    var focusSearch by mutableIntStateOf(0)
    // Focus transfers may deliver the old field's disposal after another field gained focus.
    private var editor: Any? = null
    fun editing(field: Any, focused: Boolean) {
        if (focused) editor = field else if (editor === field) editor = null
    }
    val searches = mutableStateListOf<String>().apply { addAll(storedSearches(prefs)) }
    private var revision by mutableIntStateOf(0)
    var refresh: Int
        get() = revision
        set(value) {
            if (value != revision) {
                nav.forgetRevision(revision)
                revision = value
            }
        }
    var busy by mutableIntStateOf(0)
        private set

    fun collapse() {
        playerSheet = null
        binding = null
        full = false
        queue = false
        lyricSide = false
    }

    fun selectRoot(page: Page, id: String = "", reset: Boolean = false) {
        collapse()
        when (page) {
            Page.Home, Page.Search, Page.Library -> nav.select(page, reset = reset)
            Page.Cloud, Page.History, Page.Downloads, Page.Collections, Page.Likes, Page.Playlist, Page.Pending -> {
                if (nav.root.first == Page.Library && nav.depth == 1 && route.page == page && route.id == id) return
                nav.select(Page.Library, reset = true)
                if (page == Page.Pending) nav.push(Route(Page.Downloads))
                nav.push(Route(page, id))
            }
            else -> nav.push(Route(page, id))
        }
        if (route.page == Page.Search) focusSearch++
    }

    fun go(page: Page, id: String = "", song: Song? = null, entry: Entry? = null, member: String = "") {
        if (page == Page.Home || page == Page.Search || page == Page.Library) return selectRoot(page, reset = true)
        if (page == Page.LyricSources && (full || lyricSide)) return openLyricSearch()
        val next = Route(page, id, song, entry, member)
        if (next.matches(route) && !full && !queue && !lyricSide) return
        if (page == Page.Devices && full) return openSheet(PlayerTool.Devices)
        if (full || queue || lyricSide || binding != null) collapse()
        nav.push(next)
    }

    fun back(): Boolean {
        when {
            prompt != null -> prompt = null
            downloadPrompt != null -> downloadPrompt = null
            favoriteSong != null -> if (!favoriteSaving) favoriteSong = null
            playerSheet != null -> playerSheet = null
            binding != null -> binding = null
            queue -> queue = false
            lyricSide -> lyricSide = false
            full -> full = false
            visibleSelection -> route.clearSelection()
            showingFlow && route.flowBack -> route.flowBack = false
            nav.pop() -> Unit
            else -> return false
        }
        return true
    }

    fun notify(text: String, scan: ScanResult? = null) {
        if (text.isBlank()) return
        dismissal?.cancel()
        val next = Notice(text, scan)
        notice = next
        dismissal = scope.launch {
            delay(next.durationMs)
            if (notice === next) notice = null
        }
    }

    var pendingEntry by mutableStateOf<Entry?>(null)
        private set
    private var entryJob: Job? = null

    fun cancelEntryPlayback() {
        entryJob?.cancel()
        pendingEntry = null
    }

    // Album / playlist playback is an interruptible read. Selecting another
    // entry replaces that read, never an unrelated write or account operation.
    fun loadForPlayback(entry: Entry, task: suspend () -> Unit) {
        if (!current() || entry == pendingEntry) return
        cancelEntryPlayback()
        pendingEntry = entry
        entryJob = launchWork("") {
            try { task() }
            finally { if (currentCoroutineContext().isActive) pendingEntry = null }
        }
    }

    fun work(success: String = "", task: suspend () -> Unit) {
        if (current()) launchWork(success, task = task)
    }

    private fun launchWork(success: String, owner: CoroutineScope = accountScope, task: suspend () -> Unit): Job =
        owner.launch {
            if (owner !== scope && !current()) return@launch
            val page = route.page.name.lowercase()
            busy++
            try {
                task()
                ensureActive()
                if (current() && success.isNotBlank()) notify(success)
            } catch (e: TimeoutCancellationException) {
                diagnostics.event("ui.$page.timeout", e)
                notify(safeError(e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                diagnostics.event("ui.$page.failed", e)
                notify(safeError(e))
            } finally {
                busy--
            }
        }

    fun ask(title: String, info: String = "", confirm: String = "确定", initial: String? = null,
            password: Boolean = false, hint: String = "请输入", https: Boolean = false,
            destructive: Boolean = false, submit: (String) -> Unit) {
        val owner = selection
        if (current()) prompt = Prompt(title, info, confirm, initial, password, hint, https, destructive) {
            if (owner === selection && current()) submit(it)
        }
    }

    @JvmOverloads fun create(songs: List<Song> = emptyList(), saved: () -> Unit = {}) {
        val origin = route
        val navigate = songs.isEmpty() && !full && !queue && !lyricSide && favoriteSong == null
        ask("新建歌单", confirm = "创建", initial = "", hint = "歌单名称") { name ->
            work {
                val id = library.createPlaylist(name)
                if (songs.isNotEmpty()) library.add(id, songs)
                saved()
                if (navigate && route === origin && !full && !queue && !lyricSide && favoriteSong == null)
                    go(Page.Playlist, id)
                else notify("已保存到歌单「$name」")
            }
        }
    }

    fun choose(title: String, directory: Boolean = false, save: String? = null, multi: Boolean = false,
               extensions: List<String> = emptyList(), accept: (List<String>) -> Unit) {
        val owner = selection
        val chosen = try {
            pickFiles(window,title,directory,multi,save,extensions)
        } catch (e: Exception) {
            diagnostics.event("file.picker.failed", e)
            notify(safeError(e))
            return
        }
        if (chosen.isEmpty() || owner !== selection || !current()) return
        if (save == null) {
            accept(chosen.map { it.absolutePath })
            return
        }
        val destination = saveDestination(chosen.first(), save)
        val paths = listOf(destination.absolutePath)
        if (destination.exists()) ask("覆盖已有文件？", paths.first(), "覆盖", destructive = true) { accept(paths) }
        else accept(paths)
    }

    var scanResult by mutableStateOf<ScanResult?>(null)
    private var scanGeneration = 0L

    fun clearScanNotice() {
        if (notice?.scan != null) notice = null
    }

    fun scan(paths: List<String> = emptyList(), offerPlayback: Boolean = false, ignored: Int = 0, retry: Boolean = false) {
        val generation = ++scanGeneration
        launchWork("", owner = scope) {
            clearScanNotice()
            val report = if (retry) library.retryScan(paths) else library.scanReport(paths)
            val result = ScanResult(report, offerPlayback, ignored)
            if (scope.isActive && generation == scanGeneration) {
                scanResult = result
                if ((route.page != Page.Library && route.page != Page.LocalSettings) || full) {
                    val hint = if (result.failures.isEmpty()) "" else "\n可在音乐库查看并重试失败项"
                    notify(result.summary + hint, result)
                }
            }
        }
    }

    fun importFolder() = choose("添加音乐文件夹", directory = true, multi = true) { scan(it) }

    private fun plainSpace(e: KeyEvent) = e.key == Key.Spacebar && !e.isAltPressed && !e.isCtrlPressed &&
        !e.isShiftPressed && !e.isMetaPressed

    // Let a focused Compose control consume Space before falling back to playback.
    fun unhandledSpace(e: KeyEvent): Boolean {
        if (!plainSpace(e) || e.type != KeyEventType.KeyDown || editor != null || binding != null ||
            prompt != null || ModalGate.active || commands.menu.open || !full && !queue && !lyricSide && flowKeys != null) return false
        runCommand(commands.match(e) ?: return false)
        return true
    }

    fun handleKey(e: KeyEvent): Boolean {
        if (ModalGate.active || prompt != null) return false
        if (binding == null && menuKey(e)) return true
        if (e.type != KeyEventType.KeyDown) return false
        if (binding != null) return captureBinding(e)
        if (e.key == Key.Escape || e.isAltPressed && e.key == Key.DirectionLeft) return back()
        if (editor != null && (commands.match(e) != Command.Search ||
            !searchFromEditor(commands.keys[Command.Search] ?: Command.Search.shortcut))) return false
        if (!full && !queue && !lyricSide) {
            if (flowKeys?.invoke(e) == true || selectionKeys?.invoke(e) == true) return true
            // A focused control owns the unmodified activation key, even on the cover turntable.
            if (flowKeys != null && !e.isCtrlPressed && !e.isAltPressed &&
                (e.key == Key.Spacebar || e.key == Key.Enter || e.key == Key.NumPadEnter)) return false
        }
        if (plainSpace(e)) return false
        val command = commands.match(e) ?: return false
        runCommand(command)
        return true
    }
}

internal fun saveDestination(file: java.io.File, suggested: String): java.io.File {
    val ext = java.io.File(suggested).extension
    return if (ext.isEmpty() || file.name.endsWith(".$ext", ignoreCase = true)) file
    else java.io.File(file.parentFile, file.name.trimEnd('.') + ".$ext")
}

internal val Session.diagnostics get() = app.log

internal fun safeError(e: Throwable): String = when (e) {
    is coda.plugins.PluginFailure -> coda.plugins.pluginProblem(e)
    is java.net.SocketTimeoutException, is TimeoutCancellationException -> "请求超时，请稍后重试"
    is java.net.UnknownHostException, is java.net.ConnectException -> "无法连接服务，请检查网络"
    is java.nio.file.FileSystemException, is java.io.FileNotFoundException, is SecurityException,
    is coda.plugins.LxServiceLimit, is coda.plugins.LxServiceCoolingDown, is coda.plugins.LxServiceUnavailable ->
        coda.online.installationProblem(e)
    else -> e.message?.takeIf { it.length in 1..160 && it.any { c -> c in '一'..'龥' } && !looksLikeLoginData(it) &&
        !it.contains(Regex("(?i)(cookie|token|authorization|password|https?:|[?=]|bearer|secret)")) }
        ?: "操作未完成，请检查文件、插件权限和网络后重试"
}

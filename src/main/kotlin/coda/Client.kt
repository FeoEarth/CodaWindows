// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.core.*
import coda.library.DesktopLibrary
import coda.library.StoragePaths
import coda.library.PortableSettingsCodec
import coda.library.StorageArea
import coda.library.storageSnapshot
import coda.lyrics.TranscriptStore
import coda.system.MusicProxy
import coda.online.*
import coda.playback.DesktopPlayer
import coda.plugins.PluginHost
import coda.plugins.PluginPriority
import coda.plugins.PluginSweep
import coda.plugins.WorkerPool
import coda.plugins.syncPackages
import coda.plugins.packageEnvelope
import coda.system.WebRuntime
import coda.system.WindowsSystem
import com.sun.jna.Platform
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.nio.file.Path
import java.util.prefs.PreferenceChangeListener
import java.util.prefs.Preferences

internal val desktopPreferences: Preferences by lazy { Preferences.userRoot().node("org/feoearth/coda/windows") }

internal class Client(
    private val data: File, bin: Path, private val system: WindowsSystem, override val log: Diagnostics,
    private val host: PluginHost, private val exit: () -> Unit, awaitRenderer: () -> Unit = {},
) : Desktop, AutoCloseable {
    override val preferences = desktopPreferences.also { MusicProxy.enabled = it.getBoolean(MusicProxy.PREFERENCE, true) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO +
        CoroutineExceptionHandler { _, error -> log.event("background.failure",error) })
    private val updatesDelegate = lazy { coda.update.UpdateStore(preferences, log) }
    override val updates by updatesDelegate
    private val driveDelegate = lazy { coda.cloud.DriveSession(data, bin.resolve("coda-drive.exe").toFile()) }
    override val drive by driveDelegate
    private val lx = LxRegistry(data.resolve("lx"), log)
    private val gate = Gateway(host,lx,log)
    override val logins = LoginSharing(gate)
    private val accounts = Accounts(gate, scope)
    private val catalog = MusicCatalog(gate)
    private val management = Management(gate)
    override val online: Online = Platforms(gate,accounts,management,catalog)
    private val storagePaths = StoragePaths(data.toPath(), if (Platform.isWindows()) coda.system.home else null)
    private val streamDirectory = storagePaths.current(StorageArea.Media).toFile()
    private val cacheRevision = MutableStateFlow(0L)
    override val playbackCacheMiB = MutableStateFlow(0)
    private val cache = MediaCache(streamDirectory,storagePaths.managed(StorageArea.Media)) { playbackCacheMiB.value }

    // This runs on the IO scope. Volume capacity can block on Windows. Only
    // count spool files, never the library, downloads or files linked elsewhere.
    private fun updateCacheLimit() {
        playbackCacheMiB.value = when {
            !preferences.getBoolean(CACHE_ENABLED,true) -> 0
            !preferences.automaticCache() -> preferences.manualCacheMiB()
            else -> automaticCacheMiB(streamDirectory.usableSpace, cache.bufferedBytes())
        }
        cache.trim()
    }
    private val streams = Streams(gate,cache,::playbackPreference)
    private fun playbackPreference(): String =
        preferences.get(if (streams.metered) "audioQualityMetered" else "audioQuality", "exhigh")
    private val sourcesReady = CompletableDeferred<Unit>()
    override val library = DesktopLibrary(data.resolve("library").toPath(),bin,log::event,storagePaths) { song,selection,refresh ->
        sourcesReady.await()
        streams.downloads.resolve(song,selection,refresh)
    }
    override val player = DesktopPlayer(data,bin.toFile(),streams)
    override val lyrics = TranscriptStore(player,gate,catalog,preferences,library,data.resolve("lyrics"),storagePaths)
    private val art = storagePaths.current(StorageArea.Covers).toFile().also { data.resolve("pictures").mkdirs() }
    override val artworkGeneration = MutableStateFlow(0L)
    private val picture = MutableStateFlow<Triple<Song,Long,String>?>(null)
    val currentPicture = picture.asStateFlow()
    private val artworkStore = Artwork(art,gate,log,
        { preferences.getBoolean("artwork.anonymousDisplay",true) }, { artworkGeneration.value },
        { library.offline(it) != null },storagePaths)
    private val settingsListener = PreferenceChangeListener { event ->
        if (event.key == "artwork.anonymousDisplay") artworkGeneration.update { it + 1 }
        if (event.key == MusicProxy.PREFERENCE) MusicProxy.enabled = preferences.getBoolean(MusicProxy.PREFERENCE, true)
        // Never serialize preference keys or values. Some keys include track IDs or account data.
        val group = when (event.key) {
            "audioQuality", "audioQualityMetered", "playbackSourceMode", "sourceOrder", "preferSpatialAudio", LX_RACE_PREFERENCE -> "audio"
            "lyrics.amll", "lyrics.match", "showLyricsTranslation", "ui.phonetic", "ui.furigana" -> "lyrics"
            "ui.theme", "artwork.anonymousDisplay" -> "appearance"
            "hotkeys", "notifications", "minimizeToTray", MusicProxy.PREFERENCE -> "system"
            CACHE_SIZE, CACHE_AUTOMATIC, CACHE_ENABLED -> "storage"
            else -> null
        }
        if (group == "storage") cacheRevision.update { it + 1 }
        if (group == "audio") {
            val relevant = when (event.key) {
                "audioQuality" -> !streams.metered
                "audioQualityMetered" -> streams.metered
                else -> true
            }
            if (relevant) player.preloadPolicyChanged(modeChanged = event.key == "playbackSourceMode")
        }
        if (group != null) log.event("settings.$group.changed")
    }
    override fun artworkFailure(error: Exception) = log.event("artwork.ui.decode",error)
    private val reporter = PlaybackEvents(gate,library,log)
    // Restored playback and downloads can request artwork before showWindow.
    init { awaitRenderer() }
    private val reporting = scope.launch { reporter.drain() }
    private val history = scope.launch { reporter.observe(player) }

    init {
        host.priority = ::pluginPriority
        preferences.addPreferenceChangeListener(settingsListener)
        scope.launch {
            cacheRevision.collectLatest {
                while (isActive) {
                    updateCacheLimit()
                    val period = if (playbackCacheMiB.value == 0) 15_000 else 120_000
                    repeat(600_000 / period) {
                        delay(period.toLong())
                        cache.trim()
                    }
                }
            }
        }
        streams.offline = library::offline
        streams.downloaded = library::downloadedAudio
        gate.savedLxMatches = SavedLxMatches(library.state)
        streams.preferSpatialAudio = { preferences.getBoolean("preferSpatialAudio", false) }
        streams.raceLx = { preferences.getBoolean(LX_RACE_PREFERENCE,true) }
        streams.mode = { preferences.get("playbackSourceMode", "auto") }
        streams.sourceOrder = { preferences.get("sourceOrder","").split(',') }
        streams.downloadPreference = { downloadPreference(preferences, streams.metered) }
        player.diagnostics = log
        scope.launch {
            player.contentChanges.map { it.playing }.distinctUntilChanged().collectLatest { playing ->
                while (isActive) {
                    // Keep the last known cost when Windows temporarily has no route.
                    val network = coda.system.networkStatus()
                    val cost = network.metered ?: streams.metered
                    if (cost != streams.metered || network.disconnected != streams.disconnected) {
                        streams.metered = cost
                        streams.disconnected = network.disconnected
                        player.preloadPolicyChanged()
                    }
                    delay(if (playing) 5_000 else 30_000)
                }
            }
        }
        scope.launch {
            library.state.map { it.error }.distinctUntilChanged().filterNotNull().collect { log.event("library.error") }
        }
        scope.launch {
            artworkStore.pruneOffline(library.state.value.downloads)
            var previous = library.state.value.downloads.associate { it.id to it.status }
            library.state.map { it.downloads }.distinctUntilChanged(::sameDownloadContent)
                .map { it.associateBy { row -> row.id } }
                .combine(gate.state.map { it.sources }.distinctUntilChanged()) { jobs, sources -> jobs to sources }
                .collect { (jobs, sources) ->
                    val now = jobs.mapValues { it.value.status }
                    for ((id,state) in now) {
                        if (previous[id] == state) continue
                        log.event("download." + state.name.lowercase())
                        if (state != DownloadStatus.COMPLETE) continue
                        val song = jobs.getValue(id).song
                        if (previous[id] != null) player.preloadPolicyChanged(song)
                        if (previous[id] == null || sources.none { it.id == song.sourceId }) continue
                        coroutineScope {
                            launch { saveMetadata("cover") { artwork(song) } }
                            launch { saveMetadata("lyrics") { lyrics.saveOffline(song) } }
                        }
                    }
                    if (previous != now) artworkStore.pruneOffline(jobs.values)
                    previous = now
                }
        }
        gate.invalidated = { id ->
            artworkGeneration.update { it + 1 }
            streams.invalidate(id)
            player.invalidate(id)
            lyrics.refresh()
        }
        library.playback = { player.state.value }
        library.cloudScope = { drive.identity + "|" + preferences.get("driveRoot","/") }
        library.activeAccounts = { gate.state.value.sources.mapNotNull { s -> s.account?.let { s.id to it } }.toMap() }
        library.cloudStorage = { drive.storage(preferences.get("driveRoot","/")) }
        library.accounts = { gate.state.value.accounts }
        library.clearMediaCache = {
            cache.clearUnused()
            artworkStore.pruneOffline(library.state.value.downloads)
            storagePaths.clearGenerated(StorageArea.Media)
            storagePaths.clearGenerated(StorageArea.Covers)
            lyrics.refresh()
        }
        library.account = {
            val active = gate.state.value.sources.filter { it.account != null }
            val current = player.state.value.song?.sourceId
            (active.firstOrNull { it.id == current } ?: active.singleOrNull())?.let { it.id to it.account!! }
        }
        library.preferences = {
            mapOf(PortableSettingsCodec.QUALITY to preferences.get("audioQuality","exhigh"),
                PortableSettingsCodec.METERED to preferences.get("audioQualityMetered","exhigh").let { if (it == "jymaster") "master" else it },
                PortableSettingsCodec.ANNOTATION to when {
                    preferences.getBoolean("ui.furigana",false) -> "furigana"
                    preferences.getBoolean("ui.phonetic",false) -> "romaji"
                    else -> "off"
                },
                PortableSettingsCodec.TRANSLATION to preferences.getBoolean("showLyricsTranslation",true))
        }
        library.applyPreferences = { entries ->
            entries.forEach { (key,value) ->
                when (key) {
                    PortableSettingsCodec.QUALITY -> preferences.put("audioQuality",value as String)
                    PortableSettingsCodec.METERED -> preferences.put("audioQualityMetered",if (value == "master") "jymaster" else value as String)
                    PortableSettingsCodec.ANNOTATION -> {
                        preferences.putBoolean("ui.phonetic",value == "romaji")
                        preferences.putBoolean("ui.furigana",value == "furigana")
                    }
                    PortableSettingsCodec.TRANSLATION -> preferences.putBoolean("showLyricsTranslation",value as Boolean)
                }
            }
        }
        library.syncSubscriptions = { preferences.getBoolean("syncSubscriptions",false) }
        library.subscriptions = { host.packages.indexes().map { it.url } }
        library.exportAccount = logins::export
        library.importAccount = { account, fields -> logins.recipient(account).receive(fields) }
        library.syncPackages = host::syncPackages
        library.packageEnvelope = host::packageEnvelope
        library.receivePackage = management::receivePackage
        library.applySubscriptions = { additions,removals ->
            host.packages.mergeIndexes(additions.toSet(),removals.toSet())
            scope.launch { gate.refresh() }
        }
        scope.launch { lyrics.run() }
        scope.launch { log.monitorUi() }
        scope.launch {
            try {
                try { lx.restore() } catch (e: Exception) { ensureActive(); log.event("lx.restore",e) }
                // StateFlow emits the current generation even with zero installed plugins.
                host.changes.collect {
                    try { log.measure("plugins.refresh", started = false) { gate.refresh() }; artworkGeneration.update { it + 1 } }
                    catch (_: Exception) { ensureActive() }
                    finally { sourcesReady.complete(Unit) }
                }
            } finally { sourcesReady.complete(Unit) }
        }
        scope.launch {
            delay(10_000)
            while (isActive) { accounts.refreshSessions(); delay(60_000) }
        }
        // A batch search can fan out to many providers. Give recently used
        // ones two minutes and reclaim the cold tail after 30 seconds.
        scope.launch {
            while (isActive) {
                val before = System.nanoTime()
                repeat(4) {
                    delay(30_000)
                    if (!WorkerPool.hasWorkers()) return@repeat
                    val now = System.nanoTime()
                    val sweep = PluginSweep(now - 120_000_000_000L, pluginPriority(), now - 30_000_000_000L)
                    host.release(sweep)
                    lx.release(sweep)
                }
                coda.lyrics.AmllStorage.releaseShared(before)
            }
        }
        scope.launch { mediaControls() }
        player.radioLoader = { tail, recent ->
            personalRadioBatch(tail, recent, { gate.snapshot(tail.sourceId) }) {
                catalog.browse(tail.sourceId, "getPersonalFm").songs
            }
        }
        scope.launch { if (Platform.isWindows() && !hotkeys(preferences.getBoolean("hotkeys",true))) log.event("hotkeys.busy") }
    }
    // The current transcript, playback queue, media leases and on-disk files
    // stay live. Clearing a lookup cache must not trigger a provider refresh.
    fun releaseBackgroundCaches(pressure: Boolean = false) {
        decodeBitmaps.clear()
        player.releaseIdleResources(pressure)
        lyrics.releaseCached()
        coda.lyrics.AmllStorage.releaseShared()
        coda.lyrics.LyricTextIdentity.clearCaches()
        coda.lyrics.LyricTitle.clearCache()
        coda.library.releaseRawAnalysis()
    }

    private fun pluginPriority(): PluginPriority {
        val p = player.state.value
        val current = p.resolvedProvider.ifBlank { p.selection.provider }.ifBlank { p.song?.sourceId.orEmpty() }
        return PluginPriority(current.takeIf { it.isNotEmpty() && it != "local" }, player.upcomingSource())
    }

    fun releaseIdlePlugins(before: Long, pressure: Boolean = false): Int {
        val sweep = PluginSweep(before, if (pressure) PluginPriority() else pluginPriority())
        return host.release(sweep, background = true) + lx.release(sweep)
    }

    private suspend fun saveMetadata(kind: String, save: suspend () -> Unit) {
        try {
            if (withTimeoutOrNull(15_000) { save(); true } == null) log.event("download.$kind.timeout")
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { log.event("download.$kind.failed",error) }
    }

    private suspend fun mediaControls() = coroutineScope {
        launch {
            combine(player.contentChanges.map { it.song }.distinctUntilChanged(),artworkGeneration) { song, generation ->
                song to generation
            }.collectLatest { (song,generation) ->
                picture.value = null
                if (song != null) try {
                    artwork(song)?.let {
                        ensureActive()
                        picture.value = Triple(song,generation,it.absolutePath)
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Exception) { log.event("artwork.system.failed",error) }
            }
        }
        var last: String? = null
        // Filter before combine so subsecond ticks don't enqueue channel work
        // or allocate a key list. New artwork still updates SMTC immediately.
        val timeline = player.state.distinctUntilChanged(::sameMediaTimeline)
        combine(timeline,picture) { state, image -> state to image }
            .collect { (state, image) ->
                val song = state.song
                val cover = image?.takeIf { it.first == song && it.second == artworkGeneration.value }
                system.update(song?.title.orEmpty(), song?.artist.orEmpty(), song?.album.orEmpty(),
                    state.playing && !state.loading, state.positionMs, state.durationMs, cover?.third, cover?.second ?: 0)
                if (state.playing && !state.loading && song != null && last != state.currentId) {
                    if (preferences.getBoolean("notifications",false)) system.notify(song.title,song.artist)
                    last = state.currentId
                }
            }
    }
    internal suspend fun coverPreview(song: Song) = artworkStore.preview(song)

    private suspend fun artwork(song: Song): File? = try {
        artworkStore.load(song)
    } catch (cancel: CancellationException) { throw cancel }
    catch (error: Exception) { log.artworkError(error); throw error }

    override suspend fun cover(song: Song) = withContext(Dispatchers.IO) {
        val epoch = artworkGeneration.value
        val bytes = try {
            artworkStore.loadBytes(song)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) { log.artworkError(error); throw error }
        bytes?.also { check(epoch == artworkGeneration.value) }
    }
    override suspend fun restore(playback: Playback) = player.restore(playback)
    override var autoStart: Boolean
        get() = system.autoStart
        set(value) { system.autoStart = value }
    override val registeredKeys get() = system.registeredKeys
    override fun hotkeys(enabled: Boolean) = system.hotkeys(enabled)
    override fun webVersion() = WebRuntime.version()
    override fun installWeb() = WebRuntime.install()
    override suspend fun exportLogs(file: String) = withContext(Dispatchers.IO) { log.export(File(file)) }
    override suspend fun checkLxLatency(song: Song,id: String) = streams.checkLxLatency(song,id)
    override fun canMatch(source: String) = gate.allowed(source, "automatic")

    override suspend fun prepareSearch(sources: List<String>) {
        if (sources.isEmpty() || streams.disconnected || streams.metered) return
        try {
            withContext(Dispatchers.IO) {
                if (!streams.disconnected && !streams.metered && !coda.system.memoryPressure() && player.canWarmSearch())
                    host.prepareSearch(sources)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { log.event("plugins.prepare.failed", failure) }
    }
    override fun transferIdentity(source: String) = gate.snapshot(source)
    override fun transferAppend(source: String) = gate.owner(source).manifest.extensions.append == source
    override suspend fun validateTransfer(source: String): Boolean {
        val account = gate.source(source).account ?: return false
        val login = gate.owner(source).login(source,account) ?: return false
        if ("validate" !in gate.source(source).members) return true
        val status = gate.call(source,"validate",org.json.JSONObject(login.credentials.value),account = account)
        return status == "valid" || (status as? org.json.JSONObject)?.optString("status") == "valid"
    }
    override suspend fun storage() = withContext(Dispatchers.IO) {
        cacheRevision.update { it + 1 }
        storageSnapshot(storagePaths.data,cache.bufferedBytes(idleOnly = true),storagePaths)
    }
    override suspend fun storageLocation(areas: Set<StorageArea>, parent: String?) = withContext(Dispatchers.IO) {
        storagePaths.select(areas,parent?.let { Path.of(it) })
    }
    override suspend fun undoStorageLocation(area: StorageArea) = withContext(Dispatchers.IO) {
        storagePaths.undo(area)
    }
    override suspend fun clearCache(kind: StorageArea) = withContext(Dispatchers.IO) {
        log.measure("storage.clear") { clearCacheFiles(kind) }
    }
    private suspend fun clearCacheFiles(kind: StorageArea) {
        when (kind) {
            StorageArea.Media -> {
                cache.clearUnused()
                storagePaths.clearGenerated(kind)
            }
            StorageArea.Covers -> {
                library.clearGeneratedCovers()
                storagePaths.clearGenerated(kind)
                artworkGeneration.update { it + 1 }
            }
            StorageArea.Lyrics -> {
                storagePaths.clearGenerated(kind)
                lyrics.refresh()
            }
            StorageArea.Offline -> error("请在下载中心管理离线音乐")
        }
    }
    override fun quit() = exit()
    override fun close() {
        preferences.removePreferenceChangeListener(settingsListener)
        runBlocking {
            history.cancelAndJoin()
            withTimeoutOrNull(1000) { reporting.join() }
        }
        scope.cancel()
        if (updatesDelegate.isInitialized()) runCatching { updates.close() }.onFailure { log.event("shutdown.failure", it) }
        for (service in listOfNotNull<AutoCloseable>(player,if (driveDelegate.isInitialized()) drive else null,library,streams,cache,lx,host)) {
            runCatching { service.close() }.onFailure { log.event("shutdown.failure",it) }
        }
        preferences.flush()
    }
}

internal fun sameMediaTimeline(a: Playback, b: Playback) =
    a.currentId == b.currentId && a.song == b.song && a.playing == b.playing && a.loading == b.loading &&
        a.positionMs / 1000 == b.positionMs / 1000 && a.durationMs == b.durationMs

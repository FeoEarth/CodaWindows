// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.*
import org.json.JSONObject
import coda.core.DownloadStatus.COMPLETE
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.*

internal class DesktopLibrary(
    private val root: Path, bin: Path, private val diagnostic: ((String, Throwable?) -> Unit)?,
    private val storage: StoragePaths? = null, resolver: Resolver,
) : LibraryControls {
    constructor(root: Path, bin: Path, resolver: Resolver) : this(root, bin, null, null, resolver)

    @Volatile internal var cloudScope: () -> String = { "" }
    @Volatile internal var cloudStorage: (() -> SyncStorage)? = null
    @Volatile var clearMediaCache: () -> Unit = {}
    @Volatile var preferences: () -> Map<String, Any> = { emptyMap() }
    @Volatile var applyPreferences: (Map<String, Any>) -> Unit = {}
    @Volatile var activeAccounts: (() -> Map<String, String>)? = null
    @Volatile internal var exportAccount: (Account) -> JSONObject = { error("账户导出未连接") }
    @Volatile internal var importAccount: suspend (Account, JSONObject) -> Unit = { _, _ -> error("账户导入未连接") }
    @Volatile var accounts: () -> List<Account> = { emptyList() }
    @Volatile var account: () -> Pair<String, String>? = { null }
    @Volatile var playback: () -> Playback? = { null }
    @Volatile var syncPackages: () -> Map<String, JSONObject> = { error("插件分享未连接") }
    @Volatile var packageEnvelope: (String, String) -> JSONObject = { _, _ -> error("插件分享未连接") }
    @Volatile var receivePackage: suspend (String, JSONObject, JSONObject) -> Unit = { _, _, _ -> error("插件分享未连接") }
    private val incoming = MutableStateFlow<List<PackageCandidate>>(emptyList())
    override val sharedPlugins = incoming.asStateFlow()
    @Volatile var subscriptions: () -> List<String> = { emptyList() }
    @Volatile var applySubscriptions: (List<String>, List<String>) -> Unit = { _, _ -> }
    @Volatile var syncSubscriptions: () -> Boolean = { false }

    private val path = root.resolve("catalog.json")
    private val journal = ListeningJournal(root.resolve("listening.json"))
    private val transfers = root.resolve("transfer.json")
    private val covers = root.resolve("covers")
    private val probe = MediaProbe(bin, covers, storage?.managed(StorageArea.Covers))
    private val clock = SyncClock(root.resolve("device.json"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writer = Mutex()
    private val scans = Mutex()
    private val syncLock = Mutex()
    @Volatile private var catalog = loadLibraryFiles(path, journal, transfers).checkOfflineFiles(storage)
    @Volatile private var transferDirty = false
    @Volatile private var lastTransferWrite = 0L
    private val mutable = MutableStateFlow(catalog.projection())
    override val state = mutable.asStateFlow()
    private val transferState = MutableStateFlow<Map<String, TransferSample>>(emptyMap())
    override val transferProgress = transferState.asStateFlow()
    private val currentCatalog = MutableStateFlow(catalog)
    override val snapshots = currentCatalog.asStateFlow()
    private val profiles = MutableStateFlow<List<String>>(emptyList())
    override val deviceProfiles = profiles.asStateFlow()
    private data class Offer(val digest: String, val identity: HandoffIdentity, val label: String)
    private val offers = MutableStateFlow(emptyMap<String, Offer>())
    // Both panels subscribe again after a sign-in change. Do not display a
    // previous account's device or title while waiting for its next sync.
    override val handoffs = combine(offers, state.map { it.devices }.distinctUntilChanged()) { pending, devices ->
        if (devices.isEmpty()) return@combine emptyMap<String, String>()
        val active = users(bindings()).toSet()
        devices.mapNotNull { id ->
            pending[id]?.takeIf { it.identity in active }?.let { id to it.label }
        }.toMap()
    }.distinctUntilChanged()

    private fun bindings(): Map<String, String> =
        activeAccounts?.invoke()?.toSortedMap() ?: account()?.let { mapOf(it) }.orEmpty()

    private fun users(bindings: Map<String, String>) = bindings.mapNotNull { (source, value) ->
        identity(source to value)
    }.sortedBy { it.binding != null }

    @Volatile internal var connectionCost: () -> Boolean? = { coda.system.meteredNetwork() }
    private val downloads = DownloadCoordinator(
        scope, writer, root, resolver, probe, { connectionCost() }, ::report,
        object : DownloadQueue {
            // Queue edits (including pause and failure) start from the latest progress.
            override val tasks get() = catalog.withTransfers(transferState.value).tasks
            override val directory get() = catalog.view.downloadDir
            override val changes = snapshots.map { it.tasks }

            override fun saveTasks(tasks: List<Task>) {
                save(catalog.copy(tasks = tasks))
                val running = tasks.asSequence().filter { it.job.status == DownloadStatus.RUNNING }
                    .mapTo(HashSet()) { it.job.id }
                transferState.update { current -> current.filterKeys { it in running } }
            }

            // Keep frequent ticks independent of the total number of downloaded files.
            override fun progress(task: Task) {
                val job = task.job
                transferState.recordTransfer(job.id, TransferSample(job.bytes, job.total))
                transferDirty = true
                val now = System.nanoTime()
                if (now - lastTransferWrite >= 1_000_000_000L) {
                    try {
                        flushTransfers()
                    } catch (failure: Exception) {
                        report("library.transfer.flush.failed", failure)
                    }
                }
            }

            override fun showError(message: String) {
                mutable.update { it.copy(error = message) }
            }
        },
        storage,
    )

    init {
        downloads.start()
        scope.launch { recordListening() }
        scope.launch { foldListening() }
    }

    private fun flushTransfers() {
        val samples = transferState.value
        if (samples.isEmpty()) {
            Files.deleteIfExists(transfers)
            transferDirty = false
            return
        }
        transfers.atomicWrite(transferJournal(samples, catalog.generation))
        transferDirty = false
        lastTransferWrite = System.nanoTime()
    }

    private fun save(next: Catalog) {
        val stored = next.withTransfers(transferState.value).copy(generation = uuid())
        path.writeCatalog(stored)
        // The atomic replacement commits the edit and invalidates both old journals.
        // A cleanup error must never make the download coordinator roll back a published file.
        transferDirty = false
        journal.committed()
        publish(stored)
        cleanupJournal(journal.file, "library.listening.cleanup.failed")
        cleanupJournal(transfers, "library.transfer.cleanup.failed")
    }

    private fun cleanupJournal(file: Path, action: String) {
        try {
            Files.deleteIfExists(file)
        } catch (failure: Exception) {
            report(action, failure)
        }
    }

    private fun publish(next: Catalog) {
        val prior = catalog
        val shown = mutable.value
        catalog = next
        currentCatalog.value = next
        val visible = next.visibleState(prior, shown)
        if (visible !== shown) mutable.value = visible
    }

    private suspend fun change(action: (Catalog) -> Catalog) = withContext(Dispatchers.IO) {
        writer.withLock {
            currentCoroutineContext().ensureActive()
            val before = catalog
            val next = action(before)
            if (next !== before) save(next)
        }
    }

    private suspend fun edit(action: CollectionState.() -> CollectionState) =
        change { it.copy(view = it.view.action()) }

    override suspend fun favorite(song: Song, enabled: Boolean) = favorite(listOf(song), enabled)

    override suspend fun favorite(songs: List<Song>, enabled: Boolean) = edit {
        // Each single addition moves the song to the front. Preserve that order in one commit.
        val selected = buildMap { songs.asReversed().forEach { putIfAbsent(it.key, it) } }
        val kept = favorites.filterNot { it.key in selected }
        copy(favorites = if (enabled) selected.values + kept else kept)
    }

    override suspend fun played(song: Song) = change { data ->
        // A repeat or resume can start a new listening event without changing
        // the recent list. Still commit changed metadata for the same key.
        val history = data.view.history
        if (history.firstOrNull() == song) return@change data
        val recent = buildList(minOf(1000, history.size + 1)) {
            add(song)
            for (previous in history) {
                if (previous.key != song.key) add(previous)
                if (size == 1000) break
            }
        }
        data.copy(view = data.view.copy(history = recent))
    }

    @Volatile private var meter = ListeningMeter()
    private suspend fun foldListening() {
        while (true) {
            delay(60_000)
            try {
                writer.withLock {
                    if (transferDirty) flushTransfers()
                    if (journal.pending) save(catalog)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report("library.listening.fold.failed", failure)
            }
        }
    }

    private suspend fun recordListening() {
        while (true) {
            delay(500)
            try {
                val state = playback()
                val advancing = state != null && state.playing && !state.loading && state.volume > 0f
                if (!advancing && !meter.hasPending) continue
                writer.withLock {
                    val row = meter.sample(state, System.nanoTime() / 1_000_000, System.currentTimeMillis())
                    if (row != null) {
                        publish(journal.checkpoint(catalog, row))
                        if (mutable.value.error == "无法保存听歌记录") mutable.update { it.copy(error = null) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report("library.listening.failed", failure)
                mutable.update { it.copy(error = "无法保存听歌记录") }
            }
        }
    }

    override suspend fun clearListening() = withContext(Dispatchers.IO) {
        writer.withLock {
            currentCoroutineContext().ensureActive()
            save(catalog.copy(events = emptyList()))
            meter = ListeningMeter()
        }
    }

    // Recents, local listening statistics and other devices' reports have separate lifetimes.
    override suspend fun clearHistory() = edit { copy(history = emptyList()) }

    private fun checked(name: String) = name.trim().also { require(it.length in 1..200) { "歌单名称无效" } }

    override suspend fun createPlaylist(name: String): String {
        val id = uuid()
        edit { copy(playlists = playlists + Playlist(id, checked(name), emptyList())) }
        return id
    }

    private suspend fun playlist(id: String, transform: (Playlist) -> Playlist?) = edit {
        require(playlists.any { it.id == id }) { "歌单已删除" }
        copy(playlists = playlists.mapNotNull { if (it.id == id) transform(it) else it })
    }
    override suspend fun renamePlaylist(id: String, name: String) = playlist(id) { it.copy(name = checked(name)) }
    override suspend fun deletePlaylist(id: String) = playlist(id) { null }
    override suspend fun add(id: String, songs: List<Song>) = playlist(id) { list ->
        list.copy(songs = (list.songs + songs).distinctBy { it.key })
    }
    override suspend fun remove(id: String, song: Song) = remove(id, listOf(song))

    override suspend fun remove(id: String, songs: List<Song>) = playlist(id) { list ->
        val keys = songs.mapTo(hashSetOf()) { it.key }
        list.copy(songs = list.songs.filterNot { it.key in keys })
    }

    override suspend fun setHidden(keys: Set<String>, value: Boolean) = scans.withLock {
        change { data ->
            require(keys.isNotEmpty() && data.entriesByKey.keys.containsAll(keys)) { "本地歌曲已变化，请刷新后重试" }
            data.copy(entries = data.entries.map { if (it.song.key in keys) it.copy(hidden = value) else it })
        }
    }

    override suspend fun updateLocal(song: Song, title: String?, artist: String?,
        album: String?, art: Path?, reset: Boolean) = scans.withLock {
        withContext(Dispatchers.IO) {
            val entry = requireNotNull(catalog.entriesByKey[song.key]) { "本地歌曲不存在或已变更" }
            val old = entry.song
            val file = old.localFile() ?: error("本地歌曲不存在或已变更")
            val next = if (reset) {
                val media = probe.inspect(file, true)
                Entry(media.song.copy(id = old.id), media.digest, Files.size(file),
                    Files.getLastModifiedTime(file).toMillis(), false, entry.hidden)
            } else {
                val updated = old.copy(title = title?.let(::checked) ?: old.title,
                    artist = artist?.trim()?.take(500) ?: old.artist, album = album?.trim()?.take(500) ?: old.album,
                    cover = art?.let { customArt(it, covers) } ?: old.cover)
                entry.copy(song = updated, edited = entry.edited || title != null || artist != null || album != null,
                    custom = entry.custom || art != null)
            }
            change { data -> data.rebind(data.entries.map { if (it.song.key == old.key) next else it }) }
            if (entry.custom && old.cover != next.song.cover && old.cover != null) {
                val previous = Path.of(old.cover)
                if (previous.parent == covers && previous.fileName.toString().startsWith("user-"))
                    runCatching { Files.deleteIfExists(previous) }
            }
            Unit
        }
    }

    private fun report(action: String, failure: Throwable? = null) {
        runCatching { diagnostic?.invoke(action, failure) }
    }

    private suspend inline fun <T> observed(action: String, outcome: (T) -> String, block: () -> T): T {
        report("$action.start")
        return try {
            block().also { report("$action.${outcome(it)}") }
        } catch (failure: Exception) {
            if (failure is CancellationException || !currentCoroutineContext().isActive) report("$action.cancelled")
            else report("$action.failed", failure)
            throw failure
        }
    }

    override suspend fun scan(paths: List<String>): List<Song> = scanOnce(paths, showWarning = true).songs

    override suspend fun scanReport(paths: List<String>): ScanReport = scanOnce(paths, showWarning = false)

    // Retrying an inaccessible subdirectory must not turn it into a separate watched root.
    override suspend fun retryScan(paths: List<String>): ScanReport =
        scanOnce(paths, showWarning = false, addFolders = false)

    private suspend fun scanOnce(paths: List<String>, showWarning: Boolean, addFolders: Boolean = true): ScanReport =
        observed("library.scan", { if (it.failures.isNotEmpty() || it.missing > 0) "partial" else "completed" }) {
            withContext(Dispatchers.IO) {
                scans.withLock {
                    try {
                        // Busy and preview state are transient. Only commit a finished scan.
                        writer.withLock {
                            publish(catalog.copy(view = catalog.view.copy(scanning = true, error = null, scanWarning = null)))
                        }
                        val scan = catalog.scanLocal(paths, probe, ::report) { rows ->
                            val visible = rows.asSequence().filterNot { it.missing || it.hidden }.map { it.song }.toList()
                            writer.withLock { mutable.update { it.copy(local = visible) } }
                        }
                        val summary = scan.report
                        val warning = if (showWarning && (summary.failures.isNotEmpty() || summary.missing > 0))
                            "无法读取 ${summary.failures.size} 项，库中有 ${summary.missing} 首文件缺失或暂时无法读取" else null
                        change { data ->
                            val updated = data.rebind(scan.entries).resolvePending()
                            val folders = if (addFolders) scan.folders else updated.view.folders
                            updated.copy(view = updated.view.copy(folders = folders, scanning = false, scanWarning = warning))
                        }
                        summary
                    } finally {
                        if (catalog.view.scanning) withContext(NonCancellable) {
                            writer.withLock { publish(catalog.copy(view = catalog.view.copy(scanning = false))) }
                        }
                    }
                }
            }
        }

    override suspend fun removeFolder(path: String) = scans.withLock {
        change { data ->
            val roots = data.view.folders - path
            val entries = data.entries.filter { entry ->
                val file = entry.song.localFile() ?: return@filter true
                !file.startsWith(path) || roots.any { file.startsWith(it) }
            }
            data.copy(entries = entries, view = data.view.copy(folders = roots))
        }
    }

    override suspend fun clearCache() = clearGeneratedCovers(includePlayback = true)

    internal suspend fun clearGeneratedCovers(includePlayback: Boolean = false) = scans.withLock {
        withContext(Dispatchers.IO) {
            if (includePlayback) clearMediaCache()
            GeneratedAsset.Cover.clear(covers)
        }
    }

    internal fun downloadedAudio(song: Song): List<DownloadedAudio> {
        if (song.sourceId == "local" || song.path != null) return emptyList()
        return catalog.downloadCandidates(song).mapNotNull { task ->
            val job = task.job
            if (job.status != COMPLETE || !job.song.sameIdentity(song) || job.song.installation != song.installation ||
                task.selection.provider.let { it.isNotBlank() && it != song.sourceId }) return@mapNotNull null
            val path = job.file?.storedPathOrNull() ?: return@mapNotNull null
            if (!task.exportable) {
                val folder = runCatching { task.offlineDirectory(root,storage) }.getOrNull() ?: return@mapNotNull null
                if (path != folder.resolve("${job.id}.media")) return@mapNotNull null
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return@mapNotNull null
            DownloadedAudio(job.id,path.toString(),job.quality.ifBlank { task.selection.quality })
        }.sortedByDescending { qualityRank(it.quality) }
    }

    override fun offline(song: Song): String? {
        if (song.sourceId != "local") return downloadedAudio(song).firstOrNull()?.path
        val location = catalog.localPath(song) ?: return null
        val path = location.storedPathOrNull() ?: return null
        return location.takeIf { Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) }
    }

    override suspend fun linkLocal(pending: Song, file: String) {
        require(pending.sourceId == "local" && pending.path == null)
        val target = withContext(Dispatchers.IO) {
            Path.of(file).toAbsolutePath().normalize().also {
                require(Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS)) { "请选择本地音频文件" }
            }
        }
        val song = scanReport(listOf(target.toString())).songs.singleOrNull()
            ?: error("无法匹配，请选择可读取且未隐藏的本地音频")
        change { data -> data.linkLocal(pending, song) }
    }

    private val beforeRestore: Path get() = root.resolve("before-restore.json")

    override suspend fun backup(file: String) = withContext(Dispatchers.IO) {
        catalog.writeBackup(Path.of(file))
    }

    private fun readBackup(source: BackupSource) = when (source) {
        is BackupSource.File -> Path.of(source.path).readJson()
        BackupSource.Previous -> try {
            beforeRestore.readJson()
        } catch (_: NoSuchFileException) {
            error("还没有恢复前的副本")
        }
    }

    override suspend fun previewRestore(source: BackupSource): RestorePreview = withContext(Dispatchers.IO) {
        catalog.planRestore(readBackup(source)).preview
    }

    override suspend fun restore(source: BackupSource, expected: RestorePreview?) {
        val (backupJson, baseline, preplanned) = withContext(Dispatchers.IO) {
            val raw = readBackup(source)
            val snap = catalog
            Triple(raw, snap, snap.planRestore(raw))
        }
        change { data ->
            val plan = if (data === baseline) preplanned else data.planRestore(backupJson)
            if (expected == null) require(plan.preview.unresolved == 0) { "备份有未匹配的本地歌曲，请先预览" }
            else require(plan.preview == expected) { "备份或音乐库已变更，请重新预览" }
            data.writeBackup(beforeRestore)
            plan.next
        }
    }

    override suspend fun downloadDir(path: String) = edit {
        val target = Path.of(path).toAbsolutePath().normalize()
        storage?.checkDestination(target)
        Files.createDirectories(target)
        storage?.checkDestination(target.toRealPath())
        checkWritableFolder(target)
        copy(downloadDir = target.toString())
    }

    internal suspend fun resumeUnmetered() = downloads.resumeUnmetered()

    override suspend fun download(song: Song, selection: Selection, waitForUnmetered: Boolean) =
        downloads.enqueue(song, selection, waitForUnmetered)

    override suspend fun enqueueDownloads(requests: List<Pair<Song, Selection>>, waitForUnmetered: Boolean) =
        downloads.enqueue(requests, waitForUnmetered)

    override suspend fun pauseDownloads(ids: Set<String>) = downloads.pause(ids)

    override suspend fun cancelDownloads(ids: Set<String>) = downloads.cancelPending(ids)

    override suspend fun retryDownloads(ids: Set<String>, waitForUnmetered: Boolean?) =
        downloads.retry(ids, waitForUnmetered)

    override suspend fun pauseDownload(id: String) = downloads.pause(id)

    override suspend fun retryDownload(id: String, waitForUnmetered: Boolean?) = downloads.retry(id, waitForUnmetered)

    override suspend fun cancelDownload(id: String) = downloads.cancel(id)

    override suspend fun deleteDownload(id: String, deleteFile: Boolean) = downloads.delete(id, deleteFile)

    /** Account files are only accessed by these explicit commands, never by a regular sync. */
    override fun accountDestination(): String {
        val dir = catalog.view.syncDir
        return if (dir == ":icloud:") sha256("cloud/" + cloudScope()) else sha256("folder/$dir")
    }

    private suspend fun <T> accountOperation(
        destination: String, expected: AccountReview?, action: suspend (AccountExchange) -> T,
    ): T = withContext(Dispatchers.IO) {
        syncLock.withLock {
            val dir = catalog.view.syncDir
            require(dir.isNotBlank() && destination == accountDestination()) { "同步目录已变更，请重新读取" }
            val context = currentCoroutineContext()
            val exchange = try {
                val files = SyncRepository(storage(dir), clock) {
                    scope.isActive && context.isActive && destination == accountDestination()
                }
                val label = if (dir == ":icloud:") "iCloud Drive · ${files.folderName} · ${destination.take(8)}" else dir
                AccountExchange(files, destination, label)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                report("sync.accounts.read.failed", failure)
                error("账户列表无法安全读取，请检查同步目录、连接与记录版本")
            }
            require(expected == null || expected.fingerprint == exchange.review.fingerprint) {
                "共享账户已变更，请重新读取并确认"
            }
            try {
                action(exchange)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                report("sync.accounts.exchange.failed", failure)
                // Never surface plugin errors, provider URLs, malformed JSON or field values here.
                error("账户操作未完成，请检查凭据是否有效、登录插件是否启用及目录权限")
            }
        }
    }

    override suspend fun reviewAccounts(destination: String) =
        accountOperation(destination, null) { it.review }

    override suspend fun publishAccount(review: AccountReview, account: Account) =
        accountOperation(review.destination, review) {
            require(account in accounts())
            val fields = exportAccount(account)
            require(account in accounts())
            it.publish(account, fields)
        }

    override suspend fun receiveAccount(review: AccountReview, account: Account) =
        accountOperation(review.destination, review) {
            require(accounts().none { local -> local.syncID == account.syncID })
            it.receive(account, importAccount)
        }

    override suspend fun withdrawAccount(review: AccountReview, account: Account) =
        accountOperation(review.destination, review) { it.withdraw(account) }

    override suspend fun reviewPlugin(candidate: PackageCandidate) = withContext(Dispatchers.IO) {
        val content = syncLock.withLock {
            require(candidate in incoming.value && "packages" !in catalog.disabled)
            val dir = catalog.view.syncDir
            require(dir.isNotEmpty())
            val context = currentCoroutineContext()
            val files = SyncRepository(storage(dir), clock) { scope.isActive && context.isActive }
            val current = files.packageCandidates()[candidate.id]
            require(current != null && current.stamp == candidate.stamp && current.value.similar(candidate.value)) {
                "插件记录已变更，请重新同步"
            }
            files.readPackage(candidate.digest)
        }
        receivePackage(candidate.id, candidate.value, content)
        if (syncPackages()[candidate.id]?.getJSONObject("package")?.getString("digest") == candidate.digest)
            incoming.update { it - candidate }
    }

    override suspend fun syncDomain(key: String, enabled: Boolean) = syncLock.withLock {
        change { data ->
            data.copy(disabled = if (enabled) data.disabled - key else data.disabled + key,
                view = if (key == "playback" && !enabled) data.view.copy(devices = emptyList()) else data.view)
        }
        if (key == "packages" && !enabled) incoming.value = emptyList()
        if (key == "profiles" && !enabled) profiles.value = emptyList()
        if (key == "playback" && !enabled) offers.value = emptyMap()
    }

    private fun storage(folder: String): SyncStorage = if (folder == ":icloud:")
        requireNotNull(cloudStorage) { "尚未连接 iCloud" }.invoke() else FolderStorage(Path.of(folder))

    override suspend fun sync(directory: String) {
        observed("sync", { it }) { syncOnce(directory) }
    }

    override suspend fun connectDrive(storage: () -> SyncStorage, active: () -> Boolean, commit: () -> Unit) {
        observed("sync.drive", { it }) { syncOnce(":icloud:", storage, active, commit) }
    }

    private suspend fun syncOnce(directory: String, candidate: (() -> SyncStorage)? = null,
        active: () -> Boolean = { true }, commit: () -> Unit = {}): String = withContext(Dispatchers.IO) {
        syncLock.withLock {
            if (directory.isBlank()) {
                incoming.value = emptyList()
                profiles.value = emptyList()
                edit { copy(syncDir = "", devices = emptyList()) }
                offers.value = emptyMap()
                return@withLock "disconnected"
            }
            val folder = if (directory == ":icloud:") directory else Path.of(directory).toRealPath().toString()
            val context = currentCoroutineContext()
            val bindings = bindings()
            val users = users(bindings)
            val user = users.firstOrNull()
            val cloud = if (folder == ":icloud:") cloudScope() else null
            require(active())
            val transport = candidate?.invoke() ?: storage(folder)
            val files = SyncRepository(transport, clock, true) {
                active() && scope.isActive && context.isActive && bindings() == bindings && (cloud == null || cloudScope() == cloud)
            }
            try {
                val playbackOn = "playback" !in catalog.disabled
                val advertised = if (!playbackOn) emptyMap() else files.records(SyncDomain.Playback).mapNotNull { record ->
                    val id = record.getJSONObject("revision").getString("deviceID")
                    if (id.equals(files.deviceID, true)) return@mapNotNull null
                    val matching = users.firstOrNull { HandoffCodec.offer(record, it) != null } ?: return@mapNotNull null
                    val payload = record.getJSONObject("payload")
                    val title = payload.getJSONObject("currentTrack").optString("name").take(90)
                    val seconds = payload.getDouble("progress").toLong()
                    val label = record.optString("deviceName").take(50) + "  ·  " + title +
                        "   ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
                    id to Offer(syncDigest(record), matching, label.filterNot(Char::isISOControl))
                }.toMap()
                var warning: String? = null
                val current = playback()
                var published = false
                if (playbackOn && user != null && current?.song != null) {
                    if (current.queue.all { item ->
                        val song = item.song
                        (song.accountId.isEmpty() || bindings[song.sourceId] == song.accountId) &&
                            runCatching { HandoffCodec.trackRecord(song) }.isSuccess
                    }) {
                        HandoffCodec.publish(files, user, current)
                        published = true
                    } else warning = "队列包含本地、非公开或其他账户的歌曲，已跳过接续"
                }
                if (playbackOn && !published && files.ownRecord(SyncDomain.Playback)?.isNull("payload") == false)
                    files.publish(SyncDomain.Playback, null)
                val hints = if ("profiles" in catalog.disabled) emptyList() else files.accountHints(accounts())
                val folderId = sha256(if (cloud != null) "$folder/$cloud/${transport.root.key}" else folder)
                val captured = catalog
                val prior = captured.ledger.optJSONObject(folderId) ?: org.json.JSONObject()
                val merge = SyncMerge(files, captured.copy(ledger = prior))
                val initial = preferences()
                var settings: Map<String, Any> = emptyMap()
                val next = merge.collect(initial) { settings = it }
                if (syncSubscriptions()) {
                    val indexes = prior.optJSONObject("indexes") ?: org.json.JSONObject()
                    val urls = subscriptions()
                    next.ledger.put("indexes", files.syncIndexes(indexes, urls) { add, remove ->
                        require(syncSubscriptions() && subscriptions() == urls) { "订阅已变更，请重新同步" }
                        applySubscriptions(add, remove)
                    })
                }
                val packages = if ("packages" in captured.disabled) emptyList()
                    else files.sharePackages(syncPackages(), packageEnvelope)
                if (files.failures > 0) warning = "有 ${files.failures} 条远端记录不可用"
                clock.flush()
                // Keep potentially slow Drive reads and writes off the catalog writer. Do not
                // overwrite a concurrent local edit, or roll back a download that just finished.
                writer.withLock {
                    files.checkActive()
                    val latest = catalog
                    require(latest.view.favorites == captured.view.favorites && latest.view.playlists == captured.view.playlists &&
                        latest.clearedAt == captured.clearedAt && preferences() == initial) { "本机资料已变更，请重新同步" }
                    if (settings.isNotEmpty()) applyPreferences(settings)
                    val ledgers = org.json.JSONObject()
                    for (key in latest.ledger.keySet()) ledgers.put(key, latest.ledger.get(key))
                    ledgers.put(folderId, next.ledger)
                    save(latest.copy(ledger = ledgers, remote = next.remote,
                        view = latest.view.copy(playlists = next.view.playlists, favorites = next.view.favorites,
                            devices = advertised.keys.toList(), syncDir = folder, error = warning)))
                    offers.value = advertised
                    incoming.value = packages
                    profiles.value = hints
                }
                merge.publish()
                files.checkActive()
                commit()
                if (warning == null) "completed" else "partial"
            } finally { clock.flush() }
        }
    }

    // Swift has no local playlist domain. Publish a one-time playback snapshot
    // without changing the active player or copying a private library record.
    override suspend fun sharePlaylist(playlist: Playlist, destination: String) = withContext(Dispatchers.IO) {
        syncLock.withLock {
            val dir = catalog.view.syncDir
            require(dir.isNotBlank() && destination == accountDestination()) { "同步目录已变更，请重新确认" }
            require("playback" !in catalog.disabled) { "请先开启播放接力" }
            require(playlist in catalog.view.playlists) { "歌单已变更，请重新选择" }
            val active = bindings()
            val user = requireNotNull(users(active).firstOrNull { it.binding == null }) {
                "请在两端登录同一网易云账号以使用 iPhone 接力"
            }
            require(playlist.songs.size in 1..5000) { "接力歌单需要包含 1 至 5000 首歌曲" }
            require(playlist.songs.all { it.accountId.isEmpty() || active[it.sourceId] == it.accountId }) {
                "歌单含其他账号的歌曲，无法接力"
            }
            val items = playlist.songs.map { QueueItem(it) }
            val context = currentCoroutineContext()
            val files = SyncRepository(storage(dir), clock) {
                scope.isActive && context.isActive && destination == accountDestination() && bindings() == active
            }
            try {
                HandoffCodec.publish(files, user, Playback(items, items.first().id))
            } finally { clock.flush() }
        }
    }

    override suspend fun receive(deviceID: String): Playback = withContext(Dispatchers.IO) {
        syncLock.withLock {
            val advertised = requireNotNull(offers.value[deviceID]) { "请重新同步设备列表" }
            val user = advertised.identity
            val bindings = bindings()
            require(user in users(bindings)) { "请先登录同一账号" }
            val dir = catalog.view.syncDir
            require(dir.isNotBlank() && deviceID in catalog.view.devices)
            val context = currentCoroutineContext()
            val files = SyncRepository(storage(dir), clock) {
                scope.isActive && context.isActive && bindings() == bindings
            }
            val pointer = requireNotNull(files.pointer(deviceID)) { "设备已离线" }
            require(syncDigest(pointer) == advertised.digest) { "播放进度已变更，请重新同步" }
            HandoffCodec.receive(files, deviceID, user).also {
                files.checkActive()
                clock.flush()
            }
        }
    }

    override fun close() {
        scope.cancel()
        // A clean exit folds listening and download progress back into catalog.json
        // so a later copy of that file still contains the latest local state.
        runCatching {
            runBlocking {
                writer.withLock {
                    if (transferDirty) flushTransfers()
                    if (journal.pending || Files.exists(transfers) || transferState.value.isNotEmpty()) save(catalog)
                }
            }
        }.onFailure { report("library.close.failed", it) }
    }
}

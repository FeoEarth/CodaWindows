// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import coda.Diagnostics
import coda.elapsedSince
import coda.core.*
import coda.library.publicRecording
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest
import java.util.prefs.Preferences

// A clean miss is a successful null. A failed supplement must neither erase a
// usable primary nor turn a failed lookup into a permanent "no lyrics" result.
internal suspend fun <T> lyricLookup(
    log: Diagnostics?, stage: String, timeoutMs: Long, lookup: suspend () -> T,
): Result<T> = try {
    Result.success(withTimeout(timeoutMs) { lookup() })
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    if (e is CancellationException && e !is TimeoutCancellationException) throw e
    log?.event("lyrics.$stage." + if (e is TimeoutCancellationException) "timeout" else "failed", e)
    Result.failure(e)
}

// A new instance is issued for every acquisition, including A → B → A and reload.
internal class LyricTarget(val item: QueueItem, val selection: Selection, val generation: Long,
                           val provider: String, val pinned: Boolean) {
    fun matches(p: Playback) = item == p.current && selection == p.selection
    fun accepts(active: LyricTarget?, revision: Long, p: Playback) =
        this === active && generation == revision && matches(p)
}

internal class LyricResults(val target: LyricTarget, val source: String, val owner: LyricIdentity?,
                            val hits: List<LyricHit>)

/** Only candidate documents enter the cache. A fused result never becomes evidence for a later recording. */
internal class TranscriptStore(
    private val player: Player, private val gate: LyricProviders, private val catalog: Catalog,
    private val prefs: Preferences, private val library: Library, directory: File,
    storage: coda.library.StoragePaths? = null,
) : LyricControls {
    private val disk = Documents(directory,storage)
    private val amll by lazy { AmllLyrics(AmllStorage.forCache(directory,storage?.managed(coda.library.StorageArea.Lyrics))) }
    private val mutable = MutableStateFlow(Transcript())
    override val state = mutable.asStateFlow()
    private val revision = MutableStateFlow(0L)
    private val memory = FastLruCache<String, LyricSelection>(32, 3L * 1024 * 1024, LyricSelection::cacheWeight)
    private fun pref(key: String) = "offset-" + java.util.HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray())).take(32)
    private fun documentId(song: Song, selection: Selection) =
        pref(listOf(song.key,song.title,song.artist,song.album,song.durationMs,selection.provider).joinToString("\u0000"))

    // PlayerService.lyricsTimingSteps belongs to the recording, independently
    // of an audio quality or provider switch. Keep old per-document preferences
    // readable until the user changes (or explicitly resets) that recording.
    private fun timingId(song: Song) = pref("timing\u0000" + song.key)
    private fun offsetFor(song: Song, selection: Selection, diskId: String): Long {
        val value = prefs.get(timingId(song), null)?.toLongOrNull()
            ?: prefs.get(diskId, null)?.toLongOrNull()
            ?: if (selection.provider.isEmpty()) 0L else prefs.getLong(documentId(song, Selection()), 0L)
        return value.coerceIn(-60_000, 60_000)
    }
    private val targetState = MutableStateFlow<LyricTarget?>(null)
    override val target = targetState.asStateFlow()
    private val edits = kotlinx.coroutines.sync.Mutex()

    private fun validate(expected: LyricTarget) {
        check(expected.accepts(target.value,revision.value,player.state.value)) {
            "曲目或歌词来源已变化，请重新搜索"
        }
    }

    override fun mayMatch(source: String) = gate.mayMatchLyrics(source)

    private fun owner(source: String) = if (source == "AMLL") {
        check(prefs.getBoolean("lyrics.amll",false)) { "已关闭 AMLL" }
        null
    } else gate.snapshot(source)

    override suspend fun search(expected: LyricTarget, source: String, query: String): LyricResults {
        validate(expected)
        val identity = owner(source)
        val hits = if (source == "AMLL") amll.search(query) else {
            val provider = gate.source(source)
            catalog.search(source,query).songs.filter {
                it.sourceId == source && it.accountId == identity?.third
            }.map { LyricHit(LyricSource(provider.name),it.recording(),it) }
        }
        currentCoroutineContext().ensureActive()
        validate(expected)
        check(identity == owner(source)) { "来源或账户已变化" }
        return LyricResults(expected,source,identity,hits)
    }

    override suspend fun prefer(expected: LyricTarget, source: String) = withContext(Dispatchers.IO) {
        edits.withLock {
            validate(expected)
            val id = documentId(expected.item.song,expected.selection)
            if (source.isEmpty()) prefs.remove("provider-$id") else prefs.put("provider-$id",source)
            disk.delete(id,true)
            disk.delete(id,false)
            refresh()
        }
    }

    override suspend fun choose(results: LyricResults, hit: LyricHit) = withContext(Dispatchers.IO) {
        val expected = results.target
        fun verify() {
            validate(expected)
            check(owner(results.source) == results.owner) { "来源或账户已变化" }
        }
        verify()
        require(hit in results.hits)
        val song = expected.item.song
        val id = documentId(song,expected.selection)
        val value = if (hit.song == null) amll.manual(hit.track) else {
            remote(hit.song,song.recording(),gate.source(hit.song.sourceId),true)
        } ?: error("没有可用的歌词")
        edits.withLock {
            currentCoroutineContext().ensureActive()
            verify()
            disk.write(id,value,true)
            prefs.remove("provider-$id")
            disk.delete(id,false)
            refresh()
        }
    }
    suspend fun saveOffline(song: Song) {
        if (song.sourceId == "local" || library.offline(song) == null) return
        val id = documentId(song, Selection())
        if (disk.existsValid(id, true, true) || disk.existsValid(id, false, true)) return
        val provider = gate.lyricSources.first().find { it.id == song.sourceId && "getLyrics" in it.members } ?: return
        val generation = gate.snapshot(provider.id)
        val value = remote(song,song.recording(),provider,true) ?: return
        currentCoroutineContext().ensureActive()
        if (generation == gate.snapshot(provider.id) && library.offline(song) != null) disk.write(id,value,false)
    }
    override fun reload() {
        val p = player.state.value
        p.song?.let { disk.delete(documentId(it,p.selection),false) }
        refresh()
    }
    override fun offset(expected: LyricTarget, ms: Long) {
        fun active() = expected.accepts(target.value,revision.value,player.state.value)
        if (!active()) return
        val song = expected.item.song
        val value = ms.coerceIn(-60_000,60_000)
        prefs.putLong(timingId(song),value)
        mutable.update { if (it.songKey == song.key && active()) it.copy(offsetMs = value) else it }
    }
    fun releaseCached() {
        memory.clear()
        disk.clearCache()
        lyricBoundaries.clear()
    }

    fun refresh() {
        releaseCached()
        revision.update { it + 1 }
    }
    suspend fun run() {
        val tracks = player.contentChanges.map { p -> Triple(p.current, p.selection, p.durationMs) }.distinctUntilChanged()
        combine(tracks,revision,gate.lyricSources) { track,generation,sources -> Triple(track,generation,sources) }
            .distinctUntilChanged().collectLatest { (track, generation, sources) ->
                val (slot,selection,actual) = track
                val song = slot?.song
                targetState.value = null
                if (song == null) { mutable.value = Transcript(); return@collectLatest }
                val started = System.nanoTime()
                val diskId = documentId(song,selection)
                val initial = Transcript(song.key,offsetMs = offsetFor(song,selection,diskId),loading = true)
                mutable.value = initial
                val recording = song.recording().let { if (actual > 0) it.copy(duration = actual) else it }
                fun publish(value: LyricSelection?, pending: Boolean, issue: String? = null) {
                    fun current() = player.state.value.let {
                        it.current == slot && it.selection == selection && it.durationMs == actual && revision.value == generation
                    }
                    if (!current()) return
                    if (!pending) gate.log?.record(when {
                        issue != null -> "lyrics.load.unavailable"
                        value == null -> "lyrics.load.empty"
                        else -> "lyrics.load.completed"
                    }, elapsedMs = elapsedSince(started))
                    val document = value?.document
                    val transcript = initial.copy(lines = document?.lines.orEmpty(),plain = document?.plain,
                        instrumental = document?.instrumental == true, loading = pending, error = issue,
                        offsetMs = offsetFor(song,selection,diskId),
                        source = value?.let { (listOf(it.source) + it.supplementalSources).joinToString(" + ") { s -> s.name } }.orEmpty())
                    // This is the lyric worker. Keep unusually large documents
                    // and provisional matches lazy until actually displayed.
                    if (!pending && transcript.lines.size in 1..1024) transcript.viewport
                    if (current()) mutable.value = transcript
                }
                try {
                    val pinned = disk.read(diskId,true,true)
                    val preferred = prefs.get("provider-$diskId","")
                    targetState.value = LyricTarget(slot,selection,generation,preferred,pinned != null)
                    if (pinned != null) { publish(pinned,false); return@collectLatest }
                    // Debounce rapid skips before making any paid/remote request.
                    delay(150)
                    if (preferred.isNotEmpty()) {
                        if (preferred != song.sourceId && song.sourceId != "local" && !song.publicRecording()) {
                            publish(null,false,"此曲目仅支持原始来源或手动搜索")
                            return@collectLatest
                        }
                        if (preferred != song.sourceId && preferred != "AMLL" && !mayMatch(preferred)) {
                            publish(null,false,"未授权自动匹配，请手动搜索歌词")
                            return@collectLatest
                        }
                        val lookup = lyricLookup(gate.log,"preferred",20_000) {
                            when (preferred) {
                                "local" -> local(song,recording)
                                "AMLL" -> if (prefs.getBoolean("lyrics.amll",false))
                                    amll.find(recording) { it.canFinishEarly } else emptyList()
                                else -> {
                                    val source = gate.source(preferred)
                                    val direct = preferred == song.sourceId
                                    val candidate = if (direct) song else match(source,recording)
                                    listOfNotNull(candidate?.let { remote(it,recording,source,direct) })
                                }
                            }
                        }
                        val result = lookup.getOrNull()
                        val winner = result?.takeIf { it.isNotEmpty() }?.let { LyricCandidates.select(it,recording.duration) }
                        publish(winner,false,when {
                            lookup.exceptionOrNull() is TimeoutCancellationException -> "获取歌词超时"
                            lookup.isFailure -> "无法获取歌词，请检查来源或切换自动优选"
                            winner == null -> "所选来源暂无匹配歌词"
                            else -> null
                        })
                        return@collectLatest
                    }
                    val offline = library.offline(song) != null
                    val cached = disk.read(diskId,false,offline)
                    if (cached != null && song.sourceId != "local") { publish(cached,false); return@collectLatest }
                    fun finish(value: LyricSelection?, issue: String? = null) {
                        if (revision.value != generation || player.state.value.current != slot) return
                        publish(value,false,issue)
                        if (value != null && song.sourceId != "local") runCatching { disk.write(diskId,value,false) }
                            .onFailure { gate.log?.event("lyrics.cache.write.failed", it) }
                    }
                    val candidates = mutableListOf<LyricSelection>()
                    var failed = false
                    val direct = sources.find { it.id == song.sourceId && "getLyrics" in it.members }
                    if (song.sourceId == "local") candidates.addAll(local(song,recording))
                    else if (direct != null) {
                        lyricLookup(gate.log,"primary",20_000) {
                            remote(song, recording, direct, true)
                        }.onSuccess { it?.let(candidates::add) }.onFailure { failed = true }
                    }
                    val primary = candidates.takeIf { it.isNotEmpty() }?.let { LyricCandidates.select(it,recording.duration) }
                    if (primary?.canFinishEarly == true) { finish(primary); return@collectLatest }
                    if (primary != null) publish(primary,true)
                    if ((song.sourceId == "local" || song.publicRecording()) && song.artist.isNotEmpty() && prefs.getBoolean("lyrics.match",true)) {
                        val other = sources.filter {
                            it.id != song.sourceId && "getLyrics" in it.members && "searchSongs" in it.members &&
                                mayMatch(it.id)
                        }.take(4)
                        val extra = supervisorScope {
                            other.map { source ->
                                async {
                                    lyricLookup(gate.log,"match",8000) {
                                        match(source,recording)?.let { remote(it,recording,source,false) }
                                    }
                                }
                            }.awaitAll()
                        }
                        if (extra.any { it.isFailure }) failed = true
                        candidates.addAll(extra.mapNotNull { it.getOrNull() })
                    }
                    if (prefs.getBoolean("lyrics.amll",false) && (song.sourceId == "local" || song.publicRecording())) {
                        lyricLookup(gate.log,"amll",12_000) {
                            amll.find(recording) { it.canFinishEarly }
                        }.onSuccess { candidates.addAll(it) }.onFailure { failed = true }
                    }
                    val winner = candidates.takeIf { it.isNotEmpty() }?.let { LyricCandidates.select(it,recording.duration) }
                    currentCoroutineContext().ensureActive()
                    finish(winner,"歌词加载失败，请检查来源并重试".takeIf { winner == null && failed })
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    gate.log?.event("lyrics.load.failed", e)
                    publish(null,false,"无法获取歌词，请检查来源或切换自动优选")
                }
            }
    }
    private fun local(song: Song, recording: Track): List<LyricSelection> {
        val file = library.offline(song)?.let(::File) ?: return emptyList()
        val embedded = runCatching {
            val tags = file.inputStream().use { EmbeddedLyricTags.readPrefix(it) }
            val text = tags.text ?: if (file.extension.lowercase() in setOf("m4a","mp4","alac"))
                java.nio.file.Files.newByteChannel(file.toPath()).use { EmbeddedLyricTags.readMp4(it).text } else null
            val doc = TrackLyrics(text ?: return@runCatching null,"","","").providerDocument(recording.duration,recording,true)
            if (!doc.hasContent) null else LyricSelection(LyricSource("文件内嵌"),recording,doc,
                LyricMatch(104.0,LyricConfidence.Direct),LyricQuality.evaluate(doc,recording.duration))
        }.onFailure { gate.log?.event("lyrics.embedded.failed",it) }.getOrNull()
        return listOfNotNull(embedded) + listOf("ttml","yrc","lrc","qrc","krc","lrcx","txt").mapNotNull { suffix ->
            val sidecar = file.resolveSibling("${file.nameWithoutExtension}.$suffix")
            if (!sidecar.isFile || sidecar.length() !in 1..2_097_152) return@mapNotNull null
            runCatching {
                val bytes = sidecar.inputStream().use { readLyricBytes(it) }
                val doc = LocalLyrics.decodeFile(bytes,sidecar.name,recording.duration)
                if (!doc.hasContent) null else LyricSelection(LyricSource("本地 $suffix"),recording,doc,
                    LyricMatch(104.0,LyricConfidence.Direct),LyricQuality.evaluate(doc,recording.duration))
            }.onFailure { gate.log?.event("lyrics.sidecar.failed",it) }.getOrNull()
        }
    }

    private suspend fun match(source: Source, recording: Track): Song? {
        val identity = gate.snapshot(source.id)
        val hits = catalog.search(source.id,LyricMatching.keywords(recording).first()).songs
        check(identity == gate.snapshot(source.id))
        return hits.filter { it.sourceId == source.id && it.accountId == identity.third }.mapNotNull { hit ->
            LyricMatching.automatic(recording,hit.recording())?.let { it.score to hit }
        }.maxByOrNull { it.first }?.second
    }

    private suspend fun remote(song: Song, recording: Track, source: Source, direct: Boolean): LyricSelection? {
        require(song.sourceId == source.id) { "来源不匹配" }
        val identity = gate.snapshot(source.id)
        val token = "${revision.value}:$identity:${recording.id}:${recording.duration}:${song.key}:$direct"
        memory[token]?.let { return it }
        val lyrics = gate.fetchLyrics(song, identity)
        currentCoroutineContext().ensureActive()
        check(identity == gate.snapshot(source.id))
        val document = lyrics?.providerDocument(recording.duration,recording,true) ?: return null
        if (!document.hasContent) return null
        val hit = song.recording()
        val evidence = if (direct) LyricMatch(104.0,LyricConfidence.Direct)
            else LyricMatching.automatic(recording,hit,instrumental = document.instrumental) ?: return null
        return LyricSelection(LyricSource(source.name),hit,document,evidence,LyricQuality.evaluate(document,recording.duration))
            .also { memory[token] = it }
    }
}

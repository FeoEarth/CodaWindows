// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.core.AudioDurationMismatch
import coda.core.CollectionState
import coda.core.RecordingUnavailable
import coda.core.Selection
import coda.core.Song
import coda.core.Tier
import coda.diagnosticReason
import coda.library.privateMetadata
import coda.library.publicRecording
import coda.lyrics.FastLruCache
import coda.lyrics.LyricConfidence
import coda.lyrics.LyricMatch
import coda.lyrics.LyricMatching
import coda.lyrics.Track
import coda.lyrics.recording
import coda.plugins.LxAudio
import coda.plugins.PluginFailure
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import java.lang.ref.WeakReference
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// Coda 1e8deb6 CustomAudioSource / CustomSourceSongSearch. The active
// registrations and the script's declared tiers determine the intersection.
private class LxCatalog(val id: String, val saved: Song? = null)

private fun Gateway.lxCatalogs(song: Song): List<LxCatalog> {
    val current = state.value
    if (current.plugins.none { it.lx && it.enabled } || !song.publicRecording()) return emptyList()
    val records = host.list()
    val online = current.sources.mapNotNull { source ->
        val id = source.id
        if (id == song.sourceId || source.problem != null || "searchSongs" !in source.members) return@mapNotNull null
        val owner = records.firstOrNull { it.owns(id) && it.installation == source.installation } ?: return@mapNotNull null
        val denied = owner.grants.deniedFeatures
        if ("search" in denied || "automatic" in denied ||
            current.accounts.any { it.sourceId == id && it.id == owner.active(id) && it.expired }) return@mapNotNull null
        LxCatalog(id)
    }
    // Never use a saved entry to bypass an active catalog's permission,
    // account, ambiguity or availability checks.
    val saved = savedLxMatches?.find(song).orEmpty().mapNotNull { hit ->
        if (records.any { it.owns(hit.sourceId) }) null else LxCatalog(hit.sourceId,hit)
    }
    return online + saved
}

internal fun Gateway.lxTiers(song: Song, automatic: Boolean = false): List<Tier> =
    lx.availableTiers(song,automatic,lxCatalogs(song).map { it.id })

internal sealed interface MatchSource {
    val id: String
    fun checkCurrent(gate: Gateway)
}

private class SavedCatalog(override val id: String) : MatchSource {
    override fun checkCurrent(gate: Gateway) {
        check(gate.host.list().none { it.owns(id) }) { "匹配来源已变更" }
    }
}

internal data class MatchCatalog(override val id: String, val identity: Triple<String,Long,String>) : MatchSource {
    override fun checkCurrent(gate: Gateway) {
        check(gate.snapshot(id) == identity) { "匹配来源已变更" }
        if (identity.third.isNotEmpty() && gate.state.value.accounts.any {
            it.sourceId == id && it.id == identity.third && it.expired
        }) throw PluginFailure("auth-required","账号已过期",failedProvider = id)
    }
}

internal class MatchedAudio(val audio: LxAudio, val catalog: MatchSource?, val tier: String)

internal const val PLAYBACK_CANDIDATES = 10
private val recordingOrder = compareByDescending<LyricMatch> { it.confidence == LyricConfidence.Recording }
    .thenByDescending { it.score }

// Keep the same evidence order when the listener reviews versions. Retain
// rejected versions at the end of the list for manual selection only.
internal fun PlaybackMetadata.rankedVersions(hits: List<Song>): List<Pair<Song,LyricMatch?>> =
    hits.filter(Song::publicRecording).map { song ->
        val other = PlaybackMetadata(song.recording())
        // Translations tie regardless of duration delta. Any named match ranks first.
        val evidence = match(other) ?: if (translatedTitleCandidate(other)) translated else null
        song to evidence
    }.sortedWith(compareBy(nullsLast(recordingOrder)) { it.second })

private val translated = LyricMatch(0.0,LyricConfidence.Metadata)

/** A tie is conclusive. A broader search must not silently break it. */
private class RecordingResult(val top: List<Song>, val translation: Boolean) {
    val song = top.singleOrNull()
}

private fun PlaybackMetadata.rank(hits: List<Song>): RecordingResult? {
    val versions = rankedVersions(hits.take(PLAYBACK_CANDIDATES))
    val score = versions.firstOrNull()?.second ?: return null
    val top = versions.takeWhile { (_,other) -> other != null && recordingOrder.compare(other,score) == 0 }
    return RecordingResult(top.map { it.first }.distinctBy { it.id },score === translated)
}

internal fun playbackRecording(track: Track, hits: List<Song>): Song? =
    if (track.local || track.cloud) null else PlaybackMetadata(track).rank(hits)?.song

// A musicUrl script needs a real ID on its own platform. Saved public songs
// can supply one without starting a disabled plugin. Share one lookup across
// the queued scripts, without retaining a previous library snapshot.
internal class SavedLxMatches(private val library: StateFlow<CollectionState>) {
    private class Lookup(val song: Song, state: CollectionState, val matches: List<Song>) {
        val snapshot = WeakReference(state)
    }
    @Volatile private var last: Lookup? = null

    fun find(song: Song): List<Song> {
        if (!song.publicRecording() || song.durationMs <= 0 || song.artist.isBlank()) return emptyList()
        val state = library.value
        last?.let { if (it.snapshot.get() === state && it.song == song) return it.matches }
        val title = song.title.trim()
        val candidates = mutableMapOf<String,MutableMap<String,Song>>()
        fun consider(hit: Song) {
            if (hit.sourceId == song.sourceId || hit.sourceId == "local" || hit.durationMs <= 0 ||
                !title.equals(hit.title.trim(),ignoreCase = true) || !hit.publicRecording() || !hit.hasLxId()) return
            val versions = candidates.getOrPut(hit.sourceId) { linkedMapOf() }
            if (versions.size <= PLAYBACK_CANDIDATES) versions.putIfAbsent(hit.id,hit)
        }
        state.favorites.forEach(::consider)
        state.playlists.forEach { it.songs.forEach(::consider) }
        val matches = if (candidates.isEmpty()) emptyList() else {
            val metadata = PlaybackMetadata(song.recording())
            candidates.values.mapNotNull { hits ->
                // Never break a tie by truncating a long local list.
                if (hits.size > PLAYBACK_CANDIDATES) null else metadata.rank(hits.values.toList())?.song
            }
        }
        last = Lookup(song,state,matches)
        return matches
    }
}

internal class PlaybackMatching(private val gate: Gateway, private val sourceOrder: () -> List<String>) : AutoCloseable {
    private val catalog = MusicCatalog(gate)
    private data class Search(val target: MatchCatalog, val track: Track, val installation: String)
    private class Match(val result: RecordingResult?) {
        private val created = TimeSource.Monotonic.markNow()
        val valid get() = created.elapsedNow() < if (result?.song == null) 15.seconds else 10.minutes
    }
    private val searches = PlaybackResolutionScheduler<Search,RecordingResult?>()
    // AudioSourceMatchCache shares the winning recording across tier changes.
    // Keep tied winners briefly so the listener can select one without
    // another search. Never cache a transport failure or resolved URL.
    private val matches = FastLruCache<Search,Match>(32)

    // Some platforms search by ID and only fill credits or duration on
    // getSongs. Expand at most the current ten hits, in one request, using
    // the target's own payload and binding. A lookup error is never a miss.
    private suspend fun search(target: MatchCatalog, metadata: PlaybackMetadata, query: String): RecordingResult? {
        currentCoroutineContext().ensureActive()
        val hits = catalog.playbackCandidates(target,query)
        val ready = metadata.rank(hits)
        if (ready?.translation == false || "getSongs" !in gate.source(target.id).members) return ready
        val missing = hits.filter { song ->
            song.kind == "song" && (song.title.isBlank() || song.artist.isBlank() || song.durationMs <= 0 || song.album.isBlank()) &&
                !song.privateMetadata() && metadata.canComplete(song.recording())
        }.associateBy { it.id }
        if (missing.isEmpty()) return ready
        val owner = gate.owner(target.id)
        target.checkCurrent(gate)
        val account = target.identity.third
        val details = gate.call(target.id,"getSongs",JSONArray(missing.values.map(Song::wire)),account = account,expected = owner)
            .array().rows().filter { it.text("id") in missing }.groupBy { it.text("id") }
        val completed = missing.values.mapNotNull { item ->
            val row = details[item.id]?.singleOrNull() ?: return@mapNotNull null
            row.song(target.id,account,owner.installation).takeIf { it.completes(item) }
        }
        return metadata.rank(ready?.top.orEmpty() + completed)
    }

    private fun Song.completes(hit: Song): Boolean {
        if (id != hit.id || !publicRecording() || hit.title.isNotBlank() && hit.title != title ||
            hit.artist.isNotBlank() && hit.artist != artist || hit.album.isNotBlank() && hit.album != album ||
            hit.durationMs > 0 && hit.durationMs != durationMs) return false
        val before = LyricMatching.validIsrc(hit.recording().isrc) ?: return true
        val after = LyricMatching.validIsrc(recording().isrc) ?: return true
        return before == after
    }

    suspend fun requireMatch(song: Song, target: MatchCatalog): Song {
        val result = find(song,target)
        return result?.song ?: throw RecordingUnavailable(result?.top.orEmpty())
    }

    private suspend fun find(song: Song, target: MatchCatalog): RecordingResult? {
        val id = target.id
        require(song.publicRecording() && "searchSongs" in gate.source(id).members && gate.allowed(id,"search"))
        val track = song.recording().copy(opaqueData = null)
        val key = Search(target,track,song.installation)
        val result = searches.resolve(key,false) {
            target.checkCurrent(gate)
            val cached = matches[key]
            if (cached != null && cached.valid) return@resolve cached.result
            val metadata = PlaybackMetadata(track)
            val queries = metadata.queries()
            val hit = queries.firstNotNullOfOrNull { search(target,metadata,it) }
                ?: metadata.fallbackQuery(queries)?.let { search(target,metadata,it) }
            currentCoroutineContext().ensureActive()
            target.checkCurrent(gate)
            if (gate.log?.detailed == true) {
                val event = when {
                    queries.isEmpty() -> "resolution.match.incomplete"
                    hit == null -> "resolution.match.missing"
                    hit.song == null -> "resolution.match.ambiguous"
                    else -> "resolution.match.found"
                }
                gate.log.record(event,pluginId = gate.source(id).pluginId,debug = true)
            }
            matches[key] = Match(hit)
            hit
        }
        target.checkCurrent(gate)
        return result
    }

    suspend fun <T : Any> resolve(
        song: Song, selection: Selection, automatic: Boolean, binding: String, checkBinding: () -> Unit,
        allowLowerTier: Boolean = false,
        accept: suspend (MatchedAudio) -> T,
    ): T {
        var failure: Exception? = null
        fun remember(error: Exception) {
            if (error is PluginFailure && error.tierUnavailable() && failure.routedAccessBlock()) return
            if (failure?.diagnosticReason() != "timeout") failure = error
        }
        suspend fun request(track: Song, choice: Selection, target: MatchSource?): T? {
            // Resolve serially, using the same matched ID. A preview cannot
            // win the script's slot just because it returned a URL first.
            val lower = if (automatic && allowLowerTier) gate.lx.lowerTiers(track.sourceId,choice) else emptyList()
            for (tier in listOf(choice.quality) + lower) {
                currentCoroutineContext().ensureActive()
                checkBinding()
                target?.checkCurrent(gate)
                if (tier != choice.quality) gate.log?.record("lx.tier.fallback",debug = true)
                val audio = try {
                    runInterruptible { gate.lx.resolveAudio(track,choice.copy(quality = tier),automatic,binding) }
                } catch (e: PluginFailure) {
                    if (e.code != "no-stream" && e.code != "script") throw e
                    remember(e)
                    if (e.code == "script") break
                    continue
                }
                currentCoroutineContext().ensureActive()
                checkBinding()
                target?.checkCurrent(gate)
                try {
                    return accept(MatchedAudio(audio,target,tier))
                } catch (e: AudioDurationMismatch) {
                    if (!automatic) throw e
                    remember(e)
                    gate.log?.record("lx.duration.rejected",debug = true)
                }
            }
            return null
        }
        if (song.hasLxId() && gate.lx.selectionFor(song.sourceId,selection,automatic = false) != null) {
            request(song,selection,null)?.let { return it }
        }
        val order = sourceOrder()
        val catalogs = gate.lxCatalogs(song).mapNotNull { catalog ->
            gate.lx.selectionFor(catalog.id,selection,automatic && allowLowerTier)?.let { catalog to it }
        }.sortedWith(compareBy<Pair<LxCatalog,Selection>> { order.indexOf(it.first.id).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE }
            .thenBy { it.second.quality != selection.quality })
        for ((catalog,choice) in catalogs) {
            checkBinding()
            val id = catalog.id
            if (catalog.saved != null) {
                request(catalog.saved,choice,SavedCatalog(id))?.let { return it }
                continue
            }
            val target = MatchCatalog(id,gate.snapshot(id))
            if (!gate.allowed(id,"automatic")) continue
            // A failed catalog search (including a service or login refusal)
            // says nothing about the next independently authorized catalog.
            // Script dispatch and its permission checks stay outside this catch.
            val hit = try {
                find(song,target)?.song
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (!error.transientLookupFailure() && (error !is PluginFailure || error.code == "cancelled")) throw error
                target.checkCurrent(gate)
                remember(if (error is PluginFailure) error.atProvider(id) else error)
                continue
            } ?: continue
            if (!hit.hasLxId()) continue
            request(hit,choice,target)?.let { return it }
        }
        throw failure ?: PluginFailure("no-stream","没有唯一匹配的录音")
    }

    fun invalidate(source: String) {
        searches.invalidate { it.target.id == source || it.track.sourceId == source }
        matches.clear()
    }
    override fun close() { searches.close(); matches.clear() }
}

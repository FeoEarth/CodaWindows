// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.UUID

/** id is the raw plugin ID or stable local scan ID. Never persist signed play URLs. */
data class Song @JvmOverloads constructor(
    val sourceId: String, val id: String, val title: String,
    val artist: String = "", val album: String = "", val durationMs: Long = 0,
    val cover: String? = null, val path: String? = null,
    val raw: String? = null, val kind: String = "song",
    val accountId: String = "",
    val installation: String = "",
    // Local scans use "" for an absent tag. Null marks older, unprobed records.
    val albumArtist: String? = null,
) {
    // Equivalent to key equality for an in-memory lookup. Keep provenance
    // checks (installation, path and provider) at the call site.
    internal fun sameIdentity(other: Song) = this === other ||
        (id == other.id && sourceId == other.sourceId && kind == other.kind && accountId == other.accountId)

    @Transient @Volatile private var cachedKey: String? = null

    // Keep the length-prefixed identity stable without building four temporary
    // strings and a list for every track visited by search, deduplication or sync.
    val key: String
        get() = cachedKey ?: buildString(sourceId.length + kind.length + id.length + accountId.length + 16) {
            append(sourceId.length).append(':').append(sourceId)
            append(kind.length).append(':').append(kind)
            append(id.length).append(':').append(id)
            append(accountId.length).append(':').append(accountId)
        }.also { cachedKey = it }
}
// The only provider fields shared by the privacy check and public recording
// matching. Account, installation, artwork and opaque data stay on their owner.
internal data class RecordingArtist(val name: String, val id: Long = 0, val aliases: List<String> = emptyList())
internal class RecordingCredits(
    val isrc: String?, val aliases: List<String>, val artists: List<RecordingArtist>,
) {
    companion object { val Empty = RecordingCredits(null, emptyList(), emptyList()) }
}

data class QueueItem(val song: Song, val id: String = UUID.randomUUID().toString())
data class Selection(val quality: String = "", val provider: String = "",
    // Random, process-local identity. Never contains a URL, account or song payload.
    val pin: String = "",
)

// FFmpeg sees only the loopback connection. Carry a bounded reason across that
// boundary, never the upstream exception, signed URL or response body.
internal enum class StreamProblem(val code: String) {
    Dns("dns"), Connection("connection"), Tls("tls"), Timeout("timeout"),
    Incomplete("incomplete"), RateLimited("rate-limited"), Unavailable("service-unavailable"),
}
internal class StreamReadFailure(val problem: StreamProblem) : java.io.IOException()
internal interface StreamLease : AutoCloseable {
    val problem: StreamProblem?
}

/** url = file path or opaque loopback URL. HTTP authorization is handled by the resolver. */
data class Stream(
    val url: String, val quality: String = "", val format: String = "",
    val expiresAtMs: Long = Long.MAX_VALUE, val headers: Map<String, String> = emptyMap(),
    val exportable: Boolean = true, val durationMs: Long = 0,
    val preview: Boolean = false, val provider: String = "",
    val pin: String = "", val verifyStorage: (() -> Unit)? = null,
    // Only attached to automatic playback, never a cached or persisted lease.
    val onFirstPcm: (() -> Unit)? = null,
    // Protect the temporary audio against ordinary eviction while in use.
    // The resolver still owns permission checks and can revoke it at any time.
    val hold: (() -> AutoCloseable)? = null,
)
fun interface Resolver {
    suspend fun resolve(song: Song, selection: Selection, refresh: Boolean): Stream
    // Only a confirmed disconnect enables the offline queue. The flag is read
    // on the output thread, availability checks run on an interruptible worker.
    fun allowsAudio(song: Song, provider: String): Boolean = true
    fun isDisconnected(): Boolean = false
    fun availableOffline(song: Song, selection: Selection): Boolean = song.sourceId == "local"
    // Automatic playback failed at startup or after a renewal. Try another
    // eligible provider at the drained position, excluding previous failures.
    suspend fun recover(song: Song, failed: Stream, excluded: Set<String> = emptySet()): Stream =
        resolve(song,Selection(),true)
    // Multi-provider resolvers may already have exhausted their eligible sources.
    fun retryResolution(): Boolean = true
    suspend fun preload(song: Song, selection: Selection): Stream = resolve(song,selection,false)
    fun canPreload(song: Song, selection: Selection): Boolean = song.sourceId == "local"
}
enum class Repeat { OFF, ALL, ONE }
// A clock tick creates a new Playback, usually at the same queue slot. Keep
// only an integer per reader, never a playlist or Song. Moves, shuffle and
// repeated tracks are safe because the unique queue item ID is rechecked.
private val lastSlot = ThreadLocal.withInitial { intArrayOf(-1) }
internal fun List<QueueItem>.slotOf(id: String?): Int {
    if (id == null || isEmpty()) return -1
    val hint = lastSlot.get()
    val index = hint[0]
    if (getOrNull(index)?.id == id) return index
    return indexOfFirst { it.id == id }.also { hint[0] = it }
}

data class Playback(
    val queue: List<QueueItem> = emptyList(),
    val currentId: String? = null,
    val playing: Boolean = false, val loading: Boolean = false,
    val positionMs: Long = 0, val durationMs: Long = 0,
    val volume: Float = 0.8f, val repeat: Repeat = Repeat.OFF,
    val shuffle: Boolean = false, val autoMix: Boolean = false,
    val selection: Selection = Selection(), val format: String = "",
    val mixPercent: Int? = null, val mixTarget: String? = null, val mixStatus: String = "", val normalized: Boolean = false,
    val sleepUntilMs: Long? = null, val error: String? = null,
    val radioSource: String? = null, val sleepAtEnd: Boolean = false, val resolvedProvider: String = "", val resolvedQuality: String = "",
    val decodedDurationMs: Long = 0, val switching: Boolean = false, val resolvedPin: String = "", val preview: Boolean = false,
    val accessHelp: AccessHelp? = null,
) {
    val current get() = queue.getOrNull(queue.slotOf(currentId))
    val song get() = current?.song
}
// Position alone does not invalidate non-clock UI. Comparing a copy with
// position replaced would allocate another Playback for every audio tick.
// Keep Float equality consistent with the data class, including signed zero.
internal fun samePlaybackLayout(old: Playback, next: Playback) =
    old === next || old.currentId == next.currentId && old.playing == next.playing && old.loading == next.loading &&
        old.durationMs == next.durationMs && old.volume.toBits() == next.volume.toBits() &&
        old.repeat == next.repeat && old.shuffle == next.shuffle && old.autoMix == next.autoMix &&
        old.selection == next.selection && old.format == next.format && old.mixPercent == next.mixPercent &&
        old.mixTarget == next.mixTarget && old.mixStatus == next.mixStatus && old.normalized == next.normalized &&
        old.sleepUntilMs == next.sleepUntilMs && old.error == next.error && old.accessHelp == next.accessHelp &&
        old.radioSource == next.radioSource &&
        old.sleepAtEnd == next.sleepAtEnd && old.resolvedProvider == next.resolvedProvider &&
        old.resolvedQuality == next.resolvedQuality && old.decodedDurationMs == next.decodedDurationMs &&
        old.switching == next.switching && old.resolvedPin == next.resolvedPin && old.preview == next.preview &&
        old.queue == next.queue

interface Player : AutoCloseable {
    val state: StateFlow<Playback>
    /** Track, transport and queue changes. Read state for the current playhead. */
    val contentChanges: Flow<Playback> get() = state.distinctUntilChanged(::samePlaybackLayout)
    fun play(songs: List<Song>, index: Int = 0)
    fun playDownloads(rows: List<Download>, append: Boolean = false)
    fun enqueue(songs: List<Song>, next: Boolean = false)
    fun select(id: String)
    fun remove(id: String)
    fun move(id: String, toIndex: Int)
    fun clear()
    fun pause()
    fun resume()
    fun toggle()
    fun seek(positionMs: Long)
    fun previous()
    fun next()
    fun volume(value: Float)
    fun repeat(mode: Repeat)
    fun shuffle(enabled: Boolean)
    fun autoMix(enabled: Boolean)
    fun normalize(enabled: Boolean)
    val quality: QualityService? get() = null
    fun switch(selection: Selection)
    fun switchFor(itemId: String, selection: Selection)
    fun cancelSwitch(itemId: String)
    fun sleep(minutes: Int)
    fun deviceChanged()
    fun invalidate(sourceId: String)
}

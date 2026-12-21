// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.core.*
import coda.online.*
import coda.playback.DesktopPlayer
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONObject

/** Consume only audible updates. Reporting never blocks local history or the output clock. */
internal class PlaybackEvents(private val gate: Gateway, private val library: Library, private val log: Diagnostics) {
    private data class Session(val item: QueueItem, val version: Triple<String,Long,String>?,
        val quality: String, var last: Long, val operation: Long?, var playing: Boolean = true, var listened: Long = 0)
    private val messages = Channel<suspend () -> Unit>(64)
    suspend fun drain() {
        for (message in messages) {
            try { message() } catch (cancel: CancellationException) { throw cancel }
            catch (e: Exception) { log.event("report.failed",e) }
        }
    }
    private fun send(session: Session, start: Boolean, completed: Boolean = false) {
        log.record(if (start) "playback.started" else if (completed) "playback.completed" else "playback.ended",
            operation = session.operation, span = session.operation?.let { log.nextOperation() }, parent = session.operation)
        val song = session.item.song
        val version = session.version ?: return
        val event = JSONObject().put("type", if (start) "start" else "end")
            .put("song",song.wire()).put("position",session.last / 1000.0)
        if (start) event.put("quality",session.quality.ifEmpty { null })
        else event.put("duration",song.durationMs / 1000.0).put("progress",session.listened / 1000.0)
            .put("completed",completed)
        val queued = messages.trySend {
            val owner = gate.owner(song.sourceId)
            if (version == gate.snapshot(song.sourceId) && gate.allowed(song.sourceId,"reports")) {
                val methods = gate.source(song.sourceId).members
                if ("reportPlayback" in methods) gate.call(song.sourceId, "reportPlayback", event, account = song.accountId, expected = owner)
                if (start && "recentPlay" in methods && version == gate.snapshot(song.sourceId))
                    gate.call(song.sourceId, "recentPlay", song.wire(), account = song.accountId, expected = owner)
            }
        }
        if (queued.isFailure) log.record("report.dropped", operation = session.operation)
    }
    suspend fun observe(player: Player) {
        var previous: Session? = null
        try {
            player.state.collect { state ->
                val item = state.current
                val old = previous
                val same = old != null && old.item.id == item?.id
                if (old != null) {
                    val end = state.durationMs > 0 && state.positionMs >= state.durationMs && !state.playing
                    val repeated = same && old.item.song.durationMs > 0 && old.last >= old.item.song.durationMs - 500 && old.last > 1000 && state.positionMs < 500
                    if (!same || end || repeated || (!state.playing && state.error != null)) {
                        send(old,false,end || repeated || old.item.song.durationMs > 0 && old.last >= old.item.song.durationMs - 500)
                        previous = null
                    } else {
                        if (old.playing) old.listened += (state.positionMs - old.last).takeIf { it in 0..1000 } ?: 0
                        old.playing = state.playing && !state.loading
                        old.last = state.positionMs
                    }
                }
                if (item != null && state.playing && !state.loading && previous == null) {
                    val song = item.song
                    val owner = if (state.resolvedProvider.ifBlank { state.selection.provider.ifBlank { song.sourceId } } == song.sourceId)
                        runCatching { gate.snapshot(song.sourceId) }.getOrNull() else null
                    val session = Session(item,owner,state.resolvedQuality.ifBlank { state.selection.quality },state.positionMs,
                        (player as? DesktopPlayer)?.operationFor(item.id))
                    previous = session
                    send(session,true)
                    try { library.played(song) } catch (e: Exception) { log.record("history.failed",e, operation = session.operation) }
                }
            }
        } finally {
            previous?.let { send(it,false) }
            messages.close()
        }
    }
}

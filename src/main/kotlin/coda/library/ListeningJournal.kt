// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.Writer
import java.nio.file.Files
import java.nio.file.Path

internal const val LISTENING_JOURNAL_FORMAT = "CodaWindows/listening-1"
private const val MAX_EVENTS = 10_000

internal fun ListeningEvent.row() = track.toDiskForJson().put("event", id).put("start", startedAt).put("heard", heardMs)
    .put("device", device).put("deviceName", deviceName).put("length", durationMs)

internal fun DiskSongReader.event(it: JSONObject): ListeningEvent {
    val track = read(it)
    return ListeningEvent(it.getString("event"), track, it.getLong("start"), it.getLong("heard"), it.optLong("length", track.durationMs),
        it.optString("device"), it.optString("deviceName"))
}

private fun Writer.journal(events: List<ListeningEvent>, generation: String) {
    write("{\"format\":\"$LISTENING_JOURNAL_FORMAT\",\"generation\":")
    JSONObject.quote(generation, this)
    rows("events", events) { it.row().write(this) }
    write("}")
}

private fun JSONTokener.journal(generation: String): List<ListeningEvent>? {
    val reader = DiskSongReader()
    val meta = JSONObject()
    var events: List<ListeningEvent>? = null
    readFields { name ->
        if (name == "events") events = readItems { reader.event(nextValue() as JSONObject) }
        else meta.put(name, nextValue())
    }
    return if (meta.optString("format") == LISTENING_JOURNAL_FORMAT && meta.optString("generation") == generation) events else null
}

internal fun listeningJournal(events: List<ListeningEvent>, generation: String = ""): ByteArray =
    ByteArrayOutputStream().apply { bufferedWriter(Charsets.UTF_8).use { it.journal(events, generation) } }.toByteArray()

internal fun parseListeningJournal(bytes: ByteArray, generation: String = ""): List<ListeningEvent>? = try {
    bytes.inputStream().reader().use { DiskJsonTokener(it).journal(generation) }
} catch (_: Exception) {
    null
}

/** Journal rows win when they have heard at least as much as the last full catalog save. */
internal fun mergeListeningEvents(stored: List<ListeningEvent>, journal: List<ListeningEvent>): List<ListeningEvent> {
    if (journal.isEmpty()) return stored
    val chosen = HashMap<String, ListeningEvent>(stored.size + journal.size)
    for (event in stored) chosen[event.id] = event
    for (event in journal) {
        val previous = chosen[event.id]
        if (previous == null || event.heardMs >= previous.heardMs) chosen[event.id] = event
    }
    val seen = HashSet<String>(chosen.size)
    val merged = ArrayList<ListeningEvent>(chosen.size)
    for (event in journal) {
        val row = chosen[event.id] ?: continue
        if (seen.add(row.id)) merged.add(row)
    }
    for (event in stored) {
        if (seen.add(event.id)) merged.add(chosen.getValue(event.id))
    }
    return if (merged.size <= 10_000) merged else merged.take(10_000)
}

// Under the library writer lock, only a checkpoint can reorder the current
// generation's events. All unsaved events therefore form a contiguous prefix.
internal class ListeningJournal(val file: Path) {
    private var prefix: Int? = null
    val pending get() = prefix != null

    fun restore(base: Catalog): Catalog {
        if (Files.notExists(file)) return base
        prefix = 0
        val extra = try {
            file.readLibraryDocument { it.journal(base.generation) }
        } catch (_: Exception) {
            null
        } ?: return base
        val merged = mergeListeningEvents(base.events, extra)
        prefix = minOf(extra.size, merged.size)
        return if (merged === base.events) base else base.copy(events = merged)
    }

    fun checkpoint(current: Catalog, row: ListeningEvent): Catalog {
        val prior = prefix ?: 0
        var changed = prior + 1
        val events = ArrayList<ListeningEvent>(minOf(MAX_EVENTS, current.events.size + 1))
        events.add(row)
        for ((index, event) in current.events.withIndex()) {
            if (event.id == row.id) {
                if (index < prior) changed--
            } else {
                events.add(event)
                if (events.size == MAX_EVENTS) break
            }
        }
        changed = minOf(changed, events.size)
        file.writeLibraryDocument { it.journal(events.subList(0, changed), current.generation) }
        prefix = changed
        return current.copy(events = events)
    }

    fun committed() { prefix = null }
}

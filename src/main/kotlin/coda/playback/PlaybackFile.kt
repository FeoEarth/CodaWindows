// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.playback

import coda.core.*
import coda.library.*
import java.io.*
import java.lang.ref.WeakReference
import java.nio.file.*
import java.nio.file.StandardCopyOption.*
import java.util.UUID
import org.json.*

internal data class Saved(
    val player: Playback = Playback(), val ordered: List<QueueItem> = player.queue,
    val options: MixOptions = MixOptions(), val endpoint: String? = null,
    val priorityEnd: String? = null, val mode: OutputMode = OutputMode.Standard,
)

internal fun MixOptions.checked() = copy(
    bars = bars.takeIf { it in MixOptions.lengths } ?: 8,
    earlyBars = earlyBars.takeIf { it in MixOptions.early } ?: 4,
    maxPercent = if (maxPercent.isFinite()) maxPercent.coerceIn(1.0, 8.0) else 5.0,
    confidence = confidence.coerceIn(MixOptions.thresholds),
    fixedDuration = fixedDuration.coerceIn(MixOptions.durations),
    preload = preload.coerceIn(MixOptions.leads),
)

private const val MAX_FILE_BYTES = 64L * 1024 * 1024
private const val QUEUE_CACHE_BYTES = 1024 * 1024
private const val MAX_PROGRESS_BYTES = 256

// Decide whether to keep a copy at the UTF-8 encoder boundary. Even a single
// very large record cannot grow the cache past its budget. Once it overflows,
// stream every subsequent chunk straight into the atomic replacement.
private class QueueOutput(private val out: OutputStream, cacheable: Boolean) : OutputStream() {
    private var cache: ByteArrayOutputStream? = if (cacheable) ByteArrayOutputStream(DEFAULT_BUFFER_SIZE) else null
    private var written = 0L

    private fun destination(length: Int): OutputStream {
        written += length
        require(written < MAX_FILE_BYTES)
        val pending = cache ?: return out
        if (written <= QUEUE_CACHE_BYTES) return pending
        pending.writeTo(out)
        cache = null
        return out
    }

    override fun write(b: Int) = destination(1).write(b)
    override fun write(bytes: ByteArray, off: Int, len: Int) = destination(len).write(bytes, off, len)
    fun finish() = cache?.toByteArray()?.also { out.write(it) }
}

private class QueueDocument(input: Reader) {
    val header = JSONObject()
    val ordered: List<QueueItem>
    val order: List<String>

    init {
        var tracks: List<QueueItem>? = null
        var ids: List<String>? = null
        val tokens = DiskJsonTokener(input)
        tokens.readFields { name ->
            when (name) {
                "tracks" -> {
                    val reader = DiskSongReader()
                    tracks = tokens.readItems(ids?.size ?: 16) {
                        val row = tokens.nextValue() as JSONObject
                        QueueItem(reader.read(row), row.getString("slot"))
                    }
                }
                "order" -> {
                    val known = tracks
                    ids = tokens.readItems(known?.size ?: 16) { index ->
                        val id = tokens.nextValue() as String
                        known?.getOrNull(index)?.id?.takeIf { it == id } ?: id
                    }
                }
                else -> header.put(name, tokens.nextValue())
            }
        }
        ordered = requireNotNull(tracks)
        order = requireNotNull(ids)
    }
}

internal class PlaybackFile(data: File) {
    private val file = data.resolve("playback.json")
    private val progress = data.resolve("playback-progress.json")

    // The serial writer receives immutable lists. Keep small queues in sanitized
    // UTF-8. For large ones only remember which complete file we can checkpoint.
    private class QueueSnapshot(saved: Saved, val bytes: ByteArray?, val header: String) {
        private val tracks = WeakReference(saved.ordered)
        private val order = WeakReference(saved.player.queue)
        val token = if (bytes == null) UUID.randomUUID().toString() else null
        private var length = 0L
        private var modified = 0L

        fun matches(saved: Saved) = tracks.get() === saved.ordered && order.get() === saved.player.queue
        fun committed(file: File) {
            if (token == null) return
            length = file.length()
            modified = file.lastModified()
        }
        fun intact(file: File) = length > 0 && file.isFile && file.length() == length && file.lastModified() == modified
    }
    private var cached: QueueSnapshot? = null

    private fun writeQueue(out: OutputStream, saved: Saved, cacheable: Boolean): ByteArray? {
        val queue = QueueOutput(out, cacheable)
        DiskJsonWriter(queue).use { writer ->
            writer.write(",\"tracks\":[")
            saved.ordered.forEachIndexed { i, item ->
                if (i != 0) writer.write(",")
                writer.songRow(item.song) {
                    write(",\"slot\":")
                    JSONObject.quote(item.id, this)
                }
            }
            writer.write("],\"order\":[")
            saved.player.queue.forEachIndexed { i, item ->
                if (i != 0) writer.write(",")
                JSONObject.quote(item.id, writer)
            }
            writer.write("]")
        }
        return queue.finish()
    }

    fun save(saved: Saved, periodic: Boolean = false) {
        val p = saved.player
        // A validated lease or matched recording cannot be reconstructed from provider + tier.
        val selection = p.selection.takeIf { it.pin.isEmpty() } ?: Selection()
        val json = JSONObject().put("version", 1).put("endpoint", saved.endpoint)
            .put("outputMode", saved.mode.name)
            .put("current", p.currentId).put("nextThrough", saved.priorityEnd)
            .put("volume", p.volume)
            .put("quality", selection.quality).put("provider", selection.provider)
            .put("repeat", p.repeat.name).put("shuffle", p.shuffle)
            .put("mix", p.autoMix).put("normalize", p.normalized)
            .put("options", with(saved.options) {
                JSONObject().put("method", method.name).put("bars", bars).put("early", earlyBars)
                    .put("speed", speed).put("limit", maxPercent).put("skip", skipQuiet)
                    .put("online", online).put("confidence", confidence).put("fallback", fallback.name)
                    .put("curve", curve.name).put("duration", fixedDuration).put("lead", preload)
            })
        // A periodic tick can replace a queued command in the conflated channel.
        // Compare *all* persisted controls and both orders, not just the song ID.
        val header = json.toString().dropLast(1)
        val previous = cached?.takeIf { it.matches(saved) }
        var checkpointFailure: IOException? = null
        if (periodic && previous?.token != null && previous.header == header && previous.intact(file)) {
            val pointer = JSONObject().put("snapshot", previous.token).put("position", p.positionMs)
            try {
                replace(progress) { it.write(pointer.toString().toByteArray()) }
                return
            } catch (failure: IOException) {
                // A blocked auxiliary path must not prevent a normal full save.
                checkpointFailure = failure
            }
        }
        cached = try {
            replace(file) { out ->
                out.write("$header,\"position\":${p.positionMs}".toByteArray())
                // Matching orders with no cached bytes already overflowed
                // the cache. Avoid rebuilding and discarding that first MiB.
                val bytes = previous?.bytes?.also { out.write(it) } ?: writeQueue(out, saved, cacheable = previous == null)
                val snapshot = QueueSnapshot(saved, bytes, header)
                snapshot.token?.let { out.write(",\"snapshot\":\"$it\"".toByteArray()) }
                out.write('}'.code)
                snapshot
            }.also { it.committed(file) }
        } catch (failure: IOException) {
            checkpointFailure?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun <T> replace(target: File, write: (OutputStream) -> T): T {
        target.parentFile.mkdirs()
        val tmp = Files.createTempFile(target.parentFile.toPath(), "playback", ".tmp")
        try {
            val result = Files.newOutputStream(tmp).use(write)
            // Never replace a restorable snapshot with one our reader would reject.
            require(Files.size(tmp) < MAX_FILE_BYTES)
            try {
                Files.move(tmp, target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target.toPath(), REPLACE_EXISTING)
            }
            return result
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    // Never let a damaged or obsolete position invalidate a valid queue. Every
    // full write (including a seek back to the same time) gets a fresh token.
    private fun position(snapshot: JSONObject, duration: Long): Long {
        fun valid(value: Long) = value >= 0 && (duration <= 0 || value < duration)
        val fallback = snapshot.optLong("position").takeIf(::valid) ?: 0L
        val token = snapshot.opt("snapshot") as? String ?: return fallback
        if (token.isEmpty() || !progress.isFile || progress.length() !in 1L..MAX_PROGRESS_BYTES) return fallback
        return try {
            val bytes = progress.inputStream().use { it.readNBytes(MAX_PROGRESS_BYTES + 1) }
            if (bytes.size > MAX_PROGRESS_BYTES) return fallback
            val pointer = JSONObject(bytes.decodeToString())
            if (pointer.opt("snapshot") != token) return fallback
            val value = when (val number = pointer.opt("position")) {
                is Int -> number.toLong()
                is Long -> number
                else -> return fallback
            }
            value.takeIf(::valid) ?: fallback
        } catch (_: IOException) {
            fallback
        } catch (_: JSONException) {
            fallback
        }
    }

    fun load(onFailure: (Exception) -> Unit = {}): Saved {
        if (!file.isFile) return Saved()
        return try {
            require(file.length() < MAX_FILE_BYTES)
            val document = try {
                DiskJsonReader(file.bufferedReader()).use(::QueueDocument)
            } catch (_: StackOverflowError) {
                error("播放队列层级过深")
            }
            with(document.header) {
                require(getInt("version") == 1)
                val ordered = document.ordered
                val order = document.order
                // Consume each slot exactly once. Equal songs in different slots are legal.
                val slots = ordered.associateByTo(HashMap.newHashMap<String, QueueItem>(ordered.size)) { it.id }
                val selected = slots[optString("current")]
                require(order.size == ordered.size && slots.size == ordered.size)
                val queue = if (ordered.indices.all { order[it] == ordered[it].id }) ordered
                    else order.map { requireNotNull(slots.remove(it)) }
                val current = selected ?: queue.firstOrNull()
                val duration = current?.song?.durationMs ?: 0L
                val position = position(this, duration)
                val p = Playback(queue, current?.id, positionMs = position, durationMs = duration,
                    volume = getDouble("volume").coerceIn(0.0, 1.0).toFloat(),
                    selection = Selection(optString("quality"), optString("provider")),
                    repeat = Repeat.valueOf(getString("repeat")), shuffle = optBoolean("shuffle"),
                    autoMix = optBoolean("mix"), normalized = optBoolean("normalize"))
                val options = with(getJSONObject("options")) {
                    MixOptions(MixMethod.valueOf(getString("method")), getInt("bars"), getInt("early"),
                        getBoolean("speed"), getDouble("limit"), getBoolean("skip"), getBoolean("online"),
                        getInt("confidence"), MixFallback.valueOf(getString("fallback")),
                        MixCurve.valueOf(getString("curve")), getInt("duration"), getInt("lead")).checked()
                }
                val priorityEnd = optString("nextThrough").takeIf { end ->
                    if (end.isEmpty() || current == null) return@takeIf false
                    val start = queue.slotOf(current.id)
                    val last = queue.slotOf(end)
                    val original = ordered.slotOf(current.id)
                    last > start && original >= 0 && ordered.slotOf(end) - original == last - start &&
                        (1..(last - start)).all { offset -> queue[start + offset].id == ordered[original + offset].id }
                }
                val mode = OutputMode.entries.firstOrNull { it.name == optString("outputMode") } ?: OutputMode.Standard
                Saved(p, ordered, options, optString("endpoint").takeIf { it.isNotBlank() }, priorityEnd, mode)
            }
        } catch (failure: Exception) {
            // Preserve earlier damaged snapshots, including two consecutive
            // restore attempts within the same filesystem timestamp.
            try {
                val backup = file.resolveSibling("playback-${System.currentTimeMillis()}-${UUID.randomUUID()}.bak")
                Files.move(file.toPath(), backup.toPath())
            } catch (move: IOException) {
                failure.addSuppressed(move)
            }
            onFailure(failure)
            Saved(Playback(error = "无法恢复播放队列"))
        }
    }
}

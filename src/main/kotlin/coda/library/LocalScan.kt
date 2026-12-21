// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import coda.core.ScanFailure
import coda.core.ScanReport
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

internal data class LocalScan(val entries: List<Entry>, val folders: List<String>, val report: ScanReport)

private sealed interface ScanFileOutcome {
    data class Hit(val same: Entry) : ScanFileOutcome
    data class ProbedEntry(val file: Path, val entry: Entry, val same: Entry?) : ScanFileOutcome
    data class Failed(val file: Path, val error: Exception, val same: Entry?) : ScanFileOutcome
}

private fun Entry.withIdentity(prior: Entry): Entry {
    val previous = prior.song
    val custom = prior.custom && previous.cover?.let { Files.isRegularFile(Path.of(it)) } == true
    val tagged = if (prior.edited) song.copy(title = previous.title, artist = previous.artist, album = previous.album) else song
    return copy(song = tagged.copy(id = previous.id, cover = if (custom) previous.cover else song.cover),
        hidden = prior.hidden, edited = prior.edited, custom = custom)
}

/**
 * Match content before matching an occupied path. A rename and a replacement, or
 * two names exchanging places, must work regardless of directory traversal order.
 * A partial scan may stat an outside path only if its content could have moved.
 */
internal fun matchMoves(
    changes: Map<Path, Entry>, old: Map<Path, Entry>, originals: Collection<Entry> = old.values,
    missing: (Path) -> Boolean,
): Map<Path, Entry> {
    if (changes.isEmpty() || old.isEmpty()) return emptyMap()
    val matches = mutableMapOf<Path, Entry>()
    // An unchanged duplicate probed again (e.g. a tag migration) stays in its
    // existing slot. Remove these pairs before inferring any cross-path moves.
    for ((file, fresh) in changes) {
        val same = old[file] ?: continue
        if (same.digest == fresh.digest) matches[file] = same
    }
    val byDigest = (changes.keys - matches.keys).groupBy { changes.getValue(it).digest }
    if (byDigest.isNotEmpty()) {
        val candidates = originals.asSequence().filter { it.digest in byDigest }.mapNotNull { entry ->
            val file = entry.song.localFile() ?: return@mapNotNull null
            // A missing song can share its former path with a different live
            // song. It must remain eligible when the original resurfaces.
            entry.takeIf { old[file] !== entry || file !in matches && (file in changes || missing(file)) }
        }.groupBy { it.digest }
        for ((digest, targets) in byDigest) {
            val prior = candidates[digest]?.singleOrNull() ?: continue
            if (targets.size == 1) matches[targets.single()] = prior
        }
    }
    val claimed = matches.values.mapTo(hashSetOf()) { it.song.id }
    for (file in changes.keys) {
        val same = old[file] ?: continue
        if (file !in matches && same.song.id !in claimed) matches[file] = same
    }
    return matches
}

internal suspend fun Catalog.scanLocal(
    paths: List<String>, probe: MediaProbe, reportFailure: (String, Throwable) -> Unit,
    preview: suspend (List<Entry>) -> Unit,
): LocalScan {
    val context = currentCoroutineContext()
    val added = paths.map { Path.of(it).toAbsolutePath().normalize() }.distinct()
    val roots = (view.folders.map { Path.of(it) } + added.filter { Files.isDirectory(it) }).distinct()
    val files = linkedSetOf<Path>()
    val failures = linkedMapOf<Path, ScanFailure>()
    fun record(file: Path, cause: Exception, fallback: String) {
        val reason = when (cause) {
            is NoSuchFileException -> "路径不存在，请确认文件或磁盘仍可用"
            is AccessDeniedException, is SecurityException -> "无法访问，请检查读取权限"
            is kotlinx.coroutines.TimeoutCancellationException -> "读取超时，请稍后重试"
            else -> fallback
        }
        failures[file] = ScanFailure(file.toString(), reason)
    }
    var skipped = 0
    var walkFailed = false
    var inspectFailed = false
    fun failed(file: Path, exc: IOException) {
        context.ensureActive()
        if (!walkFailed) reportFailure("library.scan.walk.failed", exc)
        walkFailed = true
        record(file, exc, "无法读取文件或目录，请检查磁盘连接")
    }

    val walkedStats = HashMap<Path, Pair<Long, Long>>()
    val old = mutableMapOf<Path, Entry>()
    for (entry in entries) {
        val file = entry.song.localFile() ?: continue
        if (!entry.missing || file !in old) old[file] = entry
        if (added.isEmpty() && roots.none { file.startsWith(it) } && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            files.add(file)
    }
    for (folder in added.ifEmpty { roots }) {
        Files.walkFileTree(folder, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                context.ensureActive()
                if (attrs.isRegularFile && file.toFile().extension.lowercase() in audioExtensions) {
                    files.add(file)
                    walkedStats[file] = attrs.size() to attrs.lastModifiedTime().toMillis()
                }
                else if (file == folder) skipped++
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                failed(file, exc)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                context.ensureActive()
                if (exc != null) failed(dir, exc)
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun selected(file: Path) = added.isEmpty() || added.any { file.startsWith(it) }
    val result = entries.associateByTo(linkedMapOf()) { it.song.id }
    for ((file, prior) in old) {
        if (file !in files && selected(file) && Files.notExists(file))
            result[prior.song.id] = prior.copy(missing = true)
    }
    val changes = linkedMapOf<Path, Entry>()
    val knownDigests = entries.mapTo(hashSetOf()) { it.digest }
    val coverExists = HashMap<String, Boolean>()
    fun hasCover(path: String) = coverExists.getOrPut(path) { Files.exists(Path.of(path)) }
    var updated = 0
    var inserted = 0
    val sortedFiles = files.sorted()
    val probeLimiter = Semaphore(minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)))
    var processed = 0
    coroutineScope {
        for (chunk in sortedFiles.chunked(32)) {
            context.ensureActive()
            val outcomes = arrayOfNulls<ScanFileOutcome>(chunk.size)
            val pending = arrayListOf<Pair<Int, Deferred<ScanFileOutcome>>>()
            chunk.forEachIndexed { idx, file ->
                val same = old[file]
                val cachedStat = walkedStats[file]
                val statSize = cachedStat?.first
                val statMod = cachedStat?.second
                val coverOk = same?.song?.cover?.let(::hasCover) != false
                if (statSize != null && statMod != null && same != null && same.song.albumArtist != null &&
                    same.size == statSize && same.modified == statMod && coverOk
                ) {
                    outcomes[idx] = ScanFileOutcome.Hit(same)
                } else {
                    pending += idx to async {
                        try {
                            val size = statSize ?: Files.size(file)
                            val modified = statMod ?: Files.getLastModifiedTime(file).toMillis()
                            if (same != null && same.song.albumArtist != null && same.size == size &&
                                same.modified == modified && coverOk
                            ) {
                                ScanFileOutcome.Hit(same)
                            } else {
                                val media = probeLimiter.withPermit { probe.inspect(file, true) }
                                ScanFileOutcome.ProbedEntry(file, Entry(media.song, media.digest, size, modified, false), same)
                            }
                        } catch (failure: Exception) {
                            context.ensureActive()
                            ScanFileOutcome.Failed(file, failure, same)
                        }
                    }
                }
            }
            for ((idx, job) in pending) outcomes[idx] = job.await()
            for (outcome in outcomes) {
                when (val item = requireNotNull(outcome)) {
                    is ScanFileOutcome.Hit -> {
                        result[item.same.song.id] = item.same.copy(missing = false)
                        if (item.same.missing) updated++ else skipped++
                    }
                    is ScanFileOutcome.ProbedEntry -> {
                        item.entry.song.cover?.let { coverExists[it] = true }
                        if (item.same == null && item.entry.digest !in knownDigests) {
                            result[item.entry.song.id] = item.entry
                            inserted++
                        } else changes[item.file] = item.entry
                    }
                    is ScanFileOutcome.Failed -> {
                        if (!inspectFailed) reportFailure("library.scan.inspect.failed", item.error)
                        inspectFailed = true
                        record(item.file, item.error, "无法读取音频，请检查文件格式或文件是否损坏")
                        item.same?.let { result[it.song.id] = it.copy(missing = true) }
                    }
                }
                processed++
                // Preview only stable identities. Never publish a tentative replacement as a favorite.
                if (processed % 128 == 0) preview(result.values.toList())
            }
        }
    }

    val matches = matchMoves(changes, old, entries) { file ->
        context.ensureActive()
        if (selected(file)) result.getValue(old.getValue(file).song.id).missing else Files.notExists(file)
    }
    // A song displaced by a move may no longer have a file of its own.
    changes.keys.forEach { file -> old[file]?.let { result[it.song.id] = it.copy(missing = true) } }
    for ((file, fresh) in changes) {
        val prior = matches[file]
        val row = if (prior == null) { inserted++; fresh } else { updated++; fresh.withIdentity(prior) }
        result[row.song.id] = row
    }
    val rows = result.values.toList()
    val songs = rows.filter { row ->
        val file = row.song.localFile()
        file != null && !row.hidden && !row.missing && selected(file)
    }.map { it.song }
    val summary = ScanReport(songs, inserted, updated, skipped, failures.values.toList(), rows.count { it.missing })
    return LocalScan(rows, roots.map(Path::toString), summary)
}

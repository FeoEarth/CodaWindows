// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*
import java.time.Instant

private const val SEGMENT = 512 * 1024
private val boundary = Regex("\n(?=\\d{4}-)")
private val historic = Regex("segment-[0-9]{19}\\.log")

/** Only the log writer touches these files. A query or export reads one segment at a time. */
internal class DiagnosticStorage(private val folder: Path) {
    private val active = folder.resolve("coda.log")
    private val previous = folder.resolve("previous.log")
    private var maintainedDay = Long.MIN_VALUE
    private var lastRotation = 0L

    fun owns(path: Path): Boolean = path.parent == folder &&
        (path == active || path == previous || historic.matches(path.fileName.toString()))

    private fun archivedSegments(): List<Path> {
        check(!Files.isSymbolicLink(folder))
        if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) return emptyList()
        return Files.newDirectoryStream(folder, "segment-*.log").use { files ->
            files.filter { owns(it) && Files.isRegularFile(it, NOFOLLOW_LINKS) }.sortedDescending()
        }
    }

    private fun paths(): List<Path> {
        val history = archivedSegments()
        if (history.isEmpty() && !Files.isDirectory(folder, NOFOLLOW_LINKS)) return emptyList()
        return listOf(active, previous).filter { Files.isRegularFile(it, NOFOLLOW_LINKS) } + history
    }

    fun bytes() = paths().sumOf { Files.size(it) }

    private fun blocks(file: Path) = Files.newInputStream(file, NOFOLLOW_LINKS).use {
        // Legacy logs may exceed the old limit by a single exception.
        it.readNBytes(SEGMENT + 32 * 1024).decodeToString()
    }.trimEnd().splitToSequence(boundary)

    fun read(config: LogConfig, now: Long): Sequence<Pair<String, List<DiagnosticEntry>>> {
        val cutoff = Instant.ofEpochMilli(now - config.retentionDays * 86_400_000L)
        return paths().asSequence().take(config.diskMiB * 2).map { file ->
            file.fileName.toString() to blocks(file).mapNotNull(DiagnosticEntry::parse)
                .filter { it.time >= cutoff }.toList()
        }
    }

    fun clear() {
        paths().forEach { Files.deleteIfExists(it) }
    }

    // Delete expired segments on first use, once per day, and when limits change.
    // Every query also checks each timestamp to exclude partially expired records.
    fun maintain(config: LogConfig, now: Long, force: Boolean = false) {
        val day = now / 86_400_000L
        if (!force && day == maintainedDay) return
        val cutoff = now - config.retentionDays * 86_400_000L
        val files = paths()
        for ((index, file) in files.withIndex()) {
            if (index >= config.diskMiB * 2 || Files.getLastModifiedTime(file, NOFOLLOW_LINKS).toMillis() < cutoff)
                Files.deleteIfExists(file)
        }
        maintainedDay = day
    }

    private fun rotate(config: LogConfig) {
        val archive = archivedSegments()
        var moved: Path? = null
        if (Files.isRegularFile(previous, NOFOLLOW_LINKS)) {
            val newest = archive.firstOrNull()?.fileName?.toString()?.removePrefix("segment-")
                ?.removeSuffix(".log")?.toLongOrNull() ?: 0L
            lastRotation = maxOf(System.currentTimeMillis(), lastRotation + 1, newest + 1)
            val name = "segment-" + lastRotation.toString().padStart(19, '0') + ".log"
            moved = folder.resolve(name)
            Files.move(previous, moved)
        }
        Files.move(active, previous, REPLACE_EXISTING)
        val updatedArchive = if (moved != null) listOf(moved) + archive else archive
        updatedArchive.drop(maxOf(0, config.diskMiB * 2 - 2)).forEach { Files.deleteIfExists(it) }
    }

    fun write(lines: List<String>, config: LogConfig, now: Long) {
        Files.createDirectories(folder)
        check(!Files.isSymbolicLink(folder))
        maintain(config, now)
        var size = if (Files.isRegularFile(active, NOFOLLOW_LINKS)) Files.size(active) else 0L
        val buffer = StringBuilder()
        fun flush() {
            if (buffer.isEmpty()) return
            Files.writeString(active, buffer, CREATE, APPEND, NOFOLLOW_LINKS)
            buffer.clear()
        }
        // Host diagnostic records use only ASCII. Never rotate within a stack trace.
        for (line in lines) {
            if (size + line.length > SEGMENT) {
                flush()
                rotate(config)
                size = 0
            }
            buffer.append(line)
            size += line.length
        }
        flush()
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.library.GeneratedAsset
import coda.plugins.atomicWrite
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

private const val MAX_COVERS = 400

// Recount only when either allowance is exhausted. The access order is
// session-local: cache hits never rewrite a file or a persistent index.
internal class ArtworkDiskBudget(
    private val directory: File,
    private val maxBytes: Long = 128L shl 20,
    private val evict: (Path) -> Boolean = { it.toFile().delete() },
) {
    private var slots = 0
    private var bytesLeft = 0L
    private val pending = mutableMapOf<String, Long>()
    private var sequence = 0L
    private val recent = object : LinkedHashMap<String, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) = size > MAX_COVERS
    }

    @Synchronized fun hit(name: String) {
        recent.remove(name)
        recent[name] = ++sequence
    }

    fun write(file: File, bytes: ByteArray) {
        val name = file.name
        synchronized(this) {
            reserve(bytes.size.toLong())
            pending[name] = bytes.size.toLong()
        }
        try {
            // Do not serialize disk flushes or block unrelated hits on them.
            atomicWrite(file, bytes)
            hit(name)
        } finally {
            synchronized(this) { pending.remove(name) }
        }
    }

    @Synchronized fun reserve(bytes: Long = 0L) {
        if (slots <= 0 || bytesLeft < bytes) recount(bytes)
        slots--
        bytesLeft -= bytes
    }

    private class Entry(val file: Path, val bytes: Long, val modified: Long, val lastUse: Long)

    private fun recount(incoming: Long) {
        val root = directory.toPath()
        GeneratedAsset.Cover.checkDirectory(root)
        val entries = ArrayList<Entry>(MAX_COVERS)
        var total = pending.values.sum()
        Files.newDirectoryStream(root).use { paths ->
            for (path in paths) {
                val name = path.fileName.toString()
                if (!GeneratedAsset.Cover.owns(path) || pending.containsKey(name)) continue
                val info = try {
                    Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                } catch (_: IOException) { continue }
                if (!info.isRegularFile) continue
                total += info.size()
                entries.add(Entry(path, info.size(), info.lastModifiedTime().toMillis(), recent[name] ?: 0L))
            }
        }
        var count = entries.size + pending.size
        if (count >= MAX_COVERS || total + incoming > maxBytes) {
            val fileTarget = if (count >= MAX_COVERS) MAX_COVERS * 9 / 10 else MAX_COVERS - 1
            val byteTarget = if (total + incoming > maxBytes) maxOf(0, maxBytes - maxOf(maxBytes / 10, incoming)) else maxBytes
            entries.sortWith(compareBy({ it.lastUse }, { it.modified }))
            for (entry in entries) {
                if (count <= fileTarget && total <= byteTarget) break
                val name = entry.file.fileName.toString()
                if (Files.isRegularFile(entry.file, NOFOLLOW_LINKS) && evict(entry.file)) {
                    count--
                    total -= entry.bytes
                    recent.remove(name)
                }
            }
        }
        // An active or locked file can cause a temporary overshoot. Retry
        // the sweep on the next miss; never lose a requested image over it.
        slots = MAX_COVERS - count
        bytesLeft = maxBytes - total
    }
}

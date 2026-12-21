// SPDX-License-Identifier: AGPL-3.0-or-later
// Storage contract adapted from FeoEarth/CodaAndroid.
package coda.library

import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

internal data class SyncEntry(
    val name: String, val directory: Boolean, val key: String, val stamp: String = "",
    val size: Long = 0, val modified: Long = 0,
)

/** Paths never originate from a remote record. Only exact names in the selected tree are used. */
internal interface SyncStorage {
    val root: SyncEntry
    fun list(parent: SyncEntry): List<SyncEntry>
    fun mkdir(parent: SyncEntry, name: String): SyncEntry
    fun read(entry: SyncEntry, limit: Int): ByteArray
    fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray)
    fun delete(entry: SyncEntry)
}

internal fun String.syncComponent() = isNotBlank() && this != "." && this != ".." &&
    length <= 255 && none { it == '/' || it == '\\' || it.isISOControl() }

internal fun sha256(text: String) = java.util.HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
)

internal fun uuid() = UUID.randomUUID().toString().uppercase()

internal fun moveWithFallback(
    source: Path,
    target: Path,
    replace: Boolean,
    move: (Path, Path, Array<out CopyOption>) -> Path = { s, t, opts -> Files.move(s, t, *opts) },
) {
    try {
        if (replace) move(source, target, arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING))
        else move(source, target, arrayOf(StandardCopyOption.ATOMIC_MOVE))
    } catch (_: AtomicMoveNotSupportedException) {
        if (replace) move(source, target, arrayOf(StandardCopyOption.REPLACE_EXISTING))
        else move(source, target, emptyArray())
    }
}

internal fun Path.atomicWrite(data: ByteArray, sync: Boolean = true, before: () -> Unit = {}) {
    atomicReplace { temp ->
        if (sync) Files.write(temp, data, StandardOpenOption.SYNC) else Files.write(temp, data)
        before()
    }
}

internal fun Path.atomicReplace(prepare: (Path) -> Unit) {
    Files.createDirectories(parent)
    val temp = Files.createTempFile(parent, ".coda-", ".tmp")
    try {
        prepare(temp)
        moveWithFallback(temp, this, replace = true)
    } finally {
        Files.deleteIfExists(temp)
    }
}

internal class FolderStorage(base: Path) : SyncStorage {
    private val path = base.toRealPath()
    private fun entry(file: Path): SyncEntry {
        require(file.startsWith(path) && file.toRealPath() == file)
        val attr = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(attr.isDirectory || attr.isRegularFile)
        return SyncEntry(file.fileName?.toString().orEmpty(), attr.isDirectory, file.toString(),
            "${attr.fileKey()}:${attr.lastModifiedTime()}", attr.size(), attr.lastModifiedTime().toMillis())
    }
    override val root = entry(path).also { require(it.directory) }
    private fun dir(parent: SyncEntry) = Path.of(parent.key).also { require(entry(it).directory) }

    override fun list(parent: SyncEntry) = Files.newDirectoryStream(dir(parent)).use { stream ->
        stream.asSequence().filter { it.fileName.toString().syncComponent() }.take(50001)
            .map(::entry).toList().also { require(it.size <= 50000) }
    }
    override fun mkdir(parent: SyncEntry, name: String): SyncEntry {
        require(name.syncComponent())
        return entry(Files.createDirectory(dir(parent).resolve(name)))
    }
    override fun read(entry: SyncEntry, limit: Int): ByteArray {
        val file = Path.of(entry.key)
        require(!entry.directory && entry.size <= limit && entry(file) == entry)
        return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(limit + 1).also { bytes -> require(bytes.size.toLong() == entry.size && entry(file) == entry) }
        }
    }
    override fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray) {
        require(name.syncComponent())
        val target = dir(parent).resolve(name)
        target.atomicWrite(data) {
            require(if (expected == null) Files.notExists(target, LinkOption.NOFOLLOW_LINKS) else entry(target) == expected) {
                "同步文件已变更，请重试"
            }
        }
    }
    override fun delete(entry: SyncEntry) {
        val file = Path.of(entry.key)
        require(!entry.directory && entry(file) == entry)
        Files.delete(file)
    }
}

internal val validQualities = setOf("standard", "higher", "exhigh", "lossless", "hires", "jyeffect", "sky", "jymaster")

internal class SyncClock(private val path: Path) {
    private val saved = if (Files.notExists(path)) JSONObject().put("device", uuid())
        else JSONObject(Files.readString(path))
    val device = saved.getString("device").also { require(HandoffCodec.uuid(it)) }
    private var observed = saved.optLong("counter", 0)
    private var flushed = observed
    fun see(next: Long) { if (next in 1 until Long.MAX_VALUE) observed = maxOf(observed, next) }
    fun flush() {
        if (observed == flushed && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return
        path.atomicWrite(saved.put("counter", observed).toString().toByteArray())
        flushed = observed
    }
    fun next(): SettingRevision {
        require(observed in 0 until Long.MAX_VALUE - 1) { "同步版本超出范围" }
        return SettingRevision(++observed, device)
    }
}

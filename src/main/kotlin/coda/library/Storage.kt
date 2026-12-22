// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.*

internal enum class StorageArea { Media, Lyrics, Covers, Offline }

internal data class DeviceCapacity(val total: Long, val available: Long) {
    init { require(total > 0 && available in 0..total) }
    val usedFraction get() = ((total - available).toDouble() / total).toFloat()
}

internal class StorageSnapshot(
    val volume: DeviceCapacity?, val dataBytes: Long, val partial: Boolean,
    private val sizes: LongArray, private val removable: LongArray,
    val locations: Map<StorageArea,StorageLocation> = emptyMap(),
    val invalidPaths: Boolean = false,
) {
    fun bytes(area: StorageArea) = sizes[area.ordinal]
    fun cleanable(area: StorageArea) = removable[area.ordinal]
}

// User covers, pinned lyrics and downloaded artwork share these directories
// with generated files. Count all of them but only remove host-generated names.
internal enum class GeneratedAsset(private val namePattern: Regex) {
    Media(Regex("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}(?:-clear)?\\.spool")),
    Cover(Regex("[0-9a-f]{64}\\.jpg")),
    Lyrics(Regex("auto-offset-[0-9a-f]{32}\\.json")),
    Amll(Regex("raw-lyrics-index\\.jsonl")),
    ;

    fun owns(path: Path) = namePattern.matches(path.fileName.toString())

    fun checkDirectory(directory: Path) {
        // A replacement link must not redirect cleanup out of the data tree.
        val parent = requireNotNull(directory.parent)
        require(Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS) &&
            Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS) &&
            directory.toRealPath() == parent.toRealPath().resolve(directory.fileName)) { "缓存目录已变更，无法清理" }
    }

    fun clear(directory: Path) {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return
        checkDirectory(directory)
        Files.newDirectoryStream(directory).use { files ->
            for (file in files) {
                if (owns(file) && Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(file)
            }
        }
    }
}

private val privateDownload = Regex("(?i)(?:\\.coda-[a-f0-9-]{36}\\.(?:part|etag)|[a-f0-9-]{36}\\.media)")

// Only count recognized files outside the app's data tree. Never traverse a
// picked parent, a music collection, an export folder or an unknown subdirectory.
internal suspend fun storageSnapshot(root: Path, idleMedia: Long, paths: StoragePaths? = null): StorageSnapshot = withContext(Dispatchers.IO) {
    val volume = runCatching {
        val store = Files.getFileStore(root)
        val total = store.totalSpace
        DeviceCapacity(total,store.usableSpace.coerceIn(0,total))
    }.getOrNull()
    val categories = mapOf(
        root.resolve("stream") to StorageArea.Media,
        root.resolve("lyrics") to StorageArea.Lyrics,
        root.resolve("lyrics/amll") to StorageArea.Lyrics,
        root.resolve("pictures") to StorageArea.Covers,
        root.resolve("library/covers") to StorageArea.Covers,
        root.resolve("library/offline") to StorageArea.Offline,
    )
    val sizes = LongArray(StorageArea.entries.size)
    val removable = LongArray(sizes.size)
    var total = 0L
    var partial = false
    val caller = currentCoroutineContext()
    val activeMedia = paths?.current(StorageArea.Media) ?: root.resolve("stream")
    var activeBytes = 0L
    fun count(file: Path, bytes: Long, area: StorageArea, external: Boolean) {
        val generated = when (area) {
            StorageArea.Media -> GeneratedAsset.Media.owns(file)
            StorageArea.Lyrics -> if (file.parent.fileName.toString() == "amll") GeneratedAsset.Amll.owns(file)
                else GeneratedAsset.Lyrics.owns(file)
            StorageArea.Covers -> GeneratedAsset.Cover.owns(file)
            StorageArea.Offline -> false
        }
        if (external) {
            if (!generated && !(area == StorageArea.Offline && privateDownload.matches(file.fileName.toString()))) return
            total += bytes
        }
        sizes[area.ordinal] += bytes
        if (area == StorageArea.Media && file.parent == activeMedia) activeBytes += bytes
        else if (generated) removable[area.ordinal] += bytes
    }
    Files.walkFileTree(root,object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            caller.ensureActive()
            return if (attrs.isOther || attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            caller.ensureActive()
            if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return FileVisitResult.CONTINUE
            val bytes = attrs.size()
            total += bytes
            val area = categories[file.parent] ?: return FileVisitResult.CONTINUE
            count(file,bytes,area,false)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            caller.ensureActive()
            if (file == root) throw exc
            partial = true
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?) =
            if (exc == null) FileVisitResult.CONTINUE else visitFileFailed(dir,exc)
    })
    fun scan(dir: Path, area: StorageArea) {
        Files.newDirectoryStream(dir).use { files ->
            for (file in files) {
                caller.ensureActive()
                val attrs = Files.readAttributes(file,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
                if (attrs.isRegularFile && !attrs.isOther && !attrs.isSymbolicLink) count(file,attrs.size(),area,true)
            }
        }
    }
    for (folder in paths?.folders.orEmpty()) {
        try {
            caller.ensureActive()
            val dir = folder.checked()
            scan(dir,folder.area)
            val subfolder = when (folder.area) {
                StorageArea.Lyrics -> "amll"
                StorageArea.Covers -> "local"
                else -> null
            }
            if (subfolder != null && Files.exists(dir.resolve(subfolder),LinkOption.NOFOLLOW_LINKS))
                scan(folder.child(subfolder),folder.area)
        } catch (failure: Exception) {
            caller.ensureActive()
            partial = true
        }
    }
    removable[StorageArea.Media.ordinal] += idleMedia.coerceIn(0,activeBytes)
    StorageSnapshot(volume,total,partial,sizes,removable,paths?.locations().orEmpty(),paths?.invalid == true)
}

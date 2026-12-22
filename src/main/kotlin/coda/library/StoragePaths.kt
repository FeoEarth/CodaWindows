// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.library

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import org.json.JSONArray
import org.json.JSONObject

internal data class StorageLocation(
    val path: Path,
    val preferred: Path,
    val default: Path,
    val fallback: Boolean,
    val available: Long?,
) {
    val pending get() = !fallback && path != preferred
}

internal fun defaultDownloadFolder(): Path = Path.of(System.getProperty("user.home"), "Music", "Coda")

internal class OfflineStorageUnavailable(cause: Throwable? = null) :
    IllegalArgumentException("离线音乐目录不可用，请连接原磁盘并检查文件夹后重试", cause)

internal fun checkWritableFolder(path: Path) {
    require(Files.isDirectory(path)) { "请选择已有的文件夹" }
    val probe = Files.createTempFile(path, ".coda-check-", ".tmp")
    try {
        Files.write(probe, byteArrayOf(0), StandardOpenOption.WRITE, NOFOLLOW_LINKS)
    } finally {
        Files.deleteIfExists(probe)
    }
}

private fun Path.checkRealDirectory() {
    val attributes = Files.readAttributes(this, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    require(attributes.isDirectory && !attributes.isOther && !attributes.isSymbolicLink && toRealPath() == this) {
        "请选择本机的实际文件夹，不能使用符号链接或目录联接"
    }
}

internal fun StorageArea.defaultPath(data: Path): Path = data.resolve(when (this) {
    StorageArea.Media -> "stream"
    StorageArea.Covers -> "pictures"
    StorageArea.Lyrics -> "lyrics"
    StorageArea.Offline -> "library/offline"
})

// Never use the picked directory itself as a cache. A drive letter alone
// cannot identify a removable disk. Verify the app-owned child and its marker.
internal data class ManagedFolder(val area: StorageArea, val parent: Path, val id: String) {
    init {
        require(HandoffCodec.uuid(id) && parent.isAbsolute && parent.normalize() == parent)
        require(!parent.toString().startsWith("\\\\"))
    }
    val path: Path = parent.resolve("Coda-${area.name}-${id.take(8)}")
    private val marker = path.resolve(".coda-storage")

    fun checked(): Path {
        parent.checkRealDirectory()
        path.checkRealDirectory()
        require(Files.isRegularFile(marker, NOFOLLOW_LINKS) && Files.size(marker) == id.length.toLong() &&
            Files.newInputStream(marker, NOFOLLOW_LINKS).use { it.readNBytes(id.length + 1).decodeToString() == id }) {
            "文件夹标识已改变，请重新选择存储位置"
        }
        return path
    }

    fun matches(directory: Path) = runCatching { checked() == directory }.getOrDefault(false)

    fun child(name: String, create: Boolean = false): Path {
        require(name == "local" && area == StorageArea.Covers || name == "amll" && area == StorageArea.Lyrics)
        val dir = checked().resolve(name)
        if (create) Files.createDirectories(dir)
        dir.checkRealDirectory()
        return dir
    }

    fun create() {
        parent.checkRealDirectory()
        Files.createDirectory(path)
        try {
            path.checkRealDirectory()
            Files.writeString(marker, id, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            checkWritableFolder(checked())
        } catch (failure: Exception) {
            removeEmpty()
            throw failure
        }
    }

    // Roll back only a new, empty directory made by this operation.
    fun removeEmpty() {
        runCatching {
            path.checkRealDirectory()
            if (Files.exists(marker, NOFOLLOW_LINKS)) {
                checked()
                if (Files.newDirectoryStream(path).use { files -> files.any { it != marker } }) return
                Files.delete(marker)
            }
            Files.deleteIfExists(path)
        }
    }
}

private data class StoragePlan(
    val folders: List<ManagedFolder> = emptyList(),
    val selected: Map<StorageArea,ManagedFolder> = emptyMap(),
) {
    fun encode(): ByteArray {
        val rows = JSONArray()
        for (folder in folders) rows.put(JSONObject().put("area",folder.area.name).put("id",folder.id)
            .put("parent",folder.parent.toString()).put("selected",selected[folder.area] == folder))
        return JSONObject().put("version",1).put("folders",rows).toString().toByteArray()
    }

    companion object {
        fun read(file: Path): StoragePlan {
            if (Files.notExists(file, NOFOLLOW_LINKS)) return StoragePlan()
            require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) in 1..1_048_576L)
            val json = JSONObject(Files.readString(file))
            require(json.getInt("version") == 1)
            val rows = json.getJSONArray("folders")
            val selected = mutableMapOf<StorageArea,ManagedFolder>()
            val folders = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val folder = ManagedFolder(StorageArea.valueOf(row.getString("area")),
                    Path.of(row.getString("parent")),row.getString("id"))
                if (row.getBoolean("selected")) require(selected.put(folder.area,folder) == null)
                folder
            }
            require(folders.distinctBy { it.id }.size == folders.size && folders.distinctBy { it.path }.size == folders.size)
            return StoragePlan(folders,selected)
        }
    }
}

/** Only local state, outside portable settings and library restore. Readers keep
 * one immutable set of active paths for the lifetime of the player. */
internal class StoragePaths(root: Path, private val installation: Path? = null) {
    val data = root.toAbsolutePath().normalize()
    private val file = data.resolve("storage-locations.json")
    private val initial = runCatching { StoragePlan.read(file) }
    @Volatile private var plan = initial.getOrDefault(StoragePlan())
    val invalid get() = initial.isFailure
    val folders get() = plan.folders
    private val active = plan.selected.filterValues { folder ->
        runCatching { checkWritableFolder(folder.checked()) }.isSuccess
    }

    fun current(area: StorageArea) = active[area]?.path ?: area.defaultPath(data)
    fun managed(area: StorageArea) = active[area]
    val offlineId get() = active[StorageArea.Offline]?.id

    // The installer replaces the program tree during upgrades. An export
    // placed in a generated cache would also be difficult to distinguish.
    fun checkDestination(directory: Path) {
        require(installation == null || !directory.startsWith(installation)) {
            "升级会替换 Coda 安装目录，请选择其他文件夹"
        }
        require(folders.none { directory.startsWith(it.path) } &&
            StorageArea.entries.none { directory.startsWith(it.defaultPath(data)) }) {
            "请选择 Coda 缓存和离线音乐目录以外的文件夹"
        }
    }

    fun localCover(file: Path): Boolean {
        if (!GeneratedAsset.Cover.owns(file)) return false
        val folder = folders.singleOrNull { it.area == StorageArea.Covers && it.path == file.parent?.parent } ?: return false
        return runCatching { folder.child("local") == file.parent }.getOrDefault(false)
    }

    fun clearGenerated(area: StorageArea) {
        require(area != StorageArea.Offline)
        fun clear(path: Path) {
            when (area) {
                StorageArea.Media -> if (path != current(area)) GeneratedAsset.Media.clear(path)
                StorageArea.Lyrics -> {
                    GeneratedAsset.Lyrics.clear(path)
                    GeneratedAsset.Amll.clear(path.resolve("amll"))
                }
                StorageArea.Covers -> GeneratedAsset.Cover.clear(path)
                StorageArea.Offline -> error("请通过下载任务管理离线音乐")
            }
        }
        clear(area.defaultPath(data))
        for (folder in folders.filter { it.area == area }) {
            val path = runCatching { folder.checked() }.getOrNull() ?: continue
            clear(path)
            if (area == StorageArea.Covers) GeneratedAsset.Cover.clear(path.resolve("local"))
        }
    }

    fun offline(id: String): Path = try {
        folders.single { it.area == StorageArea.Offline && it.id == id }.checked()
    } catch (failure: Exception) {
        throw OfflineStorageUnavailable(failure)
    }

    fun locations() = StorageArea.entries.associateWith { area ->
        val path = current(area)
        val choice = plan.selected[area]
        val default = area.defaultPath(data)
        val fallback = choice != null && area !in active && initial.getOrNull()?.selected?.get(area) == choice
        val available = runCatching { Files.getFileStore(active[area]?.checked() ?: data).usableSpace }.getOrNull()
        StorageLocation(path,choice?.path ?: default,default,fallback,available)
    }

    private fun save(next: StoragePlan) {
        val bytes = next.encode()
        require(bytes.size <= 1_048_576) { "本机存储位置记录过多" }
        file.atomicWrite(bytes)
        plan = next
    }

    @Synchronized
    fun undo(area: StorageArea) {
        // Restore the exact identity selected at startup, even if that drive
        // is temporarily absent. Selecting its parent again could bind another disk.
        require(!invalid) { "本机存储位置配置无法读取，已保留原文件" }
        val prior = initial.getOrThrow().selected[area]
        val restored = if (prior == null) plan.selected - area else plan.selected + (area to prior)
        save(plan.copy(selected = restored))
    }

    @Synchronized
    fun select(areas: Set<StorageArea>, parent: Path?) {
        require(!invalid) { "本机存储位置配置无法读取，已保留原文件" }
        require(areas.isNotEmpty())
        if (parent != null) {
            require(parent.isAbsolute && parent.normalize() == parent && !parent.toString().startsWith("\\\\")) {
                "请选择本机上的文件夹"
            }
            checkDestination(parent)
            require(!parent.startsWith(data)) {
                "请选择 Coda 数据和缓存目录之外的文件夹"
            }
            parent.checkRealDirectory()
            checkWritableFolder(parent)
        }
        val selected = plan.selected.toMutableMap()
        val added = mutableListOf<ManagedFolder>()
        try {
            for (area in areas) {
                if (parent == null) {
                    selected.remove(area)
                    continue
                }
                val previous = folders.firstOrNull { it.area == area && it.parent == parent &&
                    runCatching { checkWritableFolder(it.checked()) }.isSuccess }
                selected[area] = previous ?: ManagedFolder(area,parent,uuid()).also { it.create(); added += it }
            }
            save(StoragePlan(folders + added,selected))
        } catch (failure: Exception) {
            added.forEach { it.removeEmpty() }
            throw failure
        }
    }
}

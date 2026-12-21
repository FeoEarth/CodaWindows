// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

internal class PluginFile(val name: String, val size: Long, val mimeType: String, val path: java.nio.file.Path, val open: () -> InputStream)

internal class PluginHandles {
    private val handles = ConcurrentHashMap<String, PluginFile>()
    private val descriptors = ConcurrentHashMap<String, JSONObject>()
    val empty get() = handles.isEmpty()
    @Synchronized fun register(file: java.io.File): String {
        val path = file.canonicalFile.toPath()
        val attr = java.nio.file.Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
        require(attr.isRegularFile && handles.size < 32)
        val type = java.nio.file.Files.probeContentType(path) ?: "application/octet-stream"
        return pluginNonce().also { id ->
            handles[id] = PluginFile(file.name, attr.size(), type, path) {
                val now = java.nio.file.Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
                require(now.fileKey() == attr.fileKey() && now.lastModifiedTime() == attr.lastModifiedTime())
                java.nio.file.Files.newInputStream(path)
            }
        }
    }

    operator fun get(handle: String) = handles[handle] ?: denyPlugin("文件授权已失效")
    fun release(handle: String) { handles.remove(handle); descriptors.remove(handle) }
    fun clear() { handles.clear(); descriptors.clear() }

    fun describe(handle: String, check: () -> Unit): JSONObject {
        val file = get(handle)
        descriptors[handle]?.let { return it }
        val hash = MessageDigest.getInstance("MD5")
        file.open().use { stream ->
            val block = ByteArray(128 * 1024)
            var total = 0L
            while (true) {
                check()
                val count = stream.read(block)
                if (count < 0) break
                total += count
                if (total > file.size) throw EOFException()
                hash.update(block, 0, count)
            }
            if (total != file.size) throw EOFException()
        }
        val info = JSONObject().put("name", file.name).put("size", file.size)
            .put("md5", Hex.lower(hash.digest())).put("extension", file.name.substringAfterLast('.', "").lowercase())
            .put("isAudio", file.mimeType.startsWith("audio/"))
        check()
        val home = System.getProperty("coda.home")?.let { java.nio.file.Path.of(it) }
        if (home != null) {
            try {
                val probe = coda.library.MediaProbe(home.resolve("bin"), home)
                val song = kotlinx.coroutines.runBlocking {
                    probe.inspect(file.path, cover = false, calculateDigest = false).song
                }
                info.put("isAudio", true).put("durationMs", song.durationMs)
                    .put("title", song.title.take(2048)).put("artist", song.artist.take(2048)).put("album", song.album.take(2048))
            } catch (e: InterruptedException) {
                throw e
            } catch (_: Exception) {
                // Opaque documents remain readable without audio metadata.
            }
        }
        check()
        descriptors[handle] = info
        return info
    }
}

internal fun PluginFile.readSlice(offset: Long, length: Long, check: () -> Unit): String {
    if (offset !in 0..size || length !in -1..(size - offset))
        throw PluginFailure("invalid-argument", "文件读取范围无效")
    val count = if (length == -1L) size - offset else length
    if (count > 8L * 1024 * 1024) throw PluginFailure("too-large", "请分段读取或使用流式上传")
    val bytes = ByteArray(count.toInt())
    open().use { stream ->
        var remaining = offset
        while (remaining > 0) {
            check()
            val skipped = stream.skip(remaining)
            if (skipped == 0L && stream.read() < 0) throw EOFException()
            remaining -= maxOf(1L, skipped)
        }
        var position = 0
        while (position < bytes.size) {
            check()
            val read = stream.read(bytes, position, bytes.size - position)
            if (read <= 0) throw EOFException()
            position += read
        }
    }
    return Base64.getEncoder().encodeToString(bytes)
}

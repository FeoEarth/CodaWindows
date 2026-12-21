// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda Android AndroidReleases.kt. Windows uses its own release channel and assets.
package coda.update

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.Path

internal class UpdateError(message: String, val status: Int? = null) : IOException(message)
internal fun ensure(condition: Boolean, message: String) {
    if (!condition) throw UpdateError(message)
}

@ConsistentCopyVisibility
internal data class Version private constructor(val name: String, val fields: List<Int>) : Comparable<Version> {
    override fun compareTo(other: Version): Int {
        for (i in fields.indices) {
            fields[i].compareTo(other.fields[i]).takeIf { it != 0 }?.let { return it }
        }
        return 0
    }
    val preview get() = fields[3] < 3

    companion object {
        private val pattern = Regex("""(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})(?:-(alpha|beta|rc)\.(0|[1-9]\d{0,8}))?""")
        fun parse(raw: String): Version? {
            val name = raw.removePrefix("v")
            val groups = pattern.matchEntire(name)?.groupValues ?: return null
            return Version(name, listOf(groups[1].toInt(), groups[2].toInt(), groups[3].toInt(),
                listOf("alpha", "beta", "rc", "").indexOf(groups[4]), groups[5].toIntOrNull() ?: 0))
        }
    }
}

internal data class Asset(val name: String, val id: Long, val size: Long, val digest: String?)
internal data class Release(val version: Version, val payload: Asset, val sums: Asset, val notes: String)
internal const val MAX_PACKAGE = 768L * 1024 * 1024
internal const val MAX_SUMS = 64L * 1024
internal fun filename(version: Version, installed: Boolean) =
    "Coda-${version.name}-windows-x64" + if (installed) "-installer.exe" else ".zip"

private val DIGEST_ATTR_PATTERN = Regex("sha256:[a-f0-9]{64}")
private val BACKUP_ROW_PATTERN = Regex("""([0-9a-f]{64})  \./(.+)""")
private val BACKUP_EXECUTABLE_EXTENSIONS = setOf("exe", "dll", "jar")
private val HEX_FORMAT = java.util.HexFormat.of()

private fun JSONObject.asset(name: String, maxSize: Long): Asset {
    val items = optJSONArray("assets") ?: throw UpdateError("发布页缺少文件列表")
    val matches = (0 until items.length()).mapNotNull { items.optJSONObject(it) }.filter { it.optString("name") == name }
    val item = matches.singleOrNull() ?: throw UpdateError("未找到唯一的 $name，无法验证此版本")
    ensure(item.optString("state") == "uploaded" && item.optLong("id") > 0 && item.optLong("size") in 1..maxSize,
        "发布文件尚未就绪或体积超限")
    val hash = if (item.isNull("digest")) null else item.getString("digest").also {
        ensure(it.matches(DIGEST_ATTR_PATTERN), "不支持该发布文件的摘要格式")
    }.substringAfter(':')
    return Asset(name, item.getLong("id"), item.getLong("size"), hash)
}

internal fun latestRelease(feed: String, current: Version, preview: Boolean, installed: Boolean): Release? {
    val entries = JSONArray(feed)
    val applicable = (0 until entries.length()).mapNotNull { index ->
        val item = entries.optJSONObject(index) ?: return@mapNotNull null
        if (item.optBoolean("draft")) return@mapNotNull null
        val version = Version.parse(item.optString("tag_name")) ?: return@mapNotNull null
        if (!preview && (version.preview || item.optBoolean("prerelease"))) return@mapNotNull null
        version to item
    }
    ensure(applicable.isNotEmpty(), "没有可访问的该通道版本，请检查仓库权限或稍后重试")
    val (version, item) = applicable.maxBy { it.first }
    if (version <= current) return null
    val payload = item.asset(filename(version, installed), MAX_PACKAGE)
    val sums = item.asset("SHA256SUMS", MAX_SUMS)
    ensure(payload.id != sums.id, "发布文件标识冲突")
    return Release(version, payload, sums, item.optString("body").take(1800).trim())
}

internal fun checksum(text: String, name: String): String {
    val row = Regex("""([A-Fa-f0-9]{64}) [ *]${Regex.escape(name)}""")
    return text.lineSequence().mapNotNull { row.matchEntire(it)?.groupValues?.get(1) }
        .singleOrNull()?.lowercase() ?: throw UpdateError("校验清单中缺少唯一的 $name")
}

internal fun transfer(input: InputStream, output: OutputStream, size: Long, expected: String, progress: (Long) -> Unit = {}) {
    ensure(size in 1..MAX_PACKAGE, "无效的文件大小")
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(256 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        ensure(total <= size, "文件超过声明大小")
        hash.update(buffer, 0, n)
        output.write(buffer, 0, n)
        progress(total)
    }
    ensure(total == size && HEX_FORMAT.formatHex(hash.digest()) == expected, "文件长度或 SHA-256 校验失败")
}

internal fun manifestHash(root: Path): String {
    val manifest = root.resolve("payload.sha256")
    ensure(Files.size(manifest) in 1..4_194_304, "备份清单大小异常")
    return HEX_FORMAT.formatHex(MessageDigest.getInstance("SHA-256")
        .digest(Files.readAllBytes(manifest)))
}

internal fun verifyBackup(root: Path, expected: String) {
    ensure(manifestHash(root) == expected, "备份清单已更改，请使用官方安装程序恢复")
    val files = mutableSetOf<String>()
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(128 * 1024)
    val rootReal = root.toRealPath()
    Files.readAllLines(root.resolve("payload.sha256")).forEach { line ->
        val fields = BACKUP_ROW_PATTERN.matchEntire(line)?.groupValues ?: throw UpdateError("无效的备份清单")
        val name = fields[2]
        val file = root.resolve(name).normalize()
        ensure(file.startsWith(root) && files.add(name) && Files.isRegularFile(file) &&
            file.toRealPath().startsWith(rootReal), "备份文件路径异常")
        Files.newInputStream(file).use { stream ->
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        ensure(HEX_FORMAT.formatHex(hash.digest()) == fields[1], "旧版文件校验失败，请使用官方安装程序恢复")
    }
    ensure("Coda.exe" in files && "runtime/bin/javaw.exe" in files && "runtime/bin/CodaVM.exe" in files, "备份不完整")
    Files.walk(root).use { tree ->
        tree.forEach { path ->
            ensure(!Files.isSymbolicLink(path), "备份含不受信任的链接")
            val rel = root.relativize(path).toString().replace('\\', '/')
            if (rel != "Uninstall.exe" && path.fileName.toString().substringAfterLast('.').lowercase() in BACKUP_EXECUTABLE_EXTENSIONS) {
                ensure(rel in files, "备份含未知程序文件")
            }
        }
    }
}

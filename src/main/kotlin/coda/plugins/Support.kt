// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.originKey
import coda.network.parseNetworkAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.HexFormat

private val deviceName = Regex("(?i)(?:CON|NUL|PRN|AUX|COM[0-9¹²³]|LPT[0-9¹²³]|CONIN[$]|CONOUT[$])")
internal fun windowsSafeName(name: String) = name.length in 1..255 && name.toByteArray().decodeToString() == name && name.last() !in ". " &&
    name.none { it.isISOControl() || it in "<>:\"/\\|?*" } && !deviceName.matches(name.substringBefore('.').trimEnd())

internal fun JSONArray?.objects() = this?.let { List(it.length(), it::getJSONObject) }.orEmpty()
internal object Hex { fun lower(bytes: ByteArray): String = HexFormat.of().formatHex(bytes) }
internal object Hashing {
    fun sha256Hex(value: String) = sha256Hex(value.toByteArray())
    fun sha256Hex(bytes: ByteArray) = Hex.lower(MessageDigest.getInstance("SHA-256").digest(bytes))
    fun md5Hex(value: String) = md5UpperHex(value.toByteArray()).lowercase()
    fun md5UpperHex(bytes: ByteArray) = Hex.lower(MessageDigest.getInstance("MD5").digest(bytes)).uppercase()
}

internal class LxDisconnected : IOException("音源进程已断开")
internal class LxRequestTimeout : IOException("音源执行超时")
internal fun Throwable.pluginCancelled() = this is InterruptedException || this is java.util.concurrent.CancellationException
internal fun Throwable.ipcFailureCode() = when (this) {
    is PluginFailure -> code
    else -> if (pluginCancelled()) "cancelled" else "runtime_lost"
}
internal fun scriptThread(task: Runnable, name: String) = Thread(task, name).apply { isDaemon = true }

internal object CustomSourceScript {
    const val MAX_SAVED = 16
    const val MAX_BYTES = 4 * 1024 * 1024
    fun decode(bytes: ByteArray) = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
}

/** Fixed, host-owned diagnostics. Never display exceptions or URLs supplied by a script. */
internal enum class LxIssue(val code: String, val description: String) {
    Empty("lx-empty", "LX 音源文件为空，请重新下载完整脚本"),
    Storage("lx-storage", "无法保存 LX 音源，请检查应用数据目录的写入权限和磁盘空间"),
    OfflineStartup("lx-offline-startup", "脚本在离线启动时未完成注册。若信任此音源，可关闭「启动时不联网」后重试"),
    Full("lx-full", "最多保存 ${CustomSourceScript.MAX_SAVED} 个 LX 音源，请移除不用的音源后再导入"),
    Duplicate("lx-duplicate", "同一份 LX 脚本已安装，请在音源列表中查看"),
    Script("lx-script", "LX 脚本执行出错，请检查文件是否完整、是否兼容 LX"),
    Incomplete("lx-incomplete", "脚本未完成 LX 初始化，请确认导入的是完整的 LX 音源脚本"),
    NoPlayback("lx-no-playback", "LX 音源未声明可用的播放接口（musicUrl）"),
    Busy("lx-busy", "LX 音源正在加载，请稍后重试"),
}
internal class LxInstallFailure(val issue: LxIssue, cause: Exception? = null) : IOException(issue.description, cause)
private val headerName = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
private val transportHeaders = setOf(
    "host", "content-length", "transfer-encoding", "accept-encoding", "connection", "upgrade",
    "proxy-authorization", "proxy-connection", "expect", "te", "trailer",
)

/** A script cannot supply pseudo-headers, change framing, or inject a host or proxy identity. */
internal fun scriptHeaderAllowed(name: String): Boolean {
    require(headerName.matches(name))
    return name.lowercase() !in transportHeaders
}
// Only user-entered package/script links can be offered as a one-off HTTP
// import. Subscription, sync and automatic update paths remain HTTPS-only.
internal fun manualImportUrl(value: String): URI = lxNetworkUrl(value).also {
    if (SourceAddresses.localName(it.host) || it.scheme == "http" &&
        (!SourceAddresses.domain(it.host) || it.rawFragment != null)) throw IOException("需要公网直链")
}

internal fun lxHttpsUrl(value: String): URI = lxNetworkUrl(value).also {
    if (it.scheme != "https" || SourceAddresses.localName(it.host)) throw IOException("音源脚本只支持公网 HTTPS 地址")
}

internal fun lxNetworkUrl(value: String): URI {
    val url = parseNetworkAddress(value.trim()) ?: throw IOException("音源网络地址无效")
    return url.toUri()
}

internal fun lxOrigin(uri: URI): String = uri.toASCIIString().toHttpUrlOrNull()?.originKey()
    ?: throw IOException("音源地址无效")

internal fun lxReadLimited(input: InputStream, max: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return output.toByteArray()
        if (output.size() + count > max) throw IOException("音源数据超过大小限制")
        output.write(buffer, 0, count)
    }
}

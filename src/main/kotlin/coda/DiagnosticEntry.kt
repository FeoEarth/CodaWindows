// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.plugins.LxRequestTimeout
import coda.plugins.LxDisconnected
import coda.plugins.LxInstallFailure
import coda.plugins.LxServiceCoolingDown
import coda.plugins.LxServiceLimit
import coda.plugins.LxServiceUnavailable
import coda.plugins.PackageReadFailure
import coda.plugins.PluginFailure
import kotlinx.coroutines.TimeoutCancellationException
import java.io.*
import java.net.*
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.time.Instant
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

internal enum class LogLevel(val label: String) {
    DEBUG("调试"), INFO("信息"), WARN("警告"), ERROR("错误"), CANCEL("取消")
}

internal fun logCategory(name: String): String = when (name.substringBefore('.')) {
    "sync", "cloud" -> "同步"
    "download" -> "下载"
    "library", "history", "file" -> "音乐库"
    "playback", "radio", "report" -> "播放"
    "plugins" -> "插件"
    "login", "account" -> "账号"
    "resolution", "lx" -> "音源"
    "artwork" -> "封面"
    "lyrics" -> "歌词"
    "update" -> "更新"
    "transfer" -> "歌单迁移"
    "settings", "hotkeys" -> "设置"
    "performance" -> "性能"
    "storage", "logs" -> "存储"
    else -> "应用"
}

private val warningWords = setOf("partial", "busy", "retry", "deferred", "missing", "corrupt",
    "fallback", "rollback", "unavailable", "throttled", "paused", "slow", "dropped", "expired")

private fun hasErrorWord(name: String): Boolean {
    var start = 0
    while (start <= name.length) {
        val dot = name.indexOf('.', start)
        val end = if (dot < 0) name.length else dot
        val hit = when (end - start) {
            5 -> name.regionMatches(start, "error", 0, 5)
            6 -> name.regionMatches(start, "failed", 0, 6)
            7 -> name.regionMatches(start, "failure", 0, 7) ||
                name.regionMatches(start, "timeout", 0, 7) ||
                name.regionMatches(start, "invalid", 0, 7) ||
                name.regionMatches(start, "unclean", 0, 7)
            8 -> name.regionMatches(start, "uncaught", 0, 8)
            else -> false
        }
        if (hit) return true
        if (dot < 0) break
        start = dot + 1
    }
    return false
}

internal fun logLevel(name: String, failure: Boolean = false): LogLevel {
    val end = name.substringAfterLast('.')
    return when {
        end == "cancelled" -> LogLevel.CANCEL
        hasErrorWord(name) -> LogLevel.ERROR
        end in warningWords -> LogLevel.WARN
        failure -> LogLevel.ERROR
        else -> LogLevel.INFO
    }
}

internal fun Throwable.isLogCancellation() =
    this is CancellationException && this !is TimeoutCancellationException || this is InterruptedException ||
        this is PluginFailure && code == "cancelled"

// Only host-defined codes can be printed. A script-provided message or details object may contain credentials.
private val pluginCodes = setOf("permission-denied", "permission", "page-lost", "browser-unavailable",
    "callback-unavailable", "callback-invalid", "session-lost", "oauth-denied", "auth-required",
    "verification-required", "captcha", "timeout", "no-stream", "not-found", "membership-required",
    "network", "invalid-response", "decrypt", "decryption", "unsupported", "runtime_lost", "script", "script-promise", "rate-limited",
    "busy", "host-error", "invalid-argument", "invalid-source") + coda.plugins.signerProblems.keys
private val packageCodes = setOf("package-kind", "package-index", "package-archive", "package-size",
    "package-identity", "package-length", "package-body", "package-hash", "http")

internal fun Throwable.diagnosticReason(): String = when (this) {
    is LxInstallFailure -> issue.code
    is LxServiceLimit -> "rate-limited"
    is LxServiceUnavailable -> "service-unavailable"
    is LxServiceCoolingDown -> if (status == 429) "rate-limited" else "service-unavailable"
    is LxDisconnected -> "runtime-lost"
    is PackageReadFailure -> code.takeIf { it in packageCodes } ?: "package"
    is PluginFailure -> code.takeIf { it in pluginCodes }?.replace('_', '-') ?: "runtime"
    is coda.core.StreamReadFailure -> problem.code
    is coda.core.RecordingUnavailable -> "no-stream"
    is coda.core.LxCatalogRequired -> "lx-catalog-required"
    is UnknownHostException -> "dns"
    is SSLException -> "tls"
    is TimeoutCancellationException, is InterruptedIOException, is LxRequestTimeout -> "timeout"
    is SocketException -> "connection"
    is AccessDeniedException, is SecurityException -> "access"
    is FileNotFoundException, is NoSuchFileException -> "missing-file"
    is EOFException -> "incomplete"
    is IOException -> "io"
    is IllegalArgumentException -> "validation"
    is IllegalStateException -> "state"
    is LinkageError -> "native"
    else -> "other"
}

internal val eventName = Regex("[a-z][a-z0-9-]*(?:\\.[a-z0-9-]+)*")
private val className = Regex("[A-Za-z_$][A-Za-z0-9_.$]{0,190}")
private val methodName = Regex("[A-Za-z_$<>][A-Za-z0-9_$<>-]{0,110}")
private val frame = Regex("""    coda\.[A-Za-z0-9_.$<>-]{1,310} \(-?\d{1,10}\)""")
private val pluginKey = Regex("[a-z0-9-]{1,64}")
private val memberKey = Regex("[a-zA-Z][a-zA-Z0-9]{0,63}")
private val secretKey = Regex("(?i)(?:bearer|password|passwd|authorization|cookie|secret|token|api-?key|[a-z0-9]{26,})")
internal fun String.safePluginKey() = pluginKey.matches(this) && !secretKey.containsMatchIn(this)
internal fun String.safeMemberKey() = memberKey.matches(this) && !secretKey.containsMatchIn(this)

private val header = Regex("""(\S{1,40})(?: \[(DEBUG|INFO|WARN|ERROR|CANCEL)] run=([a-f0-9]{12})(?: op=(\d{1,19}))?(?: item=(\d{1,4}))?(?: plugin=([a-z0-9-]{1,64}))?(?: member=([a-zA-Z][a-zA-Z0-9]{0,63}))?(?: span=(\d{1,19}))?(?: parent=(\d{1,19}))?)?  ([a-z0-9.-]{1,80})((?: \d{1,19}ms)?(?: HTTP=[1-5]\d\d)?(?: reason=[a-z-]{1,40})?(?: count=\d{1,18})?)(?:  ([A-Za-z0-9_.$]{1,191}))?""")

internal fun StringBuilder.appendFailure(error: Throwable) {
    generateSequence(error) { it.cause }.take(4).forEachIndexed { index, cause ->
        append(if (index == 0) "  " else "\n    caused by ")
        append(cause.javaClass.name.takeIf { className.matches(it) } ?: "Throwable")
        cause.stackTrace.asSequence().filter {
            it.className.startsWith("coda.") && className.matches(it.className) && methodName.matches(it.methodName)
        }.take(6).forEach { append("\n    ${it.className}.${it.methodName} (${it.lineNumber})") }
    }
}

internal data class DiagnosticOperation(val session: String, val number: Long)

internal data class DiagnosticEntry(
    val time: Instant, val session: String?, val name: String, val level: LogLevel, val raw: String,
    val operation: DiagnosticOperation?, val item: Int?,
    val pluginId: String? = null, val member: String? = null, val span: Long? = null, val parent: Long? = null,
) {
    val category = logCategory(name)
    val details get() = raw.substringBefore('\n').substringAfter("  ").substringAfter(name).trim()
    companion object {
        // Also read beta.1 / beta.2 logs. Ignore damaged or unrelated text on disk.
        fun parse(block: String): DiagnosticEntry? {
            val match = header.matchEntire(block.substringBefore('\n')) ?: return null
            val (stamp, level, run, operation, item, plugin, member, span, parent, name) = match.destructured
            val exception = match.groupValues[12]
            if (plugin.isNotEmpty() && !plugin.safePluginKey() || member.isNotEmpty() && !member.safeMemberKey()) return null
            val time = runCatching { Instant.parse(stamp) }.getOrNull() ?: return null
            if (!eventName.matches(name)) return null
            val raw = buildString {
                append(match.value)
                if (exception.isNotEmpty()) block.lineSequence().drop(1).take(36).forEach { line ->
                    if (frame.matches(line) || line.startsWith("    caused by ") &&
                        className.matches(line.removePrefix("    caused by "))) append('\n').append(line)
                }
            }
            return DiagnosticEntry(time, run.ifEmpty { null }, name,
                if (level.isEmpty()) logLevel(name, exception.isNotEmpty()) else LogLevel.valueOf(level), raw,
                operation.toLongOrNull()?.let { DiagnosticOperation(run, it) }, item.toIntOrNull(),
                plugin.ifEmpty { null }, member.ifEmpty { null }, span.toLongOrNull(), parent.toLongOrNull())
        }
    }
}

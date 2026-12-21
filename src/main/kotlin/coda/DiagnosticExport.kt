// SPDX-License-Identifier: AGPL-3.0-or-later
package coda

import coda.core.Product
import coda.system.WebRuntime
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer
import java.nio.file.*
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal enum class LogFormat(val extension: String) { ZIP("zip"), TXT("txt"), JSONL("jsonl") }

private val versionValue = Regex("[A-Za-z0-9._+()-]{1,80}")
private val osNameValue = Regex("""Windows [0-9.]+|Windows Server [0-9]+|Linux|Mac OS X""")
private fun version(value: String?) = value?.takeIf(versionValue::matches) ?: "unavailable"

private fun environment(): Map<String, String> {
    val os = System.getProperty("os.name", "")
    return linkedMapOf(
        "appVersion" to version(Product.version),
        "diagnostics.format" to "2",
        "os.name" to if (os.matches(osNameValue)) os else "other",
        "os.version" to version(System.getProperty("os.version")),
        "os.arch" to version(System.getProperty("os.arch")),
        "java.runtime.version" to version(System.getProperty("java.runtime.version")),
        "WebView2" to version(WebRuntime.version()),
    )
}

private fun environmentReport(fields: Map<String, String>?) = buildString {
    if (fields == null) {
        appendLine("日志记录已关闭，未采集环境信息。")
        return@buildString
    }
    appendLine("Coda Windows ${fields.getValue("appVersion")}")
    for ((key, value) in fields) if (key != "appVersion") appendLine("$key $value")
    append(DesktopMemory.capture().report("memory"))
    DesktopMemory.lastBackground?.let { append(it.report("lastBackground")) }
}

private class ExportSummary {
    private val levels = IntArray(LogLevel.entries.size)
    private val recent = ArrayList<String>(20)
    private val errors = mutableMapOf<String, Int>()

    fun add(row: DiagnosticEntry) {
        levels[row.level.ordinal]++
        if (row.level == LogLevel.ERROR) {
            if (recent.size < 20) recent.add(row.raw.substringBefore('\n'))
            errors[row.name] = (errors[row.name] ?: 0) + 1
        }
    }

    fun report(snapshot: LogSnapshot, filtered: Boolean) = buildString {
        fun count(level: LogLevel) = levels[level.ordinal]
        appendLine("Coda Windows · " + if (filtered) "已筛选的运行日志" else "全部运行日志")
        appendLine("导出时间 UTC  ${Instant.now()}")
        appendLine("记录 ${levels.sum()}  错误 ${count(LogLevel.ERROR)}  警告 ${count(LogLevel.WARN)}  取消 ${count(LogLevel.CANCEL)}  调试 ${count(LogLevel.DEBUG)}")
        appendLine("本次运行因排队丢弃 ${snapshot.dropped}  未能写入 ${snapshot.writeErrors}")
        appendLine("run 标识一次启动，op 标识一次操作，item 按批次内的原始顺序从 1 编号。审核耗时包含等待用户确认的时间。")
        appendLine("coda.jsonl 按最新事件在前排列。traceId 由 run 和 op 组成，spanId 与 parentId 表示调用关系。")
        if (levels.sum() == 0) appendLine("没有可导出的事件。")
        if (recent.isNotEmpty()) {
            appendLine()
            appendLine("最近的错误（UTC，最新在前）")
            recent.forEach { appendLine(it) }
            appendLine()
            appendLine("错误次数（最多 20 类）")
            errors.entries.sortedByDescending { it.value }.take(20).forEach { appendLine("${it.value}  ${it.key}") }
        }
    }
}

// The parser has already removed unrecognised lines and exception messages.
// Keep old logs readable, without inventing trace IDs for pre-tracing releases.
private fun DiagnosticEntry.json(): JSONObject {
    val result = JSONObject().put("type", "event").put("time", time.toString())
        .put("atMs", try { time.toEpochMilli() } catch (_: ArithmeticException) { null })
        .put("module", category).put("level", level.name).put("name", name)
        .put("run", session).put("item", item).put("traceId", operation?.let { "${it.session}:${it.number}" })
        .put("spanId", span).put("parentId", parent)
    if (pluginId != null || member != null) {
        result.put("plugin", JSONObject().put("id", pluginId).put("member", member))
    }
    for (field in details.split(' ')) {
        when {
            field.endsWith("ms") -> field.dropLast(2).toLongOrNull()?.let { result.put("elapsedMs", it) }
            field.startsWith("HTTP=") -> result.put("httpStatus", field.substringAfter('=').toIntOrNull())
            field.startsWith("reason=") -> result.put("reason", field.substringAfter('='))
            field.startsWith("count=") -> result.put("count", field.substringAfter('=').toLongOrNull())
        }
    }
    return result.put("detail", raw.substringAfter("  ").substringAfter(name).trim())
}

internal fun exportDiagnostics(
    to: File, snapshot: LogSnapshot, selected: List<DiagnosticEntry>?, format: LogFormat = LogFormat.ZIP,
    filtered: Boolean = selected != null,
    readFiles: (() -> Sequence<Pair<String, List<DiagnosticEntry>>>)? = null,
) {
    fun checkValid() {
        if (!snapshot.valid()) throw IOException("日志已清除，导出已取消")
    }
    checkValid()
    val fields = if (snapshot.includeEnvironment) environment() else null
    // Never write rows supplied by the UI. A filter can outlive rotation or a clear.
    val wanted = selected?.mapTo(hashSetOf()) { it.raw }
    fun files() = readFiles?.invoke() ?: snapshot.files.asSequence().map { it.toPair() }
    fun Writer.events(json: Boolean) {
        if (fields != null) {
            if (json) JSONObject(fields).put("type", "environment").write(this)
            else append(fields.entries.joinToString(" ", "# Coda type=environment ") { "${it.key}=${it.value}" })
            appendLine()
        }
        for ((_, rows) in files()) {
            checkValid()
            for (row in rows.asReversed()) {
                if (wanted != null && row.raw !in wanted) continue
                if (json) row.json().write(this) else append(row.raw)
                appendLine()
            }
        }
    }
    val target = to.toPath().toAbsolutePath()
    val temporary = Files.createTempFile(target.parent, ".coda-log-", ".tmp")
    try {
        if (format != LogFormat.ZIP) {
            Files.newBufferedWriter(temporary).use { it.events(format == LogFormat.JSONL) }
        } else {
            ZipOutputStream(Files.newOutputStream(temporary).buffered()).use { zip ->
                val writer = zip.bufferedWriter()
                fun put(name: String, body: Writer.() -> Unit) {
                    require(name.isNotBlank() && name.none { it in "/\\:" } && name != "." && name != "..")
                    zip.putNextEntry(ZipEntry(name))
                    writer.body()
                    writer.flush()
                    zip.closeEntry()
                }
                put("environment.txt") { append(environmentReport(fields)) }
                val summary = ExportSummary()
                for ((name, rows) in files()) {
                    checkValid()
                    val matches = if (wanted == null) rows else rows.filter { it.raw in wanted }
                    if (matches.isEmpty()) continue
                    for (i in matches.lastIndex downTo 0) summary.add(matches[i])
                    put(name) { matches.forEach { appendLine(it.raw) } }
                }
                put("summary.txt") { append(summary.report(snapshot, filtered)) }
                put("coda.jsonl") { events(true) }
            }
        }
        checkValid()
        try {
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        }
    } finally { Files.deleteIfExists(temporary) }
}

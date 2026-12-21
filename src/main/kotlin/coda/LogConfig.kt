// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from FeoEarth/CodaAndroid DiagnosticLog and DiagnosticsSettings.
package coda

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.*
import org.json.JSONObject

internal enum class LogMode(val label: String) {
    OFF("关闭"), ERRORS("仅异常"), STANDARD("标准"), DETAILED("详细诊断")
}

internal data class LogConfig(
    val mode: LogMode = LogMode.STANDARD,
    val previous: LogMode = LogMode.STANDARD,
    val untilMs: Long = 0,
    val retentionDays: Int = 7,
    val diskMiB: Int = 20,
    val bufferKiB: Int = 1024,
) {
    fun effective(now: Long): LogConfig = if (mode == LogMode.DETAILED && untilMs > 0 && now >= untilMs)
        copy(mode = previous, untilMs = 0) else this

    fun change(target: LogMode, minutes: Int, now: Long): LogConfig {
        val current = effective(now)
        val restore = if (current.mode == LogMode.DETAILED) current.previous else current.mode
        return copy(mode = target, previous = if (target == LogMode.DETAILED) restore else target,
            untilMs = if (target == LogMode.DETAILED && minutes > 0) now + minutes.coerceAtMost(120) * 60_000L else 0)
    }

    fun limits(days: Int, disk: Int, buffer: Int) = copy(retentionDays = days.coerceIn(1, 90),
        diskMiB = disk.coerceIn(1, 128), bufferKiB = buffer.coerceIn(64, 4096))

    fun accepts(level: LogLevel) = when (mode) {
        LogMode.OFF -> false
        LogMode.ERRORS -> level == LogLevel.ERROR
        LogMode.STANDARD -> level != LogLevel.DEBUG
        LogMode.DETAILED -> true
    }

    fun write(path: Path) {
        Files.createDirectories(path.parent)
        val tmp = Files.createTempFile(path.parent, "log-settings-", ".tmp")
        try {
            val doc = JSONObject().put("mode", mode.name).put("previous", previous.name).put("untilMs", untilMs)
                .put("days", retentionDays).put("diskMiB", diskMiB).put("bufferKiB", bufferKiB)
            Files.writeString(tmp, doc.toString())
            try { Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp, path, REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(tmp) }
    }

    companion object {
        fun read(path: Path, now: Long): LogConfig {
            if (Files.notExists(path, NOFOLLOW_LINKS)) return LogConfig()
            return runCatching {
                check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) in 1..4096)
                val obj = JSONObject(Files.readString(path))
                val previous = LogMode.valueOf(obj.getString("previous"))
                require(previous != LogMode.DETAILED)
                val until = obj.getLong("untilMs")
                require(until >= 0)
                LogConfig(LogMode.valueOf(obj.getString("mode")), previous, until)
                    .limits(obj.getInt("days"), obj.getInt("diskMiB"), obj.getInt("bufferKiB"))
                    .effective(now)
            }.getOrElse { LogConfig() }
        }
    }
}

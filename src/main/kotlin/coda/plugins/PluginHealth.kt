// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** Memory-only diagnostics. Keep host-owned event names and outcomes. Free-form JS messages,
 * stack traces, URLs, HTTP headers, call arguments and account identifiers must not enter this log. */
internal class PluginHealth(private val now: () -> Long = System::nanoTime) {
    @Volatile var diagnostics: coda.Diagnostics? = null
    private class History {
        val log = ArrayDeque<String>()
        val failures = ArrayDeque<Long>()
        var paused = false
    }
    private val records = mutableMapOf<String, History>()
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

    @Synchronized fun entries(id: String) = records[id]?.log?.toList().orEmpty()
    @Synchronized fun clear(id: String) { records[id]?.log?.clear() }
    @Synchronized fun forget(id: String) { records.remove(id) }
    @Synchronized fun paused(id: String) = records[id]?.paused == true

    @Synchronized fun event(id: String, message: String, error: Boolean = false) {
        val config = diagnostics?.config
        if (config != null && !config.accepts(if (error) coda.LogLevel.ERROR else coda.LogLevel.INFO)) return
        val history = records.getOrPut(id) { History() }
        if (history.log.size >= 100) history.log.removeFirst()
        history.log.addLast(clock.format(LocalTime.now()) + "  " + message.take(160))
    }

    @Synchronized fun terminal(id: String, code: String): Boolean {
        val reason = when (code) {
            "runtime_lost" -> "脚本进程意外退出"
            "script" -> "脚本执行异常"
            "timeout" -> "脚本响应超时"
            "script-promise" -> "脚本异步操作未处理"
            else -> return false
        }
        event(id, reason, error = true)
        val history = records.getOrPut(id) { History() }
        if (history.paused) return false
        val time = now()
        while (history.failures.isNotEmpty() && time - history.failures.first() > 60_000_000_000L)
            history.failures.removeFirst()
        history.failures.addLast(time)
        if (history.failures.size < 3) return false
        history.paused = true
        event(id, "一分钟内发生三次运行故障，已暂停。请检查插件后重新启动。")
        return true
    }

    @Synchronized fun reset(id: String) {
        records[id]?.apply { failures.clear(); paused = false }
    }
}

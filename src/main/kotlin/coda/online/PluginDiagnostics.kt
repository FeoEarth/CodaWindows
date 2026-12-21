// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.Diagnostics
import coda.diagnosticReason
import coda.measure
import coda.plugins.PackageTransfer

// The operation ID and batch ordinal link stages without recording plugin names or addresses.
internal enum class PluginStep(val key: String) {
    Subscription("subscription"), File("file"), Url("url"), Download("download"), Update("update"),
    Clipboard("clipboard"), IndexReview("catalog"), SaveIndex("save-index"), Review("review"), Activate("install"), Script("lx-install")
}

internal class PluginTrace(private val log: Diagnostics?) {
    val operationId = log?.nextOperation()

    fun transfer(item: Int? = null) = PackageTransfer { proxied, retry, status, elapsed ->
        val route = if (proxied) "proxy" else "direct"
        val event = "plugins.http.$route" + if (retry) ".retry" else ""
        log?.record(event, elapsedMs = elapsed, httpStatus = status, operation = operationId, item = item)
    }

    fun <T> step(step: PluginStep, item: Int? = null, pluginId: String? = null, action: () -> T): T {
        val prefix = "plugins." + step.key
        return log.measure(prefix, operationId, item, failureName = { "$prefix.failed." + it.diagnosticReason() }, pluginId = pluginId, action = action)
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.Diagnostics
import coda.elapsedSince
import coda.isLogCancellation
import org.json.JSONObject

/** Issued at the gateway after checking the host command table. Stays in the app process,
 * including when a host job runs on a different thread. No identifiers go on the wire. */
internal class PluginCallTrace(
    val log: Diagnostics, val operation: Long, val parent: Long, val pluginId: String, val member: String?,
) {
    fun forMember(name: String) = PluginCallTrace(log, operation, parent, pluginId, name)
    fun child(span: Long) = PluginCallTrace(log, operation, span, pluginId, member)
}

internal inline fun <T> PluginCallTrace?.stage(
    event: String, http: Boolean = false, action: (PluginCallTrace?) -> T,
): T {
    if (this == null || !log.detailed) return action(null)
    val span = log.nextOperation()
    val start = System.nanoTime()
    try {
        val result = action(child(span))
        val status = if (http) (result as? JSONObject)?.optInt("status")?.takeIf { it in 100..599 } else null
        log.record("$event.completed", elapsedMs = elapsedSince(start), httpStatus = status,
            operation = operation, pluginId = pluginId, member = member, debug = true, span = span, parent = parent)
        return result
    } catch (failure: Exception) {
        log.record(if (failure.isLogCancellation()) "$event.cancelled" else "$event.failed", failure,
            elapsedMs = elapsedSince(start), operation = operation, pluginId = pluginId, member = member,
            debug = true, span = span, parent = parent)
        throw failure
    }
}

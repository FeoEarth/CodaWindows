// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

/** Only display labels cross the interaction boundary. Never retain records, staged
 * packages, account logins or subscription URLs in a pending approval. */
internal class PackageReviewInfo(
    val manifest: PluginManifest,
    val signature: String?,
    val installing: Boolean,
    val priorVersion: String?,
    val syncModes: Map<String, SourceMode>?,
    val digest: String?,
    val previousOrigin: String?,
    val origin: String,
    val changedOrigin: Boolean,
    val conflict: String,
    val prior: PluginGrants?,
    val enabled: Boolean,
) {
    fun decide(
        enabled: Boolean,
        confirmOrigin: Boolean,
        takeover: Boolean,
        grants: () -> PluginGrants,
    ): PackageDecision {
        require(!changedOrigin || confirmOrigin) { "请先核对并确认新的插件来源" }
        if (enabled && conflict.isNotEmpty()) require(takeover) { "请确认来源冲突或选择暂不启用" }
        val reviewed = grants()
        reviewed.validate(manifest)
        return PackageDecision(reviewed, enabled)
    }
}

internal data class PackageDecision(
    val grants: PluginGrants,
    val enabled: Boolean,
)

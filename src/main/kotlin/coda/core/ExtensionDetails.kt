// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

import java.io.File

data class ExtensionIndex(val name: String, val offers: List<Offer>)

/** The ordered, package-local candidates from a single approved installation. */
data class MarkAsset(val plugin: String, val digest: String, val files: List<File>)

data class ExtensionSource(
    val name: String,
    val requires: Set<String>,
    val notice: String?,
    val glyph: String?,
    val palette: List<String>,
    val asset: MarkAsset?,
    val id: String,
    val shortName: String?,
    val names: Set<String>,
    val singleSourcePlugin: String?,
) {
    val images get() = asset?.files.orEmpty()
}

/** Only display metadata. No plugin context, login, token or unredacted origin. */
data class ExtensionDetails(
    val approved: Boolean,
    val author: String?,
    val description: String?,
    val digest: String,
    val signedBy: String?,
    val origin: String,
    val declaredPermissions: Set<String>,
    val declaredHosts: Set<String>,
    val addressGrants: List<String>,
    val loginPage: Boolean,
    val dynamicMedia: Boolean,
    val deniedFeatures: Set<String>,
    val sources: Map<String, ExtensionSource>,
    val serviceDescriptions: Map<String, String>,
    val serviceRecommendations: Map<String, String> = emptyMap(),
    val servicePresets: Map<String, String> = emptyMap(),
    val serviceIssues: Map<String, AccessIssue?> = emptyMap(),
)

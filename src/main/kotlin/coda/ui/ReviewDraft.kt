// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coda.network.originKey
import coda.online.reviewedOrigin
import coda.plugins.AddressGrant
import coda.plugins.PackageDecision
import coda.plugins.PackageReviewInfo
import coda.plugins.PluginFeatures
import coda.plugins.PluginGrants

internal val featureLabels =
    mapOf(
        "search" to "搜索",
        "playback" to "获取音频",
        "lyrics" to "歌词",
        "mutations" to "修改歌单、收藏、评论和云盘等在线内容",
        "prefetch" to "提前解析下一首（可能消耗音源额度）",
        "automatic" to "自动跨源匹配",
        "probe" to "查询可用音质（可能消耗额度）",
        "download" to "保存到下载目录",
        "reports" to "向来源上报播放记录",
        "upload" to "上传所选文件",
    )

private val onlineChanges = setOf("mutations", "upload", "reports")

/** Edits are scoped to a single sheet and never change the request or live grants. */
internal class ReviewDraft(
    val info: PackageReviewInfo,
) {
    val manifest get() = info.manifest
    private val prior = info.prior
    var confirmOrigin by mutableStateOf(false)
    val permissions =
        mutableStateMapOf<String, Boolean>().apply {
            manifest.permissions.forEach { put(it, it in (prior?.permissions ?: manifest.permissions)) }
        }
    val hosts =
        mutableStateMapOf<String, Boolean>().apply {
            manifest.hosts.forEach { put(it, prior?.hosts?.contains(it) ?: (it != "*")) }
        }
    val available = PluginFeatures.available(manifest, null)
    val features =
        mutableStateMapOf<String, Boolean>().apply {
            for (name in featureLabels.keys) {
                if (name in available || name == "mutations") {
                    put(name, name !in (prior ?: PluginGrants()).deniedFeatures)
                }
            }
        }
    var selected by mutableStateOf(true)
    val hasOnlineChanges get() = onlineChanges.any { it in features }
    val allowsOnlineChanges get() = onlineChanges.any { features[it] == true }

    // Only remove requested capabilities. Never populate absent ones or
    // enable network access while applying a preset.
    fun disableOnlineChanges() {
        for (key in onlineChanges) if (key in features) features[key] = false
    }

    var enable by mutableStateOf(info.enabled)
    var login by mutableStateOf(prior?.loginPage == true)
    var cdn by mutableStateOf(prior?.dynamicMedia == true)
    var takeover by mutableStateOf(false)
    var origins by mutableStateOf(
        prior
            ?.addresses
            .orEmpty()
            .values
            .filter { it.publicAccess == true }
            .joinToString("\n") { it.origin },
    )
    var media by mutableStateOf(
        prior
            ?.addresses
            .orEmpty()
            .values
            .filter { it.audio == true }
            .joinToString("\n") { it.origin },
    )

    // Suggestions only. Keep the two editors as the single source of truth,
    // including manual edits and invalid lines still being typed.
    val httpTargets = run {
        val targets = manifest.extensions.network
        val reserved = manifest.services.map { it.route.originKey() }.toSet()
        (targets.declared + targets.audio + targets.inferred + prior?.addresses.orEmpty().keys)
            .filter { it.startsWith("http://") && it !in targets.local && it !in reserved }
            .mapNotNull(::validOrigin).distinct()
    }

    private val httpAccess = httpTargets.intersect(manifest.extensions.network.run { declared + inferred })
    private val httpAudio = httpTargets.intersect(manifest.extensions.network.run { audio + inferred })
    private val enabledAudio get() = if (features["playback"] == true) httpAudio else emptySet()
    val httpSuggestions get() = httpAccess + enabledAudio

    fun allHttpSelected(api: Set<String>, audio: Set<String>) =
        api.containsAll(httpAccess) && audio.containsAll(enabledAudio)

    fun setAllHttp(enabled: Boolean) {
        if (permissions["net"] != true) return
        origins = changeOrigins(origins, httpAccess, enabled)
        media = changeOrigins(media, enabledAudio, enabled)
    }

    private fun validOrigin(raw: String) = try {
        reviewedOrigin(raw)
    } catch (_: IllegalArgumentException) {
        null
    }

    fun selectedOrigins(audio: Boolean) =
        (if (audio) media else origins).lineSequence().mapNotNull(::validOrigin).toSet()

    fun setHttp(origin: String, audio: Boolean, enabled: Boolean) {
        require(origin in httpTargets && (!audio || "playback" in available))
        if (audio) media = changeOrigins(media, setOf(origin), enabled)
        else origins = changeOrigins(origins, setOf(origin), enabled)
    }

    private fun changeOrigins(field: String, targets: Set<String>, enabled: Boolean): String {
        if (targets.isEmpty()) return field
        val lines = field.lines().filterNot { it.isBlank() || validOrigin(it) in targets }
        return (if (enabled) lines + targets else lines).joinToString("\n")
    }

    fun setPermission(
        name: String,
        value: Boolean,
    ) {
        if (name !in permissions) return
        permissions[name] = value
        if (!value && name in setOf("net", "ui.web")) login = false
        if (!value && name == "net") cdn = false
    }

    fun read(): PackageDecision =
        info.decide(enable, confirmOrigin, takeover) {
            val allowed = permissions.filterValues { it }.keys
            val network = "net" in allowed
            val domains = if (network) hosts.filterValues { it }.keys else emptySet()

            fun parse(field: String) =
                if (network) {
                    field
                        .lineSequence()
                        .filter(String::isNotBlank)
                        .map(::reviewedOrigin)
                        .toSet()
                } else {
                    emptySet()
                }
            val api = parse(origins)
            val audio = parse(media)
            val addresses =
                (api + audio).associateWith { address ->
                    AddressGrant(
                        address,
                        publicAccess = true.takeIf { address in api },
                        cleartext = true.takeIf { address.startsWith("http://") },
                        audio = true.takeIf { address in audio },
                    )
                }
            val hidden = (PluginGrants().deniedFeatures + prior?.deniedFeatures.orEmpty()) - features.keys
            val denied = hidden + features.filterValues { !it }.keys
            PluginGrants(
                allowed,
                domains,
                addresses,
                denied,
                network && "ui.web" in allowed && login,
                network && "playback" !in denied && cdn,
            )
        }
}

internal fun reviewedChoices(
    pages: List<ReviewDraft>,
    focus: (Int) -> Unit,
): Map<String, PackageDecision> {
    val choices = linkedMapOf<String, PackageDecision>()
    val sources = mutableSetOf<String>()
    pages.forEachIndexed { index, page ->
        if (!page.selected) return@forEachIndexed
        try {
            val decision = page.read()
            if (decision.enabled) {
                require(page.manifest.sources.all { sources.add(it.id) }) {
                    "多个插件声明了相同的来源，请仅启用其中一个"
                }
            }
            choices[page.manifest.id] = decision
        } catch (problem: IllegalArgumentException) {
            focus(index)
            throw problem
        }
    }
    require(choices.isNotEmpty()) { "请至少选择一个插件" }
    return choices
}

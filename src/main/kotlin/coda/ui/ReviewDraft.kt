// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.ui

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coda.core.AccessIssue
import coda.network.originKey
import coda.online.reviewedOrigin
import coda.plugins.AddressGrant
import coda.plugins.HttpMode
import coda.plugins.PackageDecision
import coda.plugins.PackageReviewInfo
import coda.plugins.PluginFeatures
import coda.plugins.PluginGrants
import coda.plugins.refusals
import coda.plugins.withDeclaredNetwork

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
    defaults: Set<ImportDefault> = ImportDefault.standard,
) {
    val manifest get() = info.manifest
    private val prior = info.prior
    val firstInstall = info.installing && prior == null && info.priorVersion == null && info.syncModes == null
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

    // Presentation only. Never grant a permission or invent a missing feature.
    fun guidedFeatures(guide: AccessIssue?) = when (guide) {
        AccessIssue.Playback -> listOf("playback")
        AccessIssue.Download -> listOf("download", "playback")
        AccessIssue.Probe -> listOf("probe")
        AccessIssue.Search -> listOf("search")
        AccessIssue.Automatic -> listOf("automatic", "probe")
        AccessIssue.Catalog -> listOf("search", "automatic")
        else -> emptyList()
    }.filter { it in available && it in features }

    // Only remove requested capabilities. Never populate absent ones or
    // enable network access while applying a preset.
    fun disableOnlineChanges() {
        for (key in onlineChanges) if (key in features) features[key] = false
    }

    var enable by mutableStateOf(info.enabled)
    var login by mutableStateOf(prior?.loginPage == true)
    var cdn by mutableStateOf(prior?.dynamicMedia == true)
    var httpMode by mutableStateOf(when {
        "net" !in permissions -> HttpMode.Blocked
        firstInstall -> defaults.httpMode(lx = false)
        else -> prior?.httpMode ?: HttpMode.Blocked
    })
    var resetHttpDenials by mutableStateOf(false)
    var forgetHttp by mutableStateOf(emptySet<String>())
    var takeover by mutableStateOf(false)
    val canLogin = "net" in permissions && "ui.web" in permissions && manifest.sources.any { "auth@1" in it.requires }
    val canUseMedia = "net" in permissions && "playback" in available
    var origins by mutableStateOf(
        prior
            ?.addresses
            .orEmpty()
            .values
            .filter { it.publicAccess == true && it.cleartext != false }
            .joinToString("\n") { it.origin },
    )
    var media by mutableStateOf(
        prior
            ?.addresses
            .orEmpty()
            .values
            .filter { it.audio == true && it.publicAccess != false && it.localIp == null && it.cleartext != false }
            .joinToString("\n") { it.origin },
    )

    // Suggestions only. Keep the two editors as the single source of truth,
    // including manual edits and invalid lines still being typed.
    val httpTargets = run {
        val targets = manifest.extensions.network
        val reserved = manifest.services.flatMap { service ->
            listOfNotNull(service.route.originKey(),service.preset?.let { coda.network.networkOrigin(it)?.originKey() })
        }.toSet()
        val refused = prior?.addresses.orEmpty().refusals().keys
        (targets.declared + targets.audio + targets.inferred + prior?.addresses.orEmpty().keys)
            .filter { it.startsWith("http://") && it !in targets.local && it !in reserved && it !in refused }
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

    // Match Android's explicit public declarations. Do not copy another
    // plugin's hosts, infer HTTP consent from source code or lift a refusal.
    private val refusals = prior?.addresses.orEmpty().refusals()
    val deniedHttp = refusals.filter { (origin, rule) -> origin.startsWith("http://") &&
        rule.publicAccess == false && prior?.addresses?.get(origin)?.localIp == null &&
        validOrigin(origin) != null }.keys
    private val declared by lazy {
        PluginGrants(addresses = refusals).withDeclaredNetwork(manifest)
    }
    private val publicTargets by lazy {
        declared.addresses.filter { (origin, grant) ->
            validOrigin(origin) != null && grant.publicAccess != false && grant.cleartext != false &&
                (grant.publicAccess == true || grant.audio == true)
        }
    }
    val publicNetwork get() = declared.hosts + publicTargets.keys

    val declaredSelected get() = "net" !in permissions || permissions["net"] == true &&
        declared.hosts.all { hosts[it] == true } && publicTargets.all { (address, grant) ->
            (grant.publicAccess != true || address in selectedApi) &&
                (grant.audio != true || features["playback"] != true || address in selectedAudio)
        }
    val requestedSelected get() = permissions.values.all { it } && available.all { features[it] == true } &&
        (!canLogin || login) && (!canUseMedia || cdn) && declaredSelected

    init {
        if (firstInstall) {
            for ((feature, option) in mapOf("automatic" to ImportDefault.Automatic,
                "prefetch" to ImportDefault.Prefetch, "probe" to ImportDefault.Probe)) {
                if (feature in available) features[feature] = option in defaults
            }
            // The entry script may contain a login hint. It cannot opt itself in.
            login = canLogin && ImportDefault.LoginPage in defaults &&
                manifest.toJson().optJSONObject("android")?.opt("interactiveLogin") == true
            cdn = canUseMedia && ImportDefault.AudioCdn in defaults
            val https = ImportDefault.DeclaredHttps in defaults
            manifest.hosts.forEach { hosts[it] = https && it in declared.hosts }
            if (https) addDeclaredTargets(publicTargets.filterKeys { it.startsWith("https://") })
        }
    }

    fun allowDeclaredNetwork() {
        if ("net" !in permissions) return
        setPermission("net", true)
        declared.hosts.forEach { hosts[it] = true }
        addDeclaredTargets(publicTargets)
    }

    private fun addDeclaredTargets(targets: Map<String, AddressGrant>) {
        if (httpMode == HttpMode.Blocked && targets.keys.any { it.startsWith("http://") }) httpMode = HttpMode.Ask
        val api = targets.filterValues { it.publicAccess == true }.keys
        val audio = targets.filterValues { it.audio == true }.keys
        origins = changeOrigins(origins, api, true)
        if (features["playback"] == true) media = changeOrigins(media, audio, true)
    }

    fun allowRequested() {
        manifest.permissions.forEach { setPermission(it, true) }
        available.forEach { key -> if (key in features) features[key] = true }
        login = canLogin
        cdn = canUseMedia
        allowDeclaredNetwork()
    }

    private val selectedApi by derivedStateOf { origins.lineSequence().mapNotNull(::validOrigin).toSet() }
    private val selectedAudio by derivedStateOf { media.lineSequence().mapNotNull(::validOrigin).toSet() }

    fun selectedOrigins(audio: Boolean) = if (audio) selectedAudio else selectedApi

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
        if (!value && name == "net") {
            cdn = false
            httpMode = HttpMode.Blocked
        }
    }

    fun read(): PackageDecision =
        info.decide(enable, confirmOrigin, takeover) {
            val allowed = permissions.filterValues { it }.keys
            val network = "net" in allowed
            val http = if (network) httpMode else HttpMode.Blocked
            val domains = if (network) hosts.filterValues { it }.keys else emptySet()

            fun parse(field: String) =
                if (network) {
                    field
                        .lineSequence()
                        .filter(String::isNotBlank)
                        .map(::reviewedOrigin)
                        .filter { http != HttpMode.Blocked || !it.startsWith("http://") }
                        .toSet()
                } else {
                    emptySet()
                }
            val api = parse(origins)
            val audio = parse(media)
            val retained = refusals - if (resetHttpDenials) deniedHttp else deniedHttp.intersect(forgetHttp)
            val addresses =
                retained + (api + audio).associateWith { address ->
                    val denied = retained[address]
                    require(denied?.publicAccess != false && denied?.cleartext != false &&
                        (address !in audio || denied?.audio != false)) { "该地址有拒绝记录，请核对网络权限" }
                    AddressGrant(
                        address,
                        publicAccess = true.takeIf { address in api },
                        cleartext = true.takeIf { address.startsWith("http://") },
                        audio = true.takeIf { address in audio } ?: denied?.audio,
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
                http,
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
            if (page.info.installing && decision.enabled) {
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

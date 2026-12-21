// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.coversHost
internal fun PluginRecord.reviewedBinding(spec: ServiceSpec) =
    services[spec.id]?.takeIf { it.spec == spec && it.digest == digest }

internal fun PluginRecord.serviceDescription(spec: ServiceSpec): String = buildString {
    reviewedBinding(spec)?.let { binding ->
        val current = active(spec.source)
        val guest = if (binding.anonymous) "已授权" else "未授权"
        val account = when (current) {
            null -> "未选择"
            in binding.accounts -> "已授权"
            else -> "未授权"
        }
        append("游客 $guest · 当前账号 $account\n")
        val credential = when {
            binding.token != null -> "自定义令牌"
            spec.canUseBundledToken(binding.endpoint) -> "校验插件随附令牌"
            else -> "无令牌"
        }
        append("服务地址  ${binding.endpoint} · $credential\n")
    }
    append(spec.description)
}

internal fun PluginRecord.reviewService(
    spec: ServiceSpec, endpoint: String, token: String?, clearToken: Boolean,
    anonymous: Boolean, accounts: Set<String>,
): ServiceBinding {
    require(approved && spec in manifest.services) { "请重新确认服务" }
    val address = requireNotNull(signerEndpoint(endpoint)) { "请填写完整的公网 HTTPS 地址" }.toString()
    val same = reviewedBinding(spec)?.takeIf { it.endpoint == address }
    require(!clearToken || token.isNullOrBlank())
    val replacement = if (clearToken) null else token?.let(::serviceToken)
    val secret = when {
        clearToken -> null
        replacement == null || replacement == same?.token?.value -> same?.token
        else -> PluginSecret(replacement)
    }
    val added = accounts - same?.accounts.orEmpty()
    val extending = added.isNotEmpty() || anonymous && same?.anonymous != true
    if (same != null && same.challenges.state.value.isNotEmpty()) {
        val restoring = same.token != null && spec.canUseBundledToken(address) && !extending
        require(!clearToken || restoring || !anonymous && accounts.isEmpty()) { "清除令牌前请先关闭服务授权" }
        if (extending || replacement != null) {
            require(replacement != null && replacement != same.token?.value) { "请更换服务令牌或核对服务地址" }
        }
    }
    val next = if (same != null && secret === same.token) same.withConsent(anonymous, accounts)
        else ServiceBinding(spec, digest, address, secret, anonymous, accounts.toSet())
    if (extending) {
        require(owns(spec.source)) { "请先启用来源" }
        checkServiceNetwork(next)
        require(added.all { it == active(spec.source) && login(spec.source, it) != null }) {
            "当前账号已更换，请重新确认"
        }
    }
    return next
}

/** Accept a pasted bearer value or a raw token. Never concatenate two schemes or accept folded headers. */
internal fun serviceToken(raw: String): String {
    require(raw.none(Char::isISOControl)) { "服务令牌格式无效" }
    val text = raw.trim()
    val token = if (text.startsWith("Bearer ", ignoreCase = true)) text.drop(7).trimStart() else text
    require(token.length in 1..4096 && !token.equals("Bearer", ignoreCase = true) &&
        token.all { it.code in 33..126 }) { "服务令牌格式无效" }
    return token
}

internal fun PluginRecord.allowsHost(host: String) = manifest.allowsHost(host) && grants.hosts.coversHost(host)

/** The reviewed signer and the API it signs for are distinct. Neither can inherit LAN grants.
 * The API must still be declared. Only the signer has its own, separately reviewed endpoint. */
internal fun PluginRecord.allowsService(binding: ServiceBinding): Boolean {
    val api = binding.spec.target
    val endpoint = signerEndpoint(binding.endpoint) ?: return false
    return "net" in grants.permissions && allowsHost(api.host) && api.isHttps && listOf(api, endpoint).none { url ->
        val rule = grants.addresses.entry(url)
        rule?.publicAccess == false || rule?.localIp != null || SourceAddresses.localName(url.host)
    }
}

internal fun PluginRecord.checkServiceNetwork(binding: ServiceBinding) {
    if (!allowsService(binding)) denyPlugin("签名服务或目标平台的网络地址授权不足")
    PluginNetworkPolicy.url(binding.spec.target.toString(), ::allowsHost, grants.hosts)
}

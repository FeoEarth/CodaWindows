// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** One immutable destination and credential per binding. A real 401 blocks the
 * challenged scope for its lifetime. A new destination, token or installation
 * gets fresh admissions. No signature, payload, endpoint or credential is cached. */
internal class SignerChallenges {
    private val pending = MutableStateFlow<Map<String?, Boolean>>(emptyMap())
    val state = pending.asStateFlow()

    // Only during construction of a replacement binding, never share an in-flight lock.
    fun inherit(previous: SignerChallenges, accounts: Set<String>) {
        pending.value = previous.state.value.filterKeys { it == null || it in accounts }
    }

    private class Admission {
        val first = ReentrantLock()
        @Volatile var accepted = false
    }
    private val scopes = mutableMapOf<String?, Admission>()

    // An initial search fans out into several different signed POSTs. Wait for the first
    // real response in an unconfirmed scope. Never share a signature between payloads.
    fun <T> attempt(
        account: String?, authenticated: Boolean, checkActive: () -> Unit, timeoutMs: Long = 20_000, send: () -> T,
    ): T {
        checkActive()
        val admission = synchronized(scopes) { scopes.getOrPut(account) { Admission() } }
        if (!admission.accepted) {
            if (!admission.first.tryLock(timeoutMs, TimeUnit.MILLISECONDS))
                throw PluginFailure("timeout", "等待签名服务授权超时")
            try {
                checkActive()
                if (!admission.accepted) return exchange(admission, account, authenticated, checkActive, send)
            } finally {
                admission.first.unlock()
            }
        }
        return exchange(admission, account, authenticated, checkActive, send)
    }

    private fun <T> exchange(
        admission: Admission, account: String?, authenticated: Boolean, checkActive: () -> Unit, send: () -> T,
    ): T {
        val challenge = pending.value[account]
        if (challenge != null && (challenge || !authenticated)) PluginSignerRoute.checkStatus(401, challenge)
        val result = try {
            send()
        } catch (failure: PluginFailure) {
            if (failure.code == "signer-token-required" || failure.code == "signer-token-rejected") {
                checkActive()
                // After admission, a late tokenless 401 must not downgrade a credential rejection.
                pending.update { if (it[account] == true) it else it + (account to authenticated) }
                admission.accepted = false
            }
            throw failure
        }
        checkActive()
        // A formerly tokenless scope can be upgraded by a verified bundled credential.
        // A successful concurrent call must not erase a rejection of that credential.
        if (challenge == false && authenticated) pending.update { if (it[account] == false) it - account else it }
        admission.accepted = account !in pending.value
        return result
    }
}

/** The original route is only a dispatch key. Construct a fresh request after authorization. */
internal object PluginSignerRoute {
    fun exchange(
        access: PluginAccess, spec: ServiceSpec, options: JSONObject, payload: ByteArray, timeout: Long,
        send: (Request, Long) -> JSONObject,
    ): JSONObject {
        val (binding, account) = authorize(access, spec, options, payload)
        val credential = credential(binding, options)
        // Also distinguish local suppression from the HTTP status of an actual exchange.
        val started = System.nanoTime()
        return binding.challenges.attempt(account, credential != null, access::check, timeout) {
            val remaining = timeout - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            if (remaining <= 0) throw PluginFailure("timeout", "签名服务授权超时")
            val outbound = request(binding, payload, credential)
            send(outbound, remaining)
        }
    }

    fun prepare(access: PluginAccess, spec: ServiceSpec, options: JSONObject, payload: ByteArray): Request {
        val binding = authorize(access, spec, options, payload).first
        return request(binding, payload, credential(binding, options))
    }

    private fun credential(binding: ServiceBinding, options: JSONObject) =
        binding.token ?: SigningRecommendations.local.bundledCredential(binding.spec, binding.endpoint,
            options.getJSONObject("headers").opt("Authorization"))

    private fun authorize(
        access: PluginAccess, spec: ServiceSpec, options: JSONObject, payload: ByteArray,
    ): Pair<ServiceBinding, String?> {
        access.requirePermission("net")
        if (options.opt("url") != spec.route.toString() || options.opt("method") != "POST" ||
            options.opt("cookies") != false || options.opt("redirect") != "manual" ||
            payload.size !in 1..1_048_576) deny()
        val outer = options.optJSONObject("headers") ?: deny()
        if (outer.opt("Content-Type") != "application/json" || outer.length() != (if (outer.has("Authorization")) 2 else 1))
            deny()
        val needsAccount = try {
            when (spec.protocol) {
                "sodam@1" -> SodaMContract.validate(spec.target, payload, access.credentials).also {
                    if (it && access.credentials["userid"] != access.account) deny()
                }
                "http-signature@1" -> HttpSignatureContract.validate(spec, payload, access.credentials)
                else -> deny()
            }
        } catch (_: Exception) { deny() }
        return access.service(spec, needsAccount) to if (needsAccount) access.account else null
    }

    private fun request(binding: ServiceBinding, payload: ByteArray, credential: PluginSecret?): Request {
        val url = signerEndpoint(binding.endpoint) ?: deny()
        return Request.Builder().url(url).post(payload.toRequestBody("application/json".toMediaType()))
            .apply { credential?.let { header("Authorization", "Bearer ${it.value}") } }.build()
    }

    // The two 401 codes describe our own outbound header, not a server diagnosis.
    fun checkStatus(status: Int, authenticated: Boolean = false) {
        when (status) {
            in 200..299 -> return
            401 -> signerFailure(if (authenticated) "signer-token-rejected" else "signer-token-required")
            403 -> signerFailure("signer-forbidden")
            429 -> throw PluginFailure("rate-limited", "签名服务请求过于频繁")
            in 500..599 -> signerFailure("signer-unavailable")
            else -> signerFailure("signer-protocol")
        }
    }

    fun result(spec: ServiceSpec, raw: ByteArray, request: Request): ByteArray {
        val result = when (spec.protocol) {
            "sodam@1" -> SodaMContract.result(raw)
            "http-signature@1" -> HttpSignatureContract.result(raw)
            else -> deny()
        }
        val token = request.header("Authorization")?.removePrefix("Bearer ") ?: return result
        val fields = JSONObject(result.decodeToString())
        if (fields.keys().asSequence().any {
                val value = fields.getString(it)
                value == token || value.contains("Bearer $token") || token.length >= 8 && value.contains(token)
            }) signerFailure("signer-protocol")
        return result
    }

    private fun deny(): Nothing = signerFailure("signer-protocol")
}

private const val signerSettings = "设置 → 插件 → 插件详情 → 签名服务"

internal val signerProblems = mapOf(
    "signer" to "签名请求未完成，请检查「$signerSettings」",
    "signer-failed" to "签名服务请求失败",
    "signer-config" to "尚未配置签名服务，请到「$signerSettings」选择服务并授权",
    "signer-account" to "当前账号未授权签名，请到「$signerSettings」核对服务后勾选当前账号",
    "signer-permission" to "游客签名未授权，请到「$signerSettings」核对服务后勾选「允许游客请求」",
    "signer-token-required" to "签名服务返回 401（未附令牌），请到「$signerSettings」核对地址与令牌",
    "signer-token-rejected" to "签名服务返回 401（已附令牌），请到「$signerSettings」核对地址与令牌",
    "signer-forbidden" to "签名服务拒绝访问，请检查服务权限",
    "signer-protocol" to "签名请求或响应与约定的协议不符",
    "signer-unavailable" to "签名服务暂时不可用，请稍后重试",
)

internal fun signerFailure(code: String): Nothing = throw PluginFailure(code, signerProblems.getValue(code))

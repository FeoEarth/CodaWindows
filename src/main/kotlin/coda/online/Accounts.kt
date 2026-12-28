// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.online

import coda.measure
import coda.core.*
import coda.plugins.PluginFailure
import coda.plugins.loginRateLimited
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.*
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO

/** A challenge belongs to one source, account selection and install revision. */
internal class LoginChallenge(val owner: Triple<String,Long,String>, val operation: Long? = null) {
    @Volatile var qr: String? = null
    @Volatile var receipt: SmsReceipt? = null
        private set
    @Volatile var sending = false

    fun matches(phone: String, country: String) = receipt?.let { it.phone == phone && it.country == country } == true
    fun sent(phone: String, country: String, until: Long = Long.MAX_VALUE) { receipt = SmsReceipt(phone, country, until) }
    fun forgetRecipient() { receipt = null }
    fun requireRecipient(phone: String, country: String) {
        check(!sending && matches(phone, country)) { "号码或区号已更改，请重新获取验证码" }
    }
}

// PluginHost.endLogin closes by source, not challenge. Hold the same source's
// lock until teardown finishes, including the plugin's asynchronous cancellation.
// Never hold this lock while awaiting a web login or QR confirmation.
internal class SourceLogins(private val cleanup: suspend (String, LoginChallenge) -> Unit) {
    private val pending = ConcurrentHashMap<String, LoginChallenge>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private fun lock(source: String) = locks.computeIfAbsent(source) { Mutex() }

    operator fun get(source: String) = pending[source]

    suspend fun begin(source: String, operation: Long? = null, owner: () -> Triple<String,Long,String>) = lock(source).withLock {
        replace(source, operation, owner)
    }

    suspend fun beginSms(
        source: String, phone: String, country: String, operation: Long?,
        remaining: () -> Int, owner: () -> Triple<String,Long,String>,
    ) = lock(source).withLock {
        val current = pending[source]
        check(current?.sending != true) { "正在发送验证码" }
        check(remaining() == 0) { "请稍后重新获取验证码" }
        val challenge = current?.takeIf { it.matches(phone, country) && it.owner == owner() }
            ?: replace(source, operation, owner)
        challenge.also { it.sending = true }
    }

    private suspend fun replace(source: String, operation: Long?, owner: () -> Triple<String,Long,String>): LoginChallenge {
        pending.remove(source)?.let { it.forgetRecipient(); cleanup(source, it) }
        currentCoroutineContext().ensureActive()
        return LoginChallenge(owner(), operation).also { pending[source] = it }
    }

    suspend fun cancel(source: String, challenge: LoginChallenge, expiredAt: Long? = null) = withContext(NonCancellable) {
        lock(source).withLock {
            // Resend can reuse the same worker. An older timer must not close a newer session.
            if (expiredAt != null && (challenge.sending || challenge.receipt?.until != expiredAt)) return@withLock
            if (pending.remove(source, challenge)) {
                challenge.forgetRecipient()
                cleanup(source, challenge)
            }
        }
    }

    suspend fun complete(source: String, challenge: LoginChallenge, saveAndClose: () -> Unit) = lock(source).withLock {
        check(pending[source] === challenge) { "登录会话已失效" }
        saveAndClose()
        pending.remove(source, challenge)
        challenge.forgetRecipient()
    }
}

internal class Accounts(
    private val gate: Gateway, private val scope: CoroutineScope? = null,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
) : SignIn {
    private val pending = SourceLogins(::cleanup)
    private val refreshAt = ConcurrentHashMap<String,Long>()
    // One deadline per source, including across dialog reopen. No phone numbers here.
    private val smsUntil = ConcurrentHashMap<String, Long>()

    private suspend fun begin(source: String) = pending.begin(source, gate.log?.nextOperation()) { gate.snapshot(source) }
    private fun checkActive(source: String, challenge: LoginChallenge) {
        check(pending[source] === challenge && gate.snapshot(source) == challenge.owner) { "登录会话已失效" }
    }
    override suspend fun qr(source: String, channel: String?): Qr {
        val challenge = begin(source)
        val result = if (channel == null) gate.call(source,"createQr",login = true, operation = challenge.operation)
            else gate.call(source,"createQr",channel, login = true, operation = challenge.operation)
        val row = result as JSONObject
        checkActive(source, challenge)
        val key = row.getString("key").also { require(it.isNotBlank()); challenge.qr = it }
        val png = row.text("imageBase64")?.let {
            require(it.length <= 2_000_000)
            val bytes = Base64.getDecoder().decode(it.substringAfter(','))
            ImageIO.createImageInputStream(bytes.inputStream()).use { input ->
                val decoder = ImageIO.getImageReaders(input).next()
                try {
                    decoder.input = input
                    require(decoder.getWidth(0) in 1..2048 && decoder.getHeight(0) in 1..2048)
                } finally { decoder.dispose() }
            }
            bytes
        } ?: encode(row.getString("url"))
        return Qr(key, png, row.text("prompt") ?: "请使用手机扫码")
    }
    private fun encode(url: String): ByteArray {
        require(url.length in 1..4096)
        val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 360, 360)
        val image = BufferedImage(matrix.width, matrix.height, BufferedImage.TYPE_BYTE_BINARY)
        for (x in 0 until matrix.width) for (y in 0 until matrix.height) image.setRGB(x, y, if (matrix[x,y]) 0 else -1)
        return ByteArrayOutputStream().use { ImageIO.write(image,"png",it); it.toByteArray() }
    }
    override suspend fun poll(source: String, key: String): String {
        val challenge = pending[source]?.takeIf { it.qr == key } ?: return "expired"
        checkActive(source, challenge)
        val row = gate.call(source,"checkLogin",key, login = true, operation = challenge.operation) as JSONObject
        checkActive(source, challenge)
        val status = row.text("status")
        if (gate.log?.detailed == true) {
            val event = when (status) {
                "confirmed" -> "login.qr.confirmed"
                "scanned" -> "login.qr.scanned"
                "expired" -> "login.qr.expired"
                "error" -> "login.qr.error"
                "waiting" -> "login.qr.waiting"
                else -> "login.qr.pending"
            }
            gate.log.record(event, operation = challenge.operation, pluginId = pluginId(challenge), debug = true)
        }
        return when (status) {
            "confirmed" -> { confirmed(source, challenge, row); "confirmed" }
            "scanned" -> "scanned"
            "expired", "error" -> { pending.cancel(source, challenge); row.getString("status") }
            else -> "waiting"
        }
    }

    private fun sms(phone: String, country: String) = JSONObject().apply {
        require(validSmsNumber(country, phone)) { "请检查号码与区号" }
        put("phone", phone); put("countryCode", country)
    }
    override fun pendingSms(source: String): SmsReceipt? {
        val current = pending[source] ?: return null
        val receipt = current.receipt ?: return null
        if (current.sending || elapsedMs() >= receipt.until) return null
        return receipt.takeIf { runCatching { gate.snapshot(source) }.getOrNull() == current.owner }
    }
    override fun smsRetrySeconds(source: String): Int {
        val until = smsUntil[source] ?: return 0
        return ((until - elapsedMs() + 999) / 1000).coerceIn(0, 3600).toInt()
    }
    private fun cooldown(source: String, seconds: Int?) {
        val wait = seconds?.takeIf { it > 0 }?.coerceAtMost(3600) ?: 60
        smsUntil[source] = elapsedMs() + wait * 1000L
    }
    override suspend fun sendSms(source: String, phone: String, country: String) {
        val request = sms(phone, country)
        val challenge = pending.beginSms(source, phone, country, gate.log?.nextOperation(),
            { smsRetrySeconds(source) }) { gate.snapshot(source) }
        try {
            val reply = gate.call(source, "sendSmsCode", request, login = true, operation = challenge.operation)
            checkActive(source, challenge)
            if (reply == false) throw PluginFailure("rejected", "平台未接受发码请求")
            cooldown(source, (reply as? JSONObject)?.optInt("resendSeconds"))
            val lifetime = maxOf(300_000L, smsRetrySeconds(source) * 1000L)
            val until = elapsedMs() + lifetime
            challenge.sent(phone, country, until)
            scheduleExpiry(source, until, lifetime)
        } catch (e: Exception) {
            if (e is PluginFailure && e.loginRateLimited())
                cooldown(source, (e.details as? JSONObject)?.optInt("retryAfter"))
            pending.cancel(source, challenge)
            throw e
        } finally { challenge.sending = false }
    }
    // Keep only the deadline and source in the timer, never the recipient or login worker.
    private fun scheduleExpiry(source: String, until: Long, lifetime: Long) {
        scope?.launch {
            delay(lifetime)
            val current = pending[source] ?: return@launch
            if (elapsedMs() >= until) pending.cancel(source, current, until)
        }
    }
    override suspend fun smsLogin(source: String, phone: String, country: String, code: String) {
        val challenge = pending[source] ?: error("请先获取验证码")
        checkActive(source, challenge)
        check(pendingSms(source) != null) { "验证码会话已失效，请重新获取" }
        challenge.requireRecipient(phone, country)
        confirmed(source, challenge, gate.call(source,"smsLogin",sms(phone,country).put("code",code), login = true, operation = challenge.operation))
    }
    override suspend fun webLogin(source: String) {
        val challenge = begin(source)
        try { confirmed(source, challenge, gate.call(source, "webLogin", login = true, operation = challenge.operation)) }
        finally { pending.cancel(source, challenge) }
    }
    private fun pluginId(challenge: LoginChallenge) =
        gate.host.list().firstOrNull { it.installation == challenge.owner.first }?.id

    private suspend fun confirmed(source: String, challenge: LoginChallenge, result: Any?) {
        val span = gate.log?.nextOperation()
        val plugin = pluginId(challenge)
        gate.log.measure("login.confirm", challenge.operation, pluginId = plugin, span = span) {
            confirmAndSave(source, challenge, result, plugin, span)
        }
    }

    private suspend fun confirmAndSave(
        source: String, challenge: LoginChallenge, result: Any?, plugin: String?, span: Long?,
    ) {
        checkActive(source, challenge)
        val row = result as? JSONObject ?: error("无效的登录响应")
        val credentials = row.getJSONObject("credentials")
        require(!credentials.isEmpty && credentials.keySet().all { credentials.opt(it) is String }) { "登录凭据无效" }
        val inline = row.optJSONObject("profile")
        val confirmedIds = listOfNotNull(inline?.text("userId"),row.text("userId"),
            credentials.text("userId","userid","user_id")).distinct()
        require(confirmedIds.size <= 1) { "账号资料与登录身份不符" }
        val confirmed = confirmedIds.singleOrNull()
        val profile = if ("getProfile" in gate.source(source).members) try {
            gate.call(source,"getProfile",credentials, login = true, operation = challenge.operation, parent = span) as? JSONObject
        } catch (e: coda.plugins.PluginFailure) {
            if (confirmed == null || e.code !in setOf("network","timeout","rate-limited","invalid-response")) throw e
            null
        } else null
        val fetched = profile?.text("userId")
        require(confirmed == null || fetched == null || confirmed == fetched) { "账号资料与登录身份不符" }
        val uid = confirmed ?: fetched ?: credentials.text("uid","uin") ?: error("未获得可验证的账号标识")
        val nickname = profile?.text("nickname") ?: inline?.text("nickname") ?: row.text("nickname") ?: uid
        withContext(Dispatchers.IO) {
            pending.complete(source, challenge) {
                synchronized(gate.host) {
                    checkActive(source, challenge)
                    gate.log.measure("login.save", challenge.operation, pluginId = plugin, parent = span) {
                        gate.host.saveLogin(source, uid, nickname,
                            profile?.text("avatarUrl") ?: inline?.text("avatarUrl") ?: row.text("avatarUrl"), credentials.toString())
                    }
                }
                gate.host.endLogin(source)
            }
            gate.changed(listOf(source))
        }
    }
    override suspend fun cancelLogin(source: String, key: String?) {
        val current = pending[source]?.takeIf { key == null || key == it.qr } ?: return
        pending.cancel(source, current)
        gate.log?.record("login.challenge.cancelled", operation = current.operation, pluginId = pluginId(current))
    }
    private suspend fun cleanup(source: String, current: LoginChallenge) {
        withContext(NonCancellable + Dispatchers.IO) {
            try {
                if (current.owner == gate.snapshot(source)) withTimeoutOrNull(1500) {
                    val members = gate.source(source).members
                    if (current.qr != null && "cancelQr" in members) gate.call(source,"cancelQr",current.qr,login = true, operation = current.operation)
                    else if ("cancelLogin" in members) gate.call(source,"cancelLogin",login = true, operation = current.operation)
                }
            } catch (_: Exception) { /* plugin may already be gone */ }
            finally { gate.host.endLogin(source) }
        }
    }
    override suspend fun select(source: String, account: String?) = withContext(Dispatchers.IO) {
        cancelLogin(source)
        synchronized(gate.host) {
            if (account != null) {
                val login = requireNotNull(gate.owner(source).login(source,account)) { "账号不存在" }
                check(login.stateKey !in gate.expiredLogins) { "登录已过期，请重新登录" }
            }
            gate.host.select(source,account)
        }
        gate.changed(listOf(source))
    }
    override suspend fun logout(source: String, account: String, revoke: Boolean) = withContext(Dispatchers.IO) {
        val record = gate.owner(source)
        val credentials = JSONObject(requireNotNull(record.login(source,account)).credentials.value)
        if (revoke || account == record.active(source)) {
            check(record.active(source) == account) { "请先切换到该账号" }
            val members = gate.source(source).members
            if (revoke) gate.call(source,"revoke",credentials, account = account, expected = record)
            else if ("logout" in members) gate.call(source,"logout",account = account)
        }
        synchronized(gate.host) {
            check(gate.owner(source) === record) { "来源或账户已更改，请重试" }
            gate.host.forget(source,account)
        }
        gate.changed(listOf(source))
    }

    suspend fun refreshSessions() {
        for (source in gate.state.value.sources) {
            val account = source.account ?: continue
            val id = source.id
            val key = "$id:$account"
            if ((refreshAt[key] ?: 0) > System.currentTimeMillis()) continue
            refreshAt[key] = System.currentTimeMillis() + 600_000L
            val operation = gate.log?.nextOperation()
            try {
                val revision = gate.snapshot(id)
                val record = gate.owner(id)
                val login = record.login(id,account) ?: continue
                val old = JSONObject(login.credentials.value)
                val fresh = if ("refreshSession" in source.members)
                    gate.call(id,"refreshSession",old, account = account, expected = record, operation = operation) as? JSONObject else null
                val next = fresh?.optJSONObject("credentials")
                if (next != null) {
                    require(!next.isEmpty && next.keySet().all { next.opt(it) is String })
                    val identities = listOfNotNull(next.text("userId","userid","user_id"),fresh.text("userId"),
                        fresh.optJSONObject("profile")?.text("userId"))
                    require(identities.all { it == account }) { "刷新后的账户身份不一致" }
                }
                val status = if ("validate" in source.members)
                    gate.call(id,"validate",next ?: old, account = account, expected = record, operation = operation) else null
                val invalid = status == "invalid" || (status as? JSONObject)?.text("status") == "invalid"
                refreshAt[key] = System.currentTimeMillis() + (fresh?.optLong("nextCheckSeconds", 1800) ?: 1800L)
                    .coerceIn(60,86400) * 1000
                if (invalid || next != null && !next.similar(old)) {
                    synchronized(gate.host) {
                        check(revision == gate.snapshot(id))
                        if (invalid) {
                            gate.host.select(id,null)
                            gate.expiredLogins.add(login.stateKey)
                            gate.log?.record("login.session.expired", operation = operation, pluginId = record.id)
                        }
                        else gate.host.saveLogin(id,account,login.name,login.avatar,requireNotNull(next).toString(), transferLoginState = false)
                    }
                    gate.changed(listOf(id))
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { gate.log?.record("login.renew.failed", failure, operation = operation, pluginId = source.pluginId) }
        }
    }
}

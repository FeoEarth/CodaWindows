// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.plugins

import coda.network.SourceAddresses
import coda.network.parseNetworkAddress
import coda.system.MusicHttp
import coda.network.publicHttpClient
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import java.io.Closeable
import java.util.concurrent.TimeUnit

/** Authorization is checked against the canonical host actually used on the wire. */
internal object PluginNetworkPolicy {
    internal class RequestContext(
        val url: HttpUrl,
        val body: RequestBody?,
        val check: () -> Unit,
        val connectMs: Int,
        val readWriteMs: Int,
    ) {
        @Volatile var retryAfter: List<String>? = null
        @Volatile var activeSocket: Closeable? = null

        fun closeSocket() {
            val socket = activeSocket
            activeSocket = null
            if (socket != null) runCatching { socket.close() }
        }
    }

    private val sharedClient by lazy {
        publicHttpClient.newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val ctx = request.tag(RequestContext::class.java)
                    ?: return@addInterceptor chain.proceed(request)
                val sized = chain
                    .withConnectTimeout(ctx.connectMs, TimeUnit.MILLISECONDS)
                    .withReadTimeout(ctx.readWriteMs, TimeUnit.MILLISECONDS)
                    .withWriteTimeout(ctx.readWriteMs, TimeUnit.MILLISECONDS)
                val body = ctx.body
                if (body != null) GetWithBody(ctx.url, body, ctx.check).intercept(sized)
                else sized.proceed(request)
            }
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val ctx = request.tag(RequestContext::class.java)
                    ?: return@addNetworkInterceptor chain.proceed(request)
                if (request.url != ctx.url) denied()
                ctx.check()
                val response = chain.proceed(request)
                if (response.code == 408 || response.code == 503) {
                    ctx.retryAfter = response.headers("Retry-After")
                    response.newBuilder().header("Retry-After", "1").build()
                } else response
            }
            .build().let(::MusicHttp)
    }

    fun sharedCall(request: Request, ctx: RequestContext): Call {
        val tagged = request.newBuilder().tag(RequestContext::class.java, ctx).build()
        return sharedClient.newCall(tagged).also {
            it.timeout().timeout(ctx.readWriteMs.toLong(), TimeUnit.MILLISECONDS)
        }
    }

    // Only the host may request interactive consent. HTTPS host patterns, trusted
    // media CDNs and private address pins never authorize a new HTTP origin.
    fun httpDecision(target: HttpUrl, grants: PluginGrants, media: Boolean, dynamic: Boolean = true): Boolean? {
        val rule = grants.addresses.entry(target)
        val explicit = if (media) rule?.audio else rule?.publicAccess
        return when {
            target.isHttps || "net" !in grants.permissions || grants.httpMode == HttpMode.Blocked -> false
            media && "playback" in grants.deniedFeatures -> false
            rule?.publicAccess == false || rule?.cleartext == false || rule?.localIp != null || explicit == false -> false
            explicit == true && rule?.cleartext == true -> true
            !dynamic || !SourceAddresses.domain(target.host) || SourceAddresses.localName(target.host) -> false
            grants.httpMode == HttpMode.Public -> true
            else -> null
        }
    }

    fun url(
        raw: String, allowed: (String) -> Boolean, exact: Set<String> = emptySet(),
        grants: PluginGrants? = null, media: Boolean = false, downgrade: Boolean = false,
        dynamicHttp: Boolean = true, reviewHttp: ((HttpUrl) -> PluginGrants)? = null,
    ): HttpUrl {
        val target = parseNetworkAddress(raw) ?: run {
            if (raw.toHttpUrlOrNull()?.let { !SourceAddresses.validHost(it.host) } == true) denied()
            invalid()
        }
        val host = target.host
        if (grants != null && "net" !in grants.permissions) denied()
        val literal = SourceAddresses.literal(host)
        if (SourceAddresses.localName(host) || literal != null && !SourceAddresses.publicAddress(literal)) denied()
        if (!target.isHttps) {
            if (grants == null || downgrade) denied()
            val allowedHttp = httpDecision(target, grants, media, dynamicHttp)
                ?: httpDecision(target, reviewHttp?.invoke(target) ?: denied(), media, dynamicHttp)
            if (allowedHttp != true) denied()
            return target
        }
        val rule = grants?.addresses?.entry(target)
        val explicit = if (media) rule?.audio else rule?.publicAccess
        val cdn = media && grants?.dynamicMedia == true && target.port == 443 && SourceAddresses.domain(host)
        if (rule?.publicAccess == false || explicit == false ||
            explicit != true && !cdn && (!allowed(host) || literal != null && host !in exact)) denied()
        return target
    }

    fun clientFor(url: HttpUrl, body: RequestBody?, check: () -> Unit): OkHttpClient {
        if (body != null) return publicHttpClient.newBuilder().addInterceptor(GetWithBody(url, body, check)).build()
        return publicHttpClient.newBuilder().addNetworkInterceptor { chain ->
            if (chain.request().url != url) denied()
            check()
            chain.proceed(chain.request())
        }.build()
    }

    private fun invalid(): Nothing = throw PluginFailure("invalid-argument", "插件网址无效")
    private fun denied(): Nothing = denyPlugin("插件无权访问此地址")
}

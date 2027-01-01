// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.system

import coda.network.SourceAddresses
import coda.network.publicHttpClient
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.prefs.Preferences

internal val musicHttp by lazy { MusicHttp(publicHttpClient) }

internal object MusicProxy {
    const val PREFERENCE = "network.musicProxy"
    const val SYSTEM = "system"
    const val DIRECT = "direct"

    // Store the whole route in one preference so a request never sees a half-edited address.
    fun read(prefs: Preferences): String = prefs.get(PREFERENCE, null)
        ?: if (prefs.getBoolean("network.systemProxy", true)) SYSTEM else DIRECT

    fun endpoint(value: String): Proxy? {
        if (value.length > 300 || value.any { it.isWhitespace() || it.isISOControl() }) return null
        if ("://" in value && !value.startsWith("http://", true) && !value.startsWith("socks5://", true)) return null
        return parseProxyEndpoint(value)
    }

    @Volatile private var route: (String, String) -> Proxy? = ::systemProxy

    fun configure(prefs: Preferences) {
        route = selection(read(prefs))
    }

    fun selection(value: String): (String, String) -> Proxy? =
        when (value) {
            SYSTEM -> ::systemProxy
            DIRECT -> { _, _ -> null }
            else -> endpoint(value).let { proxy ->
                // Even a damaged manual setting must not silently leak requests to a direct route.
                { _, _ -> proxy ?: throw UnknownHostException("手动代理地址无效，请检查网络设置") }
            }
        }

    fun select(scheme: String, host: String): Proxy? = route(scheme, host)
}

private fun HttpUrl.proxyEligible() = (scheme == "https" || scheme == "http") &&
    username.isEmpty() && password.isEmpty() &&
    SourceAddresses.domain(host) && SourceAddresses.validHost(host) && !SourceAddresses.localName(host)

/**
 * Requests have already passed their owner's URL and permission checks. Route
 * authorized public domain names through the trusted system HTTP or SOCKS proxy
 * when configured. Redirects stay with the caller, which re-authorizes each hop.
 */
internal class MusicHttp(
    private val direct: OkHttpClient,
    private val select: (String, String) -> Proxy? = MusicProxy::select,
) : Call.Factory {
    constructor(direct: OkHttpClient, select: (String) -> Proxy?) : this(direct, { _, host -> select(host) })

    private val cached = ConcurrentHashMap<Proxy, OkHttpClient>()

    fun proxyFor(url: HttpUrl): Proxy? {
        if (!url.proxyEligible()) return null
        return select(url.scheme, url.host)?.takeIf {
            it.type() == Proxy.Type.HTTP || it.type() == Proxy.Type.SOCKS
        }
    }

    override fun newCall(request: Request): Call {
        val proxy = proxyFor(request.url) ?: return direct.newCall(request)
        // One selected route. A refusal, TLS error or expired timeout must
        // never cause a replay on the direct connection.
        val client = cached[proxy] ?: tunnel(proxy).also {
            if (cached.size >= 4) cached.clear()
            cached[proxy] = it
        }
        return client.newCall(request.newBuilder().tag(Proxy::class.java, proxy)
            .removeHeader("Proxy-Authorization").removeHeader("Proxy-Connection").build())
    }

    private fun tunnel(proxy: Proxy): OkHttpClient {
        val endpoint = proxy.address() as InetSocketAddress
        val builder = direct.newBuilder().proxy(proxy).proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            // Only the configured proxy endpoint may resolve locally. Target DNS
            // resolution is delegated to the trusted proxy so remote, poisoned or
            // TUN DNS setups work while TLS still verifies the target certificate.
            .dns(object : Dns {
                override fun lookup(hostname: String) = if (hostname.equals(endpoint.hostString, true)) {
                    Dns.SYSTEM.lookup(hostname)
                } else throw UnknownHostException()
            })
        builder.interceptors().add(0) { chain ->
            if (!chain.request().url.proxyEligible()) throw UnknownHostException()
            if (chain.call().isCanceled()) throw InterruptedIOException()
            chain.proceed(chain.request())
        }
        return builder.build()
    }
}

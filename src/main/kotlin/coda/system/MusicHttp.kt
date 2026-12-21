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

internal val musicHttp by lazy { MusicHttp(publicHttpClient) }

internal object MusicProxy {
    const val PREFERENCE = "network.systemProxy"
    @Volatile var enabled = true
    fun select(host: String) = if (enabled) systemHttpsProxy(host) else null
}

private fun HttpUrl.tunnelEligible() = isHttps && port == 443 && username.isEmpty() && password.isEmpty() &&
    SourceAddresses.domain(host) && SourceAddresses.validHost(host) && !SourceAddresses.localName(host)

/**
 * Music requests have already passed their owner's grants. Use the trusted
 * system HTTP proxy only for a standard HTTPS tunnel. Redirects stay with the
 * caller, which authorizes each new URL and selects its own route.
 */
internal class MusicHttp(
    private val direct: OkHttpClient,
    private val select: (String) -> Proxy? = MusicProxy::select,
) : Call.Factory {
    @Volatile private var cached: Pair<Proxy, OkHttpClient>? = null

    override fun newCall(request: Request): Call {
        val target = request.url
        val proxy = if (target.tunnelEligible()) select(target.host) else null
        if (proxy == null || proxy.type() != Proxy.Type.HTTP) return direct.newCall(request)
        // One selected route. A refusal, TLS error or expired timeout must
        // never cause a replay on the direct connection.
        val client = cached?.takeIf { it.first == proxy }?.second ?: tunnel(proxy).also { cached = proxy to it }
        return client.newCall(request.newBuilder().tag(Proxy::class.java, proxy)
            .removeHeader("Proxy-Authorization").removeHeader("Proxy-Connection").build())
    }

    private fun tunnel(proxy: Proxy): OkHttpClient {
        val endpoint = proxy.address() as InetSocketAddress
        val builder = direct.newBuilder().proxy(proxy).proxyAuthenticator(Authenticator.NONE)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            // With an explicit HTTP proxy OkHttp only resolves the proxy.
            // Only that configured endpoint is allowed a local address.
            .dns(object : Dns {
                override fun lookup(hostname: String) = if (hostname.equals(endpoint.hostString, true)) {
                    Dns.SYSTEM.lookup(hostname)
                } else throw UnknownHostException()
            })
        // Before even a reused tunnel or a GET with an entity, apply the same
        // public DNS restriction as direct requests, within the call timeout.
        builder.interceptors().add(0) { chain ->
            val url = chain.request().url
            if (!url.tunnelEligible()) throw UnknownHostException()
            if (chain.call().isCanceled()) throw InterruptedIOException()
            val addresses = direct.dns.lookup(url.host)
            if (addresses.isEmpty() || addresses.any { !SourceAddresses.publicAddress(it) }) throw UnknownHostException()
            if (chain.call().isCanceled()) throw InterruptedIOException()
            chain.proceed(chain.request())
        }
        return builder.build()
    }
}

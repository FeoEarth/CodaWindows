// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda Android SourceHttpTransport.kt and SharedHttp.kt.
package coda.plugins

import coda.network.SourceAddresses
import coda.network.publicDns
import coda.network.publicHttpClient
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.http.message.BasicClassicHttpRequest
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

/** OkHttp disallows a GET entity. Frame this one hop with HttpCore, maintaining the same
 * host, DNS and TLS policy. Redirects and cookies remain owned by PluginHttp. */
internal class GetWithBody(
    private val target: HttpUrl,
    private val body: RequestBody,
    private val check: () -> Unit,
) : Interceptor {
    private companion object {
        val limits = Http1Config.custom().setMaxHeaderCount(128).setMaxLineLength(16384).build()
        val monitor = ScheduledThreadPoolExecutor(1) { scriptThread(it,"plugin-transfer") }
            .apply { removeOnCancelPolicy = true }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        require(request.method == "GET" && request.url == target && target.isHttps)
        check()
        // MusicHttp checks target eligibility before attaching the proxy.
        // This special GET uses an independent socket instead of OkHttp's codec.
        val tagged = request.tag(Proxy::class.java)
        val proxyAddress = tagged?.address() as? InetSocketAddress
        val socks = tagged?.type() == Proxy.Type.SOCKS && proxyAddress != null
        val httpProxy = tagged?.type() == Proxy.Type.HTTP && proxyAddress != null
        val attempts: List<Pair<Proxy, InetSocketAddress>> = when {
            socks -> listOf(tagged to InetSocketAddress.createUnresolved(target.host, target.port))
            httpProxy -> Dns.SYSTEM.lookup(proxyAddress.hostString).map { Proxy.NO_PROXY to InetSocketAddress(it, proxyAddress.port) }
            else -> publicDns.lookup(target.host).map { Proxy.NO_PROXY to InetSocketAddress(it, target.port) }
        }
        for ((i, attempt) in attempts.withIndex()) {
            val (socketProxy, destination) = attempt
            Socket(socketProxy).use { socket ->
                val ctx = request.tag(PluginNetworkPolicy.RequestContext::class.java)
                ctx?.activeSocket = socket
                val readMs = chain.readTimeoutMillis().toLong().coerceAtLeast(1L)
                val watch = if (ctx != null) {
                    monitor.schedule({ runCatching { socket.close() } }, readMs, TimeUnit.MILLISECONDS)
                } else {
                    monitor.scheduleWithFixedDelay({
                        if (chain.call().isCanceled()) runCatching { socket.close() }
                    }, 100, 100, TimeUnit.MILLISECONDS)
                }
                try {
                    check()
                    if (chain.call().isCanceled()) throw IOException("请求已取消")
                    socket.soTimeout = chain.readTimeoutMillis()
                    try {
                        socket.connect(destination, chain.connectTimeoutMillis())
                    } catch (e: IOException) {
                        if (i == attempts.lastIndex || chain.call().isCanceled()) throw e
                        return@use
                    }
                    if (httpProxy) connectTunnel(socket)
                    val client = publicHttpClient
                    val tls = client.sslSocketFactory.createSocket(socket, target.host, target.port, true) as SSLSocket
                    tls.use {
                        val versions = ConnectionSpec.MODERN_TLS.tlsVersions.orEmpty().map { it.javaName }
                        tls.enabledProtocols = tls.enabledProtocols.filter { it in versions }.toTypedArray()
                        tls.sslParameters = tls.sslParameters.apply {
                            endpointIdentificationAlgorithm = "HTTPS"
                            if (SourceAddresses.literal(target.host) == null) serverNames = listOf(SNIHostName(target.host))
                        }
                        tls.startHandshake()
                        if (!client.hostnameVerifier.verify(target.host, tls.session))
                            throw SSLPeerUnverifiedException("证书与服务地址不符")
                        check()
                        if (chain.call().isCanceled()) throw IOException("请求已取消")
                        return exchange(tls, request)
                    }
                } catch (error: HttpException) {
                    throw IOException("无效的 HTTP 响应", error)
                } finally {
                    watch.cancel(false)
                    if (ctx?.activeSocket === socket) ctx.activeSocket = null
                }
            }
        }
        throw IOException("找不到可用的公网地址")
    }

    private fun connectTunnel(socket: Socket) {
        val connection = DefaultBHttpClientConnection(limits)
        connection.bind(socket)
        // Send only the authority. The request body, cookies and authorization
        // wait until the ordinary TLS/hostname checks have completed.
        val authority = "${target.host}:${target.port}"
        // The two-argument constructor parses "host:port" as a URI with a
        // scheme and drops it. CONNECT needs the literal authority form.
        val connect = BasicClassicHttpRequest("CONNECT", "/").apply { path = authority }
        connect.setHeader("Host", authority)
        connection.sendRequestHeader(connect)
        connection.flush()
        if (connection.receiveResponseHeader().code != 200) throw IOException("系统代理未能建立 HTTPS 连接")
    }

    private fun exchange(socket: SSLSocket, request: Request): Response {
        val connection = DefaultBHttpClientConnection(limits)
        connection.bind(socket)
        val path = target.encodedPath + (target.encodedQuery?.let { "?$it" } ?: "")
        val wire = BasicClassicHttpRequest("GET", path)
        for ((name, value) in request.headers) if (scriptHeaderAllowed(name)) wire.addHeader(name, value)
        val host = if (':' in target.host) "[${target.host}]" else target.host
        wire.setHeader("Host", if (target.port == 443) host else "$host:${target.port}")
        wire.setHeader("Connection", "close")
        wire.setHeader("Accept-Encoding", "identity")
        wire.entity = ByteArrayEntity(Buffer().also(body::writeTo).readByteArray(), null)
        wire.setHeader("Content-Length", wire.entity.contentLength.toString())
        connection.sendRequestHeader(wire)
        connection.sendRequestEntity(wire)
        connection.flush()
        var reply = connection.receiveResponseHeader()
        var interim = 0
        while (reply.code in 100..199) {
            if (++interim > 4 || reply.code == 101) throw IOException("无效的 HTTP 响应")
            reply = connection.receiveResponseHeader()
        }
        if (reply.code !in setOf(204, 304)) connection.receiveResponseEntity(reply)
        val result = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(reply.code).message(reply.reasonPhrase.orEmpty())
        for (header in reply.headers) result.addHeader(header.name, header.value.orEmpty())
        val bytes = reply.entity?.content?.let { lxReadLimited(it, 8 * 1024 * 1024) } ?: byteArrayOf()
        return result.body(bytes.toResponseBody()).build()
    }
}

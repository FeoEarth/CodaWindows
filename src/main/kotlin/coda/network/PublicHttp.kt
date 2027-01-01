// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal fun validatedPublicAddresses(hostname: String, addresses: List<InetAddress>): List<InetAddress> {
    val normalized = hostname.lowercase(Locale.ROOT)
    if (!SourceAddresses.validHost(normalized) || SourceAddresses.localName(normalized) || addresses.isEmpty()) {
        throw UnknownHostException()
    }
    // TUN Fake-IP (198.18.0.0/15, fc00::/18) is only accepted for canonical public DNS
    // names, never for IP literals, local names, or answers mixed with private addresses.
    val allowSynthetic = SourceAddresses.domain(normalized)
    if (addresses.any { !SourceAddresses.publicAddress(it) && !(allowSynthetic && SourceAddresses.synthetic(it)) }) {
        throw UnknownHostException()
    }
    return addresses
}

internal val publicDns: Dns =
    object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val normalized = hostname.lowercase(Locale.ROOT)
            if (!SourceAddresses.validHost(normalized) || SourceAddresses.localName(normalized)) {
                throw UnknownHostException()
            }
            return validatedPublicAddresses(normalized, Dns.SYSTEM.lookup(hostname))
        }
    }

internal val publicHttpClient by lazy {
    OkHttpClient
        .Builder()
        .dns(publicDns)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(45, TimeUnit.SECONDS)
        .build()
}

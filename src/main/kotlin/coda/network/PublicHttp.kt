// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.network

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal val publicDns: Dns =
    object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (!SourceAddresses.validHost(hostname) || SourceAddresses.localName(hostname)) throw UnknownHostException()
            return Dns.SYSTEM.lookup(hostname).also { addresses ->
                if (addresses.isEmpty() || addresses.any { !SourceAddresses.publicAddress(it) }) throw UnknownHostException()
            }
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

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.network

import java.net.InetAddress

/** These checks apply equally to literal URLs, DNS answers, media and script installs. */
internal object SourceAddresses {
    private val special = listOf("local", "localhost", "localdomain", "internal", "lan", "home", "home.arpa",
        "arpa", "onion", "invalid", "test", "alt", "corp", "intranet")

    private fun matchLabels(host: String, checkAllNumeric: Boolean = false): Boolean {
        if (host.isEmpty()) return false
        var start = 0
        var numericOnly = checkAllNumeric
        while (start <= host.length) {
            val dot = host.indexOf('.', start)
            val end = if (dot < 0) host.length else dot
            val len = end - start
            if (len !in 1..63) return false
            val first = host[start]
            val last = host[end - 1]
            if (!(first in 'a'..'z' || first in '0'..'9') || !(last in 'a'..'z' || last in '0'..'9')) return false
            var hasNonDigit = false
            for (i in start until end) {
                val c = host[i]
                if (c in '0'..'9') continue
                hasNonDigit = true
                if (!(c in 'a'..'z' || c == '-')) return false
            }
            if (numericOnly && hasNonDigit && !host.regionMatches(start, "0x", 0, 2)) {
                numericOnly = false
            }
            if (dot < 0) break
            start = dot + 1
        }
        return if (checkAllNumeric) !numericOnly else true
    }

    private fun endsWithDotLabel(host: String, suffix: String): Boolean {
        val dotAt = host.length - suffix.length - 1
        return dotAt > 0 && host[dotAt] == '.' && host.regionMatches(dotAt + 1, suffix, 0, suffix.length)
    }

    // Synthetic routes must be tied to a canonical DNS name. In particular don't
    // let legacy numeric spellings or a Host header establish a DNS identity.
    fun domain(host: String): Boolean {
        if (host.length !in 3..253 || '.' !in host || !matchLabels(host)) return false
        val lastDot = host.lastIndexOf('.')
        val suffixLen = host.length - lastDot - 1
        if (suffixLen < 2) return false
        if (!host.regionMatches(lastDot + 1, "xn--", 0, 4)) {
            for (i in (lastDot + 1) until host.length) if (host[i] !in 'a'..'z') return false
        }
        return special.none { endsWithDotLabel(host, it) }
    }

    fun synthetic(address: InetAddress): Boolean {
        val b = address.address
        if (b.size == 4) return (b[0].toInt() and 255) == 198 && (b[1].toInt() and 255) in 18..19
        // RFC 4193 assigns real LAN ULAs in fd00::/8; Clash/Mihomo/sing-box IPv6 Fake-IP uses fc00::/18.
        return b.size == 16 && (b[0].toInt() and 255) == 0xfc && (b[1].toInt() and 255) == 0x00 &&
            (b[2].toInt() and 0xc0) == 0x00
    }

    // No resolver calls when parsing an address. Avoid legacy inet_aton shorthand and octal literals.
    fun literal(value: String): InetAddress? {
        val host = value.removeSurrounding("[", "]")
        if (':' in host) {
            for (i in host.indices) {
                val c = host[i]
                if (!(c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' || c == ':' || c == '.')) return null
            }
            return runCatching { InetAddress.getByName(host) }.getOrNull()
        }
        if (host.isEmpty() || host[0] !in '0'..'9') return null
        val octets = ByteArray(4)
        var part = 0
        var start = 0
        for (i in 0..host.length) {
            if (i == host.length || host[i] == '.') {
                if (part >= 4) return null
                val len = i - start
                if (len !in 1..3) return null
                if (len > 1 && host[start] == '0') return null
                var v = 0
                for (j in start until i) {
                    val c = host[j]
                    if (c !in '0'..'9') return null
                    v = v * 10 + (c - '0')
                }
                if (v > 255) return null
                octets[part++] = v.toByte()
                start = i + 1
            }
        }
        return if (part == 4) InetAddress.getByAddress(octets) else null
    }

    fun lan(address: InetAddress): Boolean {
        val bytes = address.address
        return if (bytes.size == 4) address.isSiteLocalAddress && bytes.last().toInt() != -1
        else bytes.size == 16 && (bytes.first().toInt() and 0xfe) == 0xfc
    }

    fun privateLiteral(host: String) = literal(host)?.takeIf(::lan)

    fun localName(host: String) = privateLiteral(host) != null || ':' !in host &&
        ('.' !in host || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".internal") ||
            host.endsWith(".home.arpa") || host.endsWith(".home") || host.endsWith(".intranet"))

    fun validHost(host: String): Boolean {
        literal(host)?.let { return publicAddress(it) || lan(it) }
        if (host == "localhost" || host.endsWith(".localhost") || host.length > 253) return false
        if (!matchLabels(host, checkAllNumeric = true)) return false
        val tldStart = host.lastIndexOf('.') + 1
        for (i in tldStart until host.length) if (host[i] in 'a'..'z') return true
        return false
    }

    fun publicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val raw = address.address
        val b0 = if (raw.isNotEmpty()) raw[0].toInt() and 255 else return false
        val b1 = if (raw.size >= 2) raw[1].toInt() and 255 else return false
        val b2 = if (raw.size >= 3) raw[2].toInt() and 255 else return false
        val b3 = if (raw.size >= 4) raw[3].toInt() and 255 else return false
        if (raw.size == 4) return !(
            b0 == 0 || b0 == 100 && b1 in 64..127 || b0 >= 224 ||
                b0 == 103 && b1 == 236 && b2 == 75 && b3 == 83 || // retired plaintext signer, including DNS aliases
                b0 == 192 && (b1 == 0 && (b2 == 0 || b2 == 2) || b1 == 88 && b2 == 99) ||
                b0 == 198 && (b1 in 18..19 || b1 == 51 && b2 == 100) ||
                b0 == 203 && b1 == 0 && b2 == 113
            )
        // RFC 6052 well-known NAT64 prefix. Apply the IPv4 policy to the
        // embedded destination, including private and retired signer addresses.
        if (raw.size == 16 && b0 == 0 && b1 == 100 && b2 == 255 && b3 == 155 && (4 until 12).all { raw[it].toInt() == 0 })
            return publicAddress(InetAddress.getByAddress(raw.copyOfRange(12, 16)))
        // Global unicast only, excluding documentation, transition and special-purpose ranges.
        return raw.size == 16 && b0 in 0x20..0x3f &&
            !(b0 == 0x20 && (b1 == 2 || b1 == 1 && (b2 <= 1 || b2 == 13 && b3 == 184))) &&
            !(b0 == 0x3f && b1 == 0xff && b2 < 16)
    }
}

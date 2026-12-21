// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.core

/** Product release metadata only. The plugin SDK and manifest have separate versions. */
internal object Product {
    val version = Product::class.java.`package`.implementationVersion ?: "0.0.0-dev"
    val userAgent = "Coda-Windows/$version"
    val mediaUserAgent = "$userAgent (+https://github.com/FeoEarth/CodaWindows)"
}

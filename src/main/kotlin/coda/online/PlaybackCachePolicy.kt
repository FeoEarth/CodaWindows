// SPDX-License-Identifier: AGPL-3.0-or-later
// Automatic sizing follows Coda v0.1.7 Core/Storage/AutomaticCacheLimit.swift.
package coda.online

import java.util.prefs.Preferences

internal const val CACHE_ENABLED = "cache.enabled"
internal const val CACHE_AUTOMATIC = "cache.automatic"
internal const val CACHE_SIZE = "cacheMiB"
internal val manualCacheRange = 128..8192

internal fun Preferences.automaticCache() = getBoolean(CACHE_AUTOMATIC, get(CACHE_SIZE, null) == null)

internal fun Preferences.manualCacheMiB() = getInt(CACHE_SIZE, 768).coerceIn(manualCacheRange)

// Add the reusable space back before taking 10% so writing a song doesn't
// shrink its own budget. The upstream limits are decimal GB. Round down to
// the Windows slider's binary MiB and keep the final GB free.
internal fun automaticCacheMiB(freeBytes: Long, cacheBytes: Long): Int {
    val free = freeBytes.coerceAtLeast(0)
    val recoverable = free + cacheBytes.coerceIn(0, Long.MAX_VALUE - free)
    val allowance = (recoverable - 1_000_000_000L).coerceAtLeast(0)
    val wanted = (recoverable / 10).coerceIn(2_000_000_000L, 30_000_000_000L)
    return (minOf(allowance, wanted) shr 20).toInt()
}

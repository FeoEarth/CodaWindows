// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

import kotlin.test.*

class FastLruCacheTest {
    @Test fun entryAndWeightLimitsUseAccessOrderAndDiscardStaleReplacements() {
        val cache = FastLruCache<Int, String>(2, 6) { it.length.toLong() }
        cache[1] = "aaa"
        cache[2] = "bb"
        assertEquals("aaa", cache[1])
        cache[3] = "ccc"
        assertNull(cache[2])
        assertEquals("aaa", cache[1])
        cache[1] = "a"
        cache[4] = "z"
        assertNull(cache[3])
        cache[1] = "too large"
        assertNull(cache[1])
        assertEquals("z", cache[4])
        cache[2] = "123456"
        assertNull(cache[4])
        assertEquals("123456", cache.remove(2))
        cache[3] = "123456"
        cache.clear()
        cache[5] = "123456"
        assertNull(cache[3])
        assertEquals("123456", cache[5])
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
package coda.lyrics

/** Synchronized access-order cache. Weights must be stable while values are resident. */
internal class FastLruCache<K : Any, V : Any>(
    private val maxEntries: Int,
    private val maxWeight: Long = Long.MAX_VALUE,
    private val weightOf: (V) -> Long = { 1L },
) {
    init { require(maxEntries > 0 && maxWeight >= 0) }

    private val map = LinkedHashMap<K, V>(minOf(maxEntries, 64), 0.75f, true)
    private var weight = 0L

    @Synchronized
    operator fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        val added = weightOf(value).also { require(it >= 0) }
        remove(key)
        // An oversized replacement invalidates its old value without flushing other songs.
        if (added > maxWeight) return
        while (map.size >= maxEntries || weight > maxWeight - added) {
            val oldest = map.pollFirstEntry() ?: break
            weight -= weightOf(oldest.value)
        }
        map[key] = value
        weight += added
    }

    operator fun set(key: K, value: V) = put(key, value)

    inline fun getOrPut(key: K, compute: () -> V): V {
        get(key)?.let { return it }
        val computed = compute()
        put(key, computed)
        return computed
    }

    @Synchronized
    fun remove(key: K): V? = map.remove(key)?.also { weight -= weightOf(it) }

    @Synchronized
    fun clear() {
        map.clear()
        weight = 0
    }
}
